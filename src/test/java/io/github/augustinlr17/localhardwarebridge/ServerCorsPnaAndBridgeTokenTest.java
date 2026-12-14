package io.github.augustinlr17.localhardwarebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.augustinlr17.localhardwarebridge.dtos.Config;
import io.github.augustinlr17.localhardwarebridge.services.ConfigService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Tests for strict CORS, Chromium Private Network Access (PNA),
 * {@code X-Bridge-Token} authentication, {@code /health} + {@code /system/health},
 * mock-mode endpoints, secret masking/preservation, and safe JSON 404 responses.
 */
public class ServerCorsPnaAndBridgeTokenTest {

    private static final ObjectMapper mapper = new ObjectMapper();
    private ConfigService configService;
    private String originalConfigJson;
    private Server server;

    @Before
    public void setUp() throws Exception {
        configService = ConfigService.getInstance();
        originalConfigJson = configService.getConfig().toJson();
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            try {
                server.stop();
            } catch (Exception ignored) {
                // Best effort cleanup
            }
            server = null;
        }
        if (originalConfigJson != null) {
            configService.loadFromJson(originalConfigJson);
        }
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    // --- Pure unit tests for origin normalization & matching ---

    @Test
    public void normalizeOrigin_caseInsensitiveSchemeAndHost() {
        assertEquals("https://erp.example.com", Server.normalizeOrigin("HTTPS://ERP.Example.COM"));
        assertEquals("https://erp.example.com:8443", Server.normalizeOrigin("  https://ERP.example.com:8443/  "));
        assertEquals("http://localhost:3000", Server.normalizeOrigin("http://LOCALHOST:3000"));
        assertNull(Server.normalizeOrigin("https://erp.example.com/path"));
        assertNull(Server.normalizeOrigin("https://erp.example.com?a=1"));
        assertNull(Server.normalizeOrigin("https://user@erp.example.com"));
        assertNull(Server.normalizeOrigin("null"));
        assertNull(Server.normalizeOrigin("   "));
        assertNull(Server.normalizeOrigin(null));
    }

    @Test
    public void isOriginAllowed_strictWhenAllowAllOriginsFalse() {
        Config.Server.Cors cors = new Config.Server.Cors();
        cors.setAllowAllOrigins(false);
        cors.setAllowedOrigins(List.of("https://erp.example.com", "http://localhost:8080"));

        assertTrue(Server.isOriginAllowed("https://erp.example.com", cors));
        assertTrue(Server.isOriginAllowed("HTTPS://ERP.EXAMPLE.COM", cors));
        assertTrue(Server.isOriginAllowed("  http://localhost:8080  ", cors));

        assertFalse(Server.isOriginAllowed("https://evil.example.com", cors));
        assertFalse(Server.isOriginAllowed("https://erp.example.com.evil.com", cors));
        assertFalse(Server.isOriginAllowed("http://localhost:8081", cors));
        assertFalse(Server.isOriginAllowed(null, cors));
        assertFalse(Server.isOriginAllowed("", cors));
    }

    @Test
    public void isOriginAllowed_emptyAllowListDeniesAllWhenStrict() {
        Config.Server.Cors cors = new Config.Server.Cors();
        cors.setAllowAllOrigins(false);
        cors.setAllowedOrigins(List.of());

        assertFalse(Server.isOriginAllowed("https://erp.example.com", cors));
        assertFalse(Server.isOriginAllowed(null, cors));
    }

    // --- Live HTTP server tests on ephemeral port ---

    @Test
    public void liveServer_corsPnaAuthHealthMockAndSecretPreservation() throws Exception {
        int port = findFreePort();
        Config cfg = new Config();
        cfg.getServer().setBind("127.0.0.1");
        cfg.getServer().setAddress("127.0.0.1");
        cfg.getServer().setPort(port);
        cfg.getServer().getAuthentication().setEnabled(true);
        cfg.getServer().getAuthentication().setToken("real-bridge-token");
        cfg.getServer().getCors().setAllowAllOrigins(false);
        cfg.getServer().getCors().setAllowedOrigins(List.of("https://erp.example.com"));
        cfg.getWebhook().setSecret("real-webhook-secret");
        Config.EndpointRule printRule = new Config.EndpointRule();
        printRule.setEnabled(true);
        printRule.setPassword("real-endpoint-pass");
        cfg.getSecurity().getEndpoints().put("/printer", printRule);
        cfg.getPrinter().setEnabled(true);
        cfg.getPrinter().setMockMode(true);
        cfg.getSerial().setEnabled(false);
        cfg.getUpdate().setEnabled(false);

        configService.loadFromJson(cfg.toJson());

        server = new Server();
        server.start();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        String base = "http://127.0.0.1:" + port;

        // 1. OPTIONS preflight with allowed origin (case-insensitive) + PNA
        HttpRequest allowedOptions = HttpRequest.newBuilder(URI.create(base + "/printer"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://ERP.example.com")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "X-Bridge-Token, Content-Type")
                .header("Access-Control-Request-Private-Network", "true")
                .build();
        HttpResponse<String> resp = client.send(allowedOptions, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertEquals("https://ERP.example.com", resp.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("Origin", resp.headers().firstValue("Vary").orElse(null));
        assertEquals("true", resp.headers().firstValue("Access-Control-Allow-Private-Network").orElse(null));
        String allowHeaders = resp.headers().firstValue("Access-Control-Allow-Headers").orElse("");
        assertTrue(allowHeaders.contains("X-Bridge-Token"));
        assertTrue(allowHeaders.contains("X-Confirm"));

        // 2. OPTIONS preflight with disallowed origin -> 403, no ACAO
        HttpRequest deniedOptions = HttpRequest.newBuilder(URI.create(base + "/printer"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://evil.example.com")
                .build();
        HttpResponse<String> deniedResp = client.send(deniedOptions, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, deniedResp.statusCode());
        assertTrue("Disallowed preflight must NOT emit Access-Control-Allow-Origin",
                deniedResp.headers().firstValue("Access-Control-Allow-Origin").isEmpty());

        // 3. Unauthenticated GET /health and /system/health
        HttpResponse<String> health1 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> health2 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/system/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health1.statusCode());
        assertEquals(200, health2.statusCode());
        JsonNode h1 = mapper.readTree(health1.body());
        JsonNode h2 = mapper.readTree(health2.body());
        assertEquals("UP", h1.get("status").asText());
        assertEquals("2.0", h1.get("protocolVersion").asText());
        assertTrue(h1.get("mockMode").asBoolean());
        assertEquals(h1.get("protocolVersion").asText(), h2.get("protocolVersion").asText());
        assertEquals(h1.get("mockMode").asBoolean(), h2.get("mockMode").asBoolean());

        // 4. POST /printer without token -> 401
        String rawB64 = Base64.getEncoder().encodeToString("HELLO MOCK".getBytes());
        String printPayload = "{\"type\":\"Mock-Thermal-80mm\",\"raw_content\":\"" + rawB64 + "\",\"id\":\"job-42\"}";
        HttpResponse<String> unauthPrint = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(printPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthPrint.statusCode());

        // 5. POST /printer with disallowed Origin -> 403 even with valid token
        HttpResponse<String> evilPrint = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer"))
                        .header("Origin", "https://evil.example.com")
                        .header("X-Bridge-Token", "real-bridge-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(printPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, evilPrint.statusCode());
        assertTrue(evilPrint.headers().firstValue("Access-Control-Allow-Origin").isEmpty());

        // 6. POST /printer with X-Bridge-Token and allowed Origin -> 200 dryRun=true
        HttpResponse<String> okPrint = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer"))
                        .header("Origin", "https://erp.example.com")
                        .header("Access-Control-Request-Private-Network", "true")
                        .header("X-Bridge-Token", "real-bridge-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(printPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, okPrint.statusCode());
        assertEquals("https://erp.example.com", okPrint.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("true", okPrint.headers().firstValue("Access-Control-Allow-Private-Network").orElse(null));
        JsonNode printRes = mapper.readTree(okPrint.body());
        assertTrue(printRes.get("success").asBoolean());
        assertTrue(printRes.get("dryRun").asBoolean());
        assertEquals("Mock-Thermal-80mm", printRes.get("printerName").asText());
        assertEquals("job-42", printRes.get("id").asText());
        assertFalse(printRes.get("jobId").asText().isBlank());

        // 7. GET /system/printers.json and /trays.json in mock mode
        HttpResponse<String> printersResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/system/printers.json"))
                        .header("X-Bridge-Token", "real-bridge-token").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, printersResp.statusCode());
        JsonNode printers = mapper.readTree(printersResp.body());
        assertEquals(3, printers.size());
        assertEquals("Mock-A4-Laser", printers.get(0).get("name").asText());
        assertTrue(printers.get(0).get("acceptingJobs").asBoolean());
        assertEquals("IDLE", printers.get(0).get("state").asText());

        HttpResponse<String> traysResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/system/printers/Mock-A4-Laser/trays.json"))
                        .header("X-Bridge-Token", "real-bridge-token").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, traysResp.statusCode());
        JsonNode trays = mapper.readTree(traysResp.body());
        assertEquals(3, trays.size());
        assertEquals("MAIN", trays.get(0).get("value").asText());

        // 8. GET & DELETE /printer/mock/jobs when mockMode=true
        HttpResponse<String> mockJobsResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer/mock/jobs"))
                        .header("X-Bridge-Token", "real-bridge-token").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, mockJobsResp.statusCode());
        JsonNode mockJobs = mapper.readTree(mockJobsResp.body());
        assertEquals(1, mockJobs.size());
        assertEquals("job-42", mockJobs.get(0).get("id").asText());

        HttpResponse<String> delMockResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer/mock/jobs"))
                        .header("X-Bridge-Token", "real-bridge-token").DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, delMockResp.statusCode());
        assertEquals(1, mapper.readTree(delMockResp.body()).get("cleared").asInt());

        // 9. GET /config.json masks token, secret, and endpoint password; PUT preserves "***"
        HttpResponse<String> getCfgResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/config.json"))
                        .header("X-Bridge-Token", "real-bridge-token").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getCfgResp.statusCode());
        String maskedCfgBody = getCfgResp.body();
        assertFalse(maskedCfgBody.contains("real-bridge-token"));
        assertFalse(maskedCfgBody.contains("real-webhook-secret"));
        assertFalse(maskedCfgBody.contains("real-endpoint-pass"));
        assertTrue(maskedCfgBody.contains("\"token\":\"***\""));
        assertTrue(maskedCfgBody.contains("\"secret\":\"***\""));
        assertTrue(maskedCfgBody.contains("\"password\":\"***\""));

        // Echo the masked config right back via PUT /config.json — real secrets must be preserved!
        HttpResponse<String> putCfgResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/config.json"))
                        .header("X-Bridge-Token", "real-bridge-token")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(maskedCfgBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, putCfgResp.statusCode());
        assertEquals("real-bridge-token", configService.getConfig().getServer().getAuthentication().getToken());
        assertEquals("real-webhook-secret", configService.getConfig().getWebhook().getSecret());
        assertEquals("real-endpoint-pass", configService.getConfig().getSecurity().getEndpoints().get("/printer").getPassword());

        // 10. Safe JSON 404 on mapping not found with special characters
        HttpResponse<String> missingMapping = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer/mappings/no-such-type"))
                        .header("X-Bridge-Token", "real-bridge-token")
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missingMapping.statusCode());
        JsonNode errNode = mapper.readTree(missingMapping.body());
        assertTrue(errNode.has("error"));
        assertTrue(errNode.get("error").asText().contains("no-such-type"));

        // 11. Disable mockMode -> /printer/mock/jobs returns 404
        configService.getConfig().getPrinter().setMockMode(false);
        HttpResponse<String> mockOffGet = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer/mock/jobs"))
                        .header("X-Bridge-Token", "real-bridge-token").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, mockOffGet.statusCode());
        HttpResponse<String> mockOffDel = client.send(
                HttpRequest.newBuilder(URI.create(base + "/printer/mock/jobs"))
                        .header("X-Bridge-Token", "real-bridge-token").DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, mockOffDel.statusCode());
    }
}
