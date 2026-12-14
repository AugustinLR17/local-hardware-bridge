package io.github.augustinlr17.localhardwarebridge.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;
import io.github.augustinlr17.localhardwarebridge.AppHome;
import io.github.augustinlr17.localhardwarebridge.dtos.Config;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

@Log4j2
public class ConfigService {
    public static final String MASKED_SECRET = "***";

    private static final String CONFIG_FILENAME = "config.json";
    private static final String PRINTER_PLACEHOLDER = "";
    private static final Set<PosixFilePermission> OWNER_READ_WRITE =
            PosixFilePermissions.fromString("rw-------");

    private static final class EnvOverrideState {
        boolean bindOverridden;
        String diskBind;

        boolean portOverridden;
        int diskPort;

        boolean authOverridden;
        boolean diskAuthEnabled;
        String diskAuthToken;

        boolean corsOverridden;
        boolean diskAllowAllOrigins;
        List<String> diskAllowedOrigins;

        boolean mockOverridden;
        boolean diskMockMode;

        boolean hasAnyOverride() {
            return bindOverridden || portOverridden || authOverridden || corsOverridden || mockOverridden;
        }

        void clear() {
            bindOverridden = false;
            diskBind = null;
            portOverridden = false;
            diskPort = 0;
            authOverridden = false;
            diskAuthEnabled = false;
            diskAuthToken = null;
            corsOverridden = false;
            diskAllowAllOrigins = true;
            diskAllowedOrigins = null;
            mockOverridden = false;
            diskMockMode = false;
        }
    }

    private final EnvOverrideState envOverrideState = new EnvOverrideState();

    private static final Pattern TOKEN_SECRET_PATTERN =
            Pattern.compile("\"token\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)+\"");
    private static final Pattern WEBHOOK_SECRET_PATTERN =
            Pattern.compile("\"secret\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)+\"");
    private static final Pattern PASSWORD_SECRET_PATTERN =
            Pattern.compile("\"password\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)+\"");

    // Singleton MUST be initialized AFTER all static final constants & Patterns above
    // so first-boot constructor save()/redactSecrets() never observes null static fields.
    @Getter
    private static final ConfigService instance = new ConfigService();

    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Getter
    private final AtomicReference<Config> config = new AtomicReference<>(new Config());

    public Config getConfig() {
        return config.get();
    }

    private ConfigService() {
        try {
            loadFromFile(AppHome.resolve(CONFIG_FILENAME).getAbsolutePath());
        } catch (Exception e) {
            log.warn("Failed loading config, creating new file");
            save();
        }
        applyEnvironmentOverrides();
    }

    /**
     * Redacts sensitive secret string values ({@code token}, {@code secret}, {@code password})
     * in a JSON payload before logging or returning over HTTP. Null and empty values are kept intact.
     */
    public static String redactSecrets(String json) {
        if (json == null) {
            return null;
        }
        String masked = TOKEN_SECRET_PATTERN.matcher(json).replaceAll("\"token\":\"" + MASKED_SECRET + "\"");
        masked = WEBHOOK_SECRET_PATTERN.matcher(masked).replaceAll("\"secret\":\"" + MASKED_SECRET + "\"");
        masked = PASSWORD_SECRET_PATTERN.matcher(masked).replaceAll("\"password\":\"" + MASKED_SECRET + "\"");
        return masked;
    }

    /**
     * Applies optional environment variable and {@code -Dlhb.*} system property overrides
     * in memory without overwriting {@code config.json} on disk.
     */
    public synchronized void applyEnvironmentOverrides() {
        applyEnvironmentOverrides(System::getenv, System::getProperty);
    }

    synchronized void applyEnvironmentOverrides(Function<String, String> envLookup,
                                                Function<String, String> propLookup) {
        applyEnvironmentOverrides(config.get(), envOverrideState, envLookup, propLookup);
    }

    synchronized void resetEnvironmentOverridesForTest() {
        envOverrideState.clear();
    }

    static void applyEnvironmentOverrides(Config target,
                                          Function<String, String> envLookup,
                                          Function<String, String> propLookup) {
        applyEnvironmentOverrides(target, null, envLookup, propLookup);
    }

    private static void applyEnvironmentOverrides(Config target,
                                                  EnvOverrideState state,
                                                  Function<String, String> envLookup,
                                                  Function<String, String> propLookup) {
        if (target == null) {
            return;
        }

        String bind = resolveOverride(envLookup, propLookup, "LHB_BIND", "lhb.bind");
        if (bind != null && !bind.isBlank()) {
            if (state != null && !state.bindOverridden) {
                state.diskBind = target.getServer().getBind();
                state.bindOverridden = true;
            }
            target.getServer().setBind(bind.trim());
            log.info("Applied LHB_BIND override: {}", bind.trim());
        }

        String portStr = resolveOverride(envLookup, propLookup, "LHB_PORT", "lhb.port");
        if (portStr != null && !portStr.isBlank()) {
            try {
                int port = Integer.parseInt(portStr.trim());
                if (port >= 1 && port <= 65535) {
                    if (state != null && !state.portOverridden) {
                        state.diskPort = target.getServer().getPort();
                        state.portOverridden = true;
                    }
                    target.getServer().setPort(port);
                    log.info("Applied LHB_PORT override: {}", port);
                } else {
                    log.warn("Ignoring out-of-range LHB_PORT override (must be 1-65535): {}", portStr.trim());
                }
            } catch (NumberFormatException e) {
                log.warn("Ignoring invalid LHB_PORT override: {}", portStr.trim());
            }
        }

        String token = resolveOverride(envLookup, propLookup, "LHB_TOKEN", "lhb.token");
        if (token != null && !token.isBlank()) {
            if (state != null && !state.authOverridden) {
                state.diskAuthEnabled = target.getServer().getAuthentication().isEnabled();
                state.diskAuthToken = target.getServer().getAuthentication().getToken();
                state.authOverridden = true;
            }
            target.getServer().getAuthentication().setEnabled(true);
            target.getServer().getAuthentication().setToken(token);
            log.info("Applied LHB_TOKEN override (authentication enabled)");
        }

        String origins = resolveOverride(envLookup, propLookup,
                "LHB_ALLOWED_ORIGINS", "lhb.allowedOrigins", "lhb.allowed-origins");
        if (origins != null) {
            List<String> parsed = new ArrayList<>();
            for (String part : origins.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    parsed.add(trimmed);
                }
            }
            if (state != null && !state.corsOverridden) {
                state.diskAllowAllOrigins = target.getServer().getCors().isAllowAllOrigins();
                List<String> existingOrigins = target.getServer().getCors().getAllowedOrigins();
                state.diskAllowedOrigins = existingOrigins != null ? new ArrayList<>(existingOrigins) : new ArrayList<>();
                state.corsOverridden = true;
            }
            target.getServer().getCors().setAllowAllOrigins(false);
            target.getServer().getCors().setAllowedOrigins(parsed);
            log.info("Applied LHB_ALLOWED_ORIGINS override ({} origin(s), allowAllOrigins=false)", parsed.size());
        }

        String mock = resolveOverride(envLookup, propLookup, "LHB_MOCK", "lhb.mock");
        if (mock != null && !mock.isBlank()) {
            String trimmed = mock.trim();
            if ("true".equalsIgnoreCase(trimmed) || "1".equals(trimmed)) {
                if (state != null && !state.mockOverridden) {
                    state.diskMockMode = target.getPrinter().isMockMode();
                    state.mockOverridden = true;
                }
                target.getPrinter().setMockMode(true);
                log.info("Applied LHB_MOCK override: mockMode=true");
            } else if ("false".equalsIgnoreCase(trimmed) || "0".equals(trimmed)) {
                if (state != null && !state.mockOverridden) {
                    state.diskMockMode = target.getPrinter().isMockMode();
                    state.mockOverridden = true;
                }
                target.getPrinter().setMockMode(false);
                log.info("Applied LHB_MOCK override: mockMode=false");
            } else {
                log.warn("Ignoring invalid LHB_MOCK override: {}", trimmed);
            }
        }
    }

    private static String resolveOverride(Function<String, String> envLookup,
                                          Function<String, String> propLookup,
                                          String envName,
                                          String... propNames) {
        if (propLookup != null) {
            for (String propName : propNames) {
                String val = propLookup.apply(propName);
                if (val != null) {
                    return val;
                }
            }
        }
        return envLookup != null ? envLookup.apply(envName) : null;
    }

    private static void preserveMaskedSecrets(Config previous, Config incoming) {
        if (previous == null || incoming == null) {
            return;
        }
        if (incoming.getServer() != null && incoming.getServer().getAuthentication() != null
                && MASKED_SECRET.equals(incoming.getServer().getAuthentication().getToken())
                && previous.getServer() != null && previous.getServer().getAuthentication() != null) {
            incoming.getServer().getAuthentication().setToken(previous.getServer().getAuthentication().getToken());
        }
        if (incoming.getWebhook() != null
                && MASKED_SECRET.equals(incoming.getWebhook().getSecret())
                && previous.getWebhook() != null) {
            incoming.getWebhook().setSecret(previous.getWebhook().getSecret());
        }
        if (incoming.getSecurity() != null && incoming.getSecurity().getEndpoints() != null
                && previous.getSecurity() != null && previous.getSecurity().getEndpoints() != null) {
            Map<String, Config.EndpointRule> prevEndpoints = previous.getSecurity().getEndpoints();
            for (Map.Entry<String, Config.EndpointRule> entry : incoming.getSecurity().getEndpoints().entrySet()) {
                Config.EndpointRule rule = entry.getValue();
                if (rule != null && MASKED_SECRET.equals(rule.getPassword())) {
                    Config.EndpointRule prevRule = prevEndpoints.get(entry.getKey());
                    rule.setPassword(prevRule != null ? prevRule.getPassword() : null);
                }
            }
        }
    }

    public synchronized void loadFromJson(String json) throws JsonProcessingException {
        log.info("Loading config from JSON: {}", redactSecrets(json));
        Config previous = config.get();
        Config incoming = objectMapper.readValue(json, Config.class);
        preserveMaskedSecrets(previous, incoming);
        config.set(incoming);
    }

    public synchronized void loadFromFile(String filename) throws IOException {
        log.info("Loading config from file: {}", filename);
        config.set(objectMapper.readValue(new File(filename), Config.class));
        envOverrideState.clear();
    }

    private Config buildPersistableConfig() throws IOException {
        Config current = config.get();
        if (!envOverrideState.hasAnyOverride()) {
            return current;
        }
        Config copy = objectMapper.readValue(objectMapper.writeValueAsBytes(current), Config.class);
        if (envOverrideState.bindOverridden) {
            copy.getServer().setBind(envOverrideState.diskBind);
        }
        if (envOverrideState.portOverridden) {
            copy.getServer().setPort(envOverrideState.diskPort);
        }
        if (envOverrideState.authOverridden) {
            copy.getServer().getAuthentication().setEnabled(envOverrideState.diskAuthEnabled);
            copy.getServer().getAuthentication().setToken(envOverrideState.diskAuthToken);
        }
        if (envOverrideState.corsOverridden) {
            copy.getServer().getCors().setAllowAllOrigins(envOverrideState.diskAllowAllOrigins);
            copy.getServer().getCors().setAllowedOrigins(
                    envOverrideState.diskAllowedOrigins != null
                            ? new ArrayList<>(envOverrideState.diskAllowedOrigins)
                            : new ArrayList<>());
        }
        if (envOverrideState.mockOverridden) {
            copy.getPrinter().setMockMode(envOverrideState.diskMockMode);
        }
        return copy;
    }

    private static void enforceOwnerOnlyPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_READ_WRITE);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows)
        } catch (IOException e) {
            log.warn("Could not enforce owner-only permissions on {}: {}", path, e.getMessage());
        }
    }

    public synchronized void save() {
        File target = AppHome.resolve(CONFIG_FILENAME);
        Config persistable;
        try {
            persistable = buildPersistableConfig();
        } catch (Exception e) {
            log.error("Failed to prepare config snapshot for saving", e);
            return;
        }
        try {
            // Write to a temp file in the same directory, then atomically move into place
            // so a crash mid-write cannot corrupt the existing config.
            File dir = target.getAbsoluteFile().getParentFile();
            File temp = File.createTempFile("config", ".tmp", dir);
            try {
                Path tempPath = temp.toPath();
                enforceOwnerOnlyPermissions(tempPath);
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp, persistable);
                Path targetPath = target.toPath();
                try {
                    Files.move(tempPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
                enforceOwnerOnlyPermissions(targetPath);
            } finally {
                // Best-effort cleanup if the move did not consume the temp file.
                try {
                    Files.deleteIfExists(temp.toPath());
                } catch (IOException deleteEx) {
                    log.warn("Could not delete temp config file: {}", temp, deleteEx);
                }
            }
        } catch (Exception e) {
            log.error("Failed to save config file atomically, falling back to direct write", e);
            try {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(target, persistable);
                enforceOwnerOnlyPermissions(target.toPath());
            } catch (Exception ex) {
                log.error("Failed to save config file", ex);
            }
        }
    }

    public synchronized void addPrintTypeToList(String printType) {
        config.get().getPrinter().getMappings().add(new Config.PrinterMapping(printType, PRINTER_PLACEHOLDER, false, true, 0));
        save();
    }

    // --- Thread-safe mutation helpers ---
    // All config mutations from HTTP handlers MUST go through these synchronized
    // methods. Direct in-place mutation of the Config object's nested ArrayLists
    // (e.g. config.getPrinter().getMappings().add(...)) is a data race because the
    // AtomicReference only guards the reference swap, not concurrent in-place edits.

    public synchronized void mutatePrinterMappings(Consumer<ArrayList<Config.PrinterMapping>> mutator) {
        mutator.accept(config.get().getPrinter().getMappings());
        save();
    }

    public synchronized void mutateSerialMappings(Consumer<ArrayList<Config.SerialMapping>> mutator) {
        mutator.accept(config.get().getSerial().getMappings());
        save();
    }

    public synchronized void setPrinterEnabled(boolean enabled) {
        config.get().getPrinter().setEnabled(enabled);
        save();
    }

    public synchronized void setSerialEnabled(boolean enabled) {
        config.get().getSerial().setEnabled(enabled);
        save();
    }

    public synchronized void setServerConfig(Config.Server updated) {
        Config current = config.get();
        if (updated != null && updated.getAuthentication() != null
                && MASKED_SECRET.equals(updated.getAuthentication().getToken())
                && current.getServer() != null && current.getServer().getAuthentication() != null) {
            updated.getAuthentication().setToken(current.getServer().getAuthentication().getToken());
        }
        current.setServer(updated);
        save();
    }

    public synchronized void setDownloaderConfig(Config.Downloader updated) {
        config.get().setDownloader(updated);
        save();
    }

    public synchronized void setGuiConfig(Config.GUI updated) {
        config.get().setGui(updated);
        save();
    }

    public synchronized void setUpdateConfig(Config.Update updated) {
        config.get().setUpdate(updated);
        save();
    }
}
