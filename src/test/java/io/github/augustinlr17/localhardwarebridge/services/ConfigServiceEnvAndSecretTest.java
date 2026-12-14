package io.github.augustinlr17.localhardwarebridge.services;

import io.github.augustinlr17.localhardwarebridge.dtos.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        service.resetEnvironmentOverridesForTest();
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

    @Test
    public void save_doesNotPersistEnvOverridesLikeLhbTokenAndSetsOwnerOnlyPermissions() throws Exception {
        File configFile = new File("config.json");
        boolean existedBefore = configFile.exists();
        byte[] bytesBefore = existedBefore ? Files.readAllBytes(configFile.toPath()) : null;

        try {
            // Establish baseline disk config with auth disabled and no token
            Config baseline = new Config();
            baseline.getServer().setBind("127.0.0.1");
            baseline.getServer().setPort(57212);
            baseline.getServer().getAuthentication().setEnabled(false);
            baseline.getServer().getAuthentication().setToken(null);
            baseline.getServer().getCors().setAllowAllOrigins(true);
            baseline.getPrinter().setMockMode(false);
            service.resetEnvironmentOverridesForTest();
            service.loadFromJson(baseline.toJson());
            service.save();

            // Apply environment overrides in memory
            Map<String, String> env = new HashMap<>();
            env.put("LHB_BIND", "0.0.0.0");
            env.put("LHB_PORT", "59999");
            env.put("LHB_TOKEN", "ephemeral-env-secret-do-not-write");
            env.put("LHB_ALLOWED_ORIGINS", "https://erp.example.com");
            env.put("LHB_MOCK", "true");
            service.applyEnvironmentOverrides(env::get, k -> null);

            // Re-applying overrides must NOT clobber recorded disk values
            service.applyEnvironmentOverrides(env::get, k -> null);

            // Verify overrides are active in memory
            assertEquals("0.0.0.0", service.getConfig().getServer().getBind());
            assertEquals(59999, service.getConfig().getServer().getPort());
            assertTrue(service.getConfig().getServer().getAuthentication().isEnabled());
            assertEquals("ephemeral-env-secret-do-not-write",
                    service.getConfig().getServer().getAuthentication().getToken());
            assertFalse(service.getConfig().getServer().getCors().isAllowAllOrigins());
            assertTrue(service.getConfig().getPrinter().isMockMode());

            // Perform a normal runtime mutation that triggers save() (e.g. POST /printer/mappings)
            service.mutatePrinterMappings(m -> m.add(
                    new Config.PrinterMapping("INVOICE", "Office-Laser", false, true, 0)));

            String diskJson = Files.readString(configFile.toPath(), StandardCharsets.UTF_8);
            assertFalse("LHB_TOKEN must NEVER be persisted to config.json on disk",
                    diskJson.contains("ephemeral-env-secret-do-not-write"));

            Config onDisk = new com.fasterxml.jackson.databind.ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .readValue(diskJson, Config.class);
            assertEquals("127.0.0.1", onDisk.getServer().getBind());
            assertEquals(57212, onDisk.getServer().getPort());
            assertFalse(onDisk.getServer().getAuthentication().isEnabled());
            assertNull(onDisk.getServer().getAuthentication().getToken());
            assertTrue(onDisk.getServer().getCors().isAllowAllOrigins());
            assertFalse(onDisk.getPrinter().isMockMode());
            assertEquals(1, onDisk.getPrinter().getMappings().size());
            assertEquals("INVOICE", onDisk.getPrinter().getMappings().get(0).getType());

            // Active in-memory config MUST still retain all env overrides
            assertEquals("0.0.0.0", service.getConfig().getServer().getBind());
            assertEquals(59999, service.getConfig().getServer().getPort());
            assertTrue(service.getConfig().getServer().getAuthentication().isEnabled());
            assertEquals("ephemeral-env-secret-do-not-write",
                    service.getConfig().getServer().getAuthentication().getToken());
            assertTrue(service.getConfig().getPrinter().isMockMode());

            // Verify POSIX 0600 permissions when supported
            try {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(configFile.toPath());
                assertEquals(PosixFilePermissions.fromString("rw-------"), perms);
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem
            }
        } finally {
            service.resetEnvironmentOverridesForTest();
            if (existedBefore && bytesBefore != null) {
                Files.write(configFile.toPath(), bytesBefore);
            } else {
                Files.deleteIfExists(configFile.toPath());
            }
        }
    }

    @Test
    public void testStaticConstantsDeclaredBeforeSingletonInstance() {
        // Regression test for <clinit> NPE: all static final constants & regex patterns
        // used by constructor save()/redactSecrets() MUST be declared before `instance`.
        java.lang.reflect.Field[] fields = ConfigService.class.getDeclaredFields();
        int instanceIdx = -1;
        int ownerPermsIdx = -1;
        int tokenPatIdx = -1;
        int webhookPatIdx = -1;
        int passwordPatIdx = -1;
        for (int i = 0; i < fields.length; i++) {
            String name = fields[i].getName();
            if ("instance".equals(name)) instanceIdx = i;
            else if ("OWNER_READ_WRITE".equals(name)) ownerPermsIdx = i;
            else if ("TOKEN_SECRET_PATTERN".equals(name)) tokenPatIdx = i;
            else if ("WEBHOOK_SECRET_PATTERN".equals(name)) webhookPatIdx = i;
            else if ("PASSWORD_SECRET_PATTERN".equals(name)) passwordPatIdx = i;
        }
        assertTrue("instance field missing", instanceIdx >= 0);
        assertTrue("OWNER_READ_WRITE must precede instance", ownerPermsIdx >= 0 && ownerPermsIdx < instanceIdx);
        assertTrue("TOKEN_SECRET_PATTERN must precede instance", tokenPatIdx >= 0 && tokenPatIdx < instanceIdx);
        assertTrue("WEBHOOK_SECRET_PATTERN must precede instance", webhookPatIdx >= 0 && webhookPatIdx < instanceIdx);
        assertTrue("PASSWORD_SECRET_PATTERN must precede instance", passwordPatIdx >= 0 && passwordPatIdx < instanceIdx);
    }
}
