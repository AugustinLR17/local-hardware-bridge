package io.github.augustinlr17.localhardwarebridge.services;

import io.github.augustinlr17.localhardwarebridge.dtos.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Hermetic unit tests for {@link ConfigService} environment variable overrides,
 * secret redaction, and masked-secret preservation on config updates.
 */
public class ConfigServiceEnvAndSecretTest {

    private ConfigService service;
    private String originalJson;

    @Before
    public void setUp() throws Exception {
        service = ConfigService.getInstance();
        originalJson = service.getConfig().toJson();
    }

    @After
    public void tearDown() throws Exception {
        if (originalJson != null) {
            service.loadFromJson(originalJson);
        }
    }

    @Test
    public void redactSecrets_masksTokenSecretAndPassword() {
        String raw = "{\"token\":\"tok-123\",\"secret\":\"wh-sec\",\"password\":\"ep-pwd\",\"url\":\"https://example.com\"}";
        String redacted = ConfigService.redactSecrets(raw);

        assertFalse(redacted.contains("tok-123"));
        assertFalse(redacted.contains("wh-sec"));
        assertFalse(redacted.contains("ep-pwd"));
        assertTrue(redacted.contains("\"token\":\"***\""));
        assertTrue(redacted.contains("\"secret\":\"***\""));
        assertTrue(redacted.contains("\"password\":\"***\""));
        assertTrue(redacted.contains("https://example.com"));
    }

    @Test
    public void redactSecrets_preservesNullAndEmptyStrings() {
        String raw = "{\"token\":null,\"secret\":\"\",\"password\":null}";
        String redacted = ConfigService.redactSecrets(raw);

        assertEquals(raw, redacted);
        assertNull(ConfigService.redactSecrets(null));
    }

    @Test
    public void applyEnvironmentOverrides_appliesAllSupportedEnvVars() {
        Config cfg = new Config();
        Map<String, String> env = new HashMap<>();
        env.put("LHB_BIND", "0.0.0.0");
        env.put("LHB_PORT", "57299");
        env.put("LHB_TOKEN", "env-secret");
        env.put("LHB_ALLOWED_ORIGINS", "https://erp.example.com, https://pos.example.com");
        env.put("LHB_MOCK", "true");

        ConfigService.applyEnvironmentOverrides(cfg, env::get, k -> null);

        assertEquals("0.0.0.0", cfg.getServer().getBind());
        assertEquals(57299, cfg.getServer().getPort());
        assertTrue(cfg.getServer().getAuthentication().isEnabled());
        assertEquals("env-secret", cfg.getServer().getAuthentication().getToken());
        assertFalse(cfg.getServer().getCors().isAllowAllOrigins());
        assertEquals(List.of("https://erp.example.com", "https://pos.example.com"),
                cfg.getServer().getCors().getAllowedOrigins());
        assertTrue(cfg.getPrinter().isMockMode());
    }

    @Test
    public void applyEnvironmentOverrides_systemPropertiesOverrideEnvVars() {
        Config cfg = new Config();
        Map<String, String> env = Map.of("LHB_PORT", "57200", "LHB_MOCK", "0");
        Map<String, String> props = Map.of("lhb.port", "57300", "lhb.mock", "1");

        ConfigService.applyEnvironmentOverrides(cfg, env::get, props::get);

        assertEquals(57300, cfg.getServer().getPort());
        assertTrue(cfg.getPrinter().isMockMode());
    }

    @Test
    public void applyEnvironmentOverrides_ignoresInvalidPortsAndKeepsDefaults() {
        Config cfg = new Config();
        ConfigService.applyEnvironmentOverrides(cfg, Map.of("LHB_PORT", "0")::get, k -> null);
        assertEquals(57212, cfg.getServer().getPort());

        ConfigService.applyEnvironmentOverrides(cfg, Map.of("LHB_PORT", "70000")::get, k -> null);
        assertEquals(57212, cfg.getServer().getPort());

        ConfigService.applyEnvironmentOverrides(cfg, Map.of("LHB_PORT", "not-a-number")::get, k -> null);
        assertEquals(57212, cfg.getServer().getPort());
    }

    @Test
    public void loadFromJson_preservesMaskedSecretsAndAllowsReplacement() throws Exception {
        Config initial = new Config();
        initial.getServer().getAuthentication().setEnabled(true);
        initial.getServer().getAuthentication().setToken("alpha-token");
        initial.getWebhook().setSecret("beta-secret");
        Config.EndpointRule rule = new Config.EndpointRule();
        rule.setEnabled(true);
        rule.setPassword("gamma-pass");
        initial.getSecurity().getEndpoints().put("/printer", rule);
        service.loadFromJson(initial.toJson());

        // Sending masked "***" must preserve all three real secrets
        String maskedPayload = ConfigService.redactSecrets(initial.toJson());
        service.loadFromJson(maskedPayload);

        assertEquals("alpha-token", service.getConfig().getServer().getAuthentication().getToken());
        assertEquals("beta-secret", service.getConfig().getWebhook().getSecret());
        assertEquals("gamma-pass", service.getConfig().getSecurity().getEndpoints().get("/printer").getPassword());

        // Sending a new real secret must update it
        Config updated = new Config();
        updated.getServer().getAuthentication().setEnabled(true);
        updated.getServer().getAuthentication().setToken("new-token");
        updated.getWebhook().setSecret("new-secret");
        Config.EndpointRule updatedRule = new Config.EndpointRule();
        updatedRule.setEnabled(true);
        updatedRule.setPassword("new-pass");
        updated.getSecurity().getEndpoints().put("/printer", updatedRule);
        service.loadFromJson(updated.toJson());

        assertEquals("new-token", service.getConfig().getServer().getAuthentication().getToken());
        assertEquals("new-secret", service.getConfig().getWebhook().getSecret());
        assertEquals("new-pass", service.getConfig().getSecurity().getEndpoints().get("/printer").getPassword());
    }

    @Test
    public void setServerConfig_preservesMaskedToken() throws Exception {
        Config initial = new Config();
        initial.getServer().getAuthentication().setEnabled(true);
        initial.getServer().getAuthentication().setToken("keep-me-token");
        service.loadFromJson(initial.toJson());

        Config.Server incoming = new Config.Server();
        incoming.setPort(58000);
        incoming.getAuthentication().setEnabled(true);
        incoming.getAuthentication().setToken("***");
        service.setServerConfig(incoming);

        assertEquals(58000, service.getConfig().getServer().getPort());
        assertEquals("keep-me-token", service.getConfig().getServer().getAuthentication().getToken());
    }
}
