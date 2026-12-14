package io.github.augustinlr17.localhardwarebridge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fazecast.jSerialComm.SerialPort;
import io.javalin.Javalin;
import io.javalin.community.ssl.SslPlugin;
import io.javalin.http.ContentType;
import io.javalin.http.HandlerType;
import io.javalin.util.JavalinBindException;
import io.javalin.websocket.WsContext;
import lombok.extern.log4j.Log4j2;
import io.github.augustinlr17.localhardwarebridge.dtos.*;
import io.github.augustinlr17.localhardwarebridge.interfaces.WebSocketServerInterface;
import io.github.augustinlr17.localhardwarebridge.interfaces.WebSocketServiceInterface;
import io.github.augustinlr17.localhardwarebridge.responses.PrintDocument;
import io.github.augustinlr17.localhardwarebridge.responses.PrintResult;
import io.github.augustinlr17.localhardwarebridge.services.ConfigService;
import io.github.augustinlr17.localhardwarebridge.services.UpdateService;
import io.github.augustinlr17.localhardwarebridge.utils.CertificateGenerator;
import io.github.augustinlr17.localhardwarebridge.utils.SingleInstanceGuard;
import io.github.augustinlr17.localhardwarebridge.utils.SystemdServiceGenerator;
import io.github.augustinlr17.localhardwarebridge.utils.ThreadUtil;
import io.github.augustinlr17.localhardwarebridge.websocketservices.PrinterWebSocketService;
import io.github.augustinlr17.localhardwarebridge.websocketservices.SerialWebSocketService;

import javax.print.PrintService;
import javax.print.attribute.standard.Media;
import javax.print.attribute.standard.MediaTray;
import java.awt.print.PrinterJob;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.Locale;

@Log4j2
public class Server implements WebSocketServerInterface {
    private Javalin javalinServer;

    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final ConfigService configService = ConfigService.getInstance();

    // Channel and path constants (avoid duplicated literals — java:S1192)
    private static final String NOTIFICATION_CHANNEL = "/notification";
    private static final String CONFIG_PATH = "/config.json";
    private static final String SERIAL_PREFIX = "/serial/";
    private static final String ERROR_JSON_PREFIX = "{\"error\": \"";
    private static final String ALREADY_RESTARTING = "{\"status\": \"already restarting\"}";
    private static final String SYSTEMD_PATH = "/etc/systemd/system/";
    private static final String SYSTEMCTL = "systemctl";
    private static final String NOW_FLAG = "--now";

    // Service name constants for health/logging
    private static final String PRINTER_SERVICE = "Printer";
    private static final String SERIAL_SERVICE = "Serial";
    private static final String UPDATE_SERVICE = "Update";
    private static final String WARNING_LEVEL = "WARNING";
    private static final String ENABLED_FIELD = "enabled";

    private static final long DEFAULT_MAX_PAYLOAD_BYTES = 10L * 1024 * 1024;
    private static final long MIN_TRANSPORT_PAYLOAD_BYTES = 16L * 1024 * 1024;

    private record NormalizedOriginsCache(List<String> rawSnapshot, Set<String> normalized) {}
    private static volatile NormalizedOriginsCache cachedAllowedOrigins;

    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<WsContext>> socketChannelSubscriptions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<WebSocketServiceInterface>> serviceChannelSubscriptions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<WebSocketServiceInterface> services = new ConcurrentLinkedQueue<>();

    // Services that must outlive a restart (e.g. the GUI notification listener).
    // Printer/serial services are recreated by start() and are NOT kept here.
    private final java.util.Set<WebSocketServiceInterface> persistentServices = ConcurrentHashMap.newKeySet();

    private PrinterWebSocketService printerWebSocketService;

    // Guards against overlapping restarts triggered via /system/restart.json.
    private final AtomicBoolean restarting = new AtomicBoolean(false);

    // Process start timestamp, used to report uptime in the health endpoint.
    private static final long START_TIME = System.currentTimeMillis();

    public static void main(String[] args) {
        // Defensive anchor in case Server is used as a direct entry point; the Launcher
        // already anchors before any app class loads. Idempotent, no-op outside a JAR.
        AppHome.anchor();
        Launcher.parseCliArgs(args);
        configService.applyEnvironmentOverrides();
        try {
            // Check if another instance is already running on the configured port.
            // In headless/server mode we log a warning and exit — the GUI mode shows
            // an interactive dialog instead.
            Config.Server serverConfig = ConfigService.getInstance().getConfig().getServer();
            String bind = serverConfig.getBind();
            int port = serverConfig.getPort();

            if (SingleInstanceGuard.isAlreadyRunning(bind, port)) {
                if (SingleInstanceGuard.isOurApp(bind, port)) {
                    log.warn("Another {} instance is already running on port {}. Use the GUI mode to replace it, or stop the other instance first.", Constants.APP_NAME, port);
                    System.exit(1);
                } else {
                    log.error("Port {} is already in use by another application", port);
                    System.exit(1);
                }
            }

            new Server().start();
        } catch (JavalinBindException e) {
            // Top-level entry point only: a bind failure here is fatal for the process.
            log.error("Unable to bind port, another instance is already running?");
            System.exit(1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    synchronized public void start() throws Exception {
        Config config = configService.getConfig();

        Config.Server serverConfig = config.getServer();

        // Create Javalin Server
        long transportMaxRequestSize = resolveTransportMaxPayloadBytes(config);
        javalinServer = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            cfg.http.maxRequestSize = transportMaxRequestSize;
            cfg.staticFiles.add(staticFiles -> {
                staticFiles.directory = "web";
                // Cache static assets for 1 hour. The Web UI (index.html) is small
                // and rarely changes, while Bootstrap/JS/CSS are static and large.
                // Previously "no-cache, no-store, must-revalidate" forced a full
                // reload on every visit (200-500ms overhead for POS environments).
                staticFiles.headers = java.util.Map.of(
                        "Cache-Control", "public, max-age=3600",
                        "ETag", "\"" + Constants.VERSION + "\""
                );
            });

            if (serverConfig.getTls().isEnabled()) {
                // Resolve cert/key against the absolute app home so TLS works
                // regardless of the launch working directory (see AppHome).
                String certPath = AppHome.resolve(serverConfig.getTls().getCert()).getAbsolutePath();
                String keyPath = AppHome.resolve(serverConfig.getTls().getKey()).getAbsolutePath();
                if (serverConfig.getTls().isSelfSigned()) {
                    log.info("TLS Enabled with self-signed certificate");

                    CertificateGenerator.generateSelfSignedCertificate(serverConfig.getAddress(), certPath, keyPath);

                    log.info("For first time setup, open in browser and trust the certificate: {}", serverConfig.getUri());
                }

                SslPlugin plugin = new SslPlugin(conf -> {
                    conf.insecure = false;
                    conf.securePort = serverConfig.getPort();
                    conf.pemFromPath(certPath, keyPath);
                    conf.sniHostCheck = !serverConfig.getTls().isSelfSigned();
                });
                cfg.registerPlugin(plugin);
            }
        });

        // Add WebSocket Origin & Auth check — reject the HTTP upgrade request before the WS
        // connection is established. Using wsBeforeUpgrade (HTTP context) instead
        // of wsBefore (WS context) because closeSession() in wsBefore leaves the
        // connection briefly open, allowing messages to slip through.
        javalinServer.wsBeforeUpgrade(ctx -> {
            Config currentConfig = configService.getConfig();
            Config.Server.Cors corsConfig = currentConfig.getServer().getCors();
            String origin = ctx.header("Origin");
            if (!corsConfig.isAllowAllOrigins() && origin != null && !origin.isBlank()
                    && !isOriginAllowed(origin, corsConfig) && !isSameOrigin(origin, ctx)) {
                ctx.status(403).contentType(ContentType.APPLICATION_JSON);
                flushWsUpgradeError(ctx, "{\"error\":\"Origin not allowed\"}");
                return;
            }

            Config.EndpointRule rule = resolveEndpointRule(currentConfig.getSecurity(), ctx.path());
            if (rule != null && !rule.isEnabled()) {
                ctx.status(403).contentType(ContentType.APPLICATION_JSON);
                flushWsUpgradeError(ctx, "{\"error\":\"Endpoint disabled\"}");
                return;
            }

            Config.Authentication currentAuth = currentConfig.getServer().getAuthentication();
            if (currentAuth.isEnabled()) {
                String expectedToken = currentAuth.getToken();
                if (expectedToken != null && !expectedToken.isBlank()
                        && matchesHttpCredential(ctx, expectedToken)) {
                    return;
                }
                if (rule != null && rule.getPassword() != null && !rule.getPassword().isEmpty()
                        && matchesHttpCredential(ctx, rule.getPassword())) {
                    return;
                }
                ctx.status(401).contentType(ContentType.TEXT_PLAIN);
                flushWsUpgradeError(ctx, "WebSocket authentication required");
                return;
            }

            if (rule != null && rule.getPassword() != null && !rule.getPassword().isEmpty()) {
                if (matchesHttpCredential(ctx, rule.getPassword())) {
                    return;
                }
                ctx.status(401).contentType(ContentType.TEXT_PLAIN);
                flushWsUpgradeError(ctx, "WebSocket authentication required");
            }
        });

        // Add WebSocket config (message size limits, pings) — runs after auth passes
        javalinServer.wsBefore(ctx -> {
            ctx.onConnect(wsConnectContext -> {
                long wsMaxSize = resolveTransportMaxPayloadBytes(configService.getConfig());
                wsConnectContext.session.getPolicy().setMaxBinaryMessageSize(wsMaxSize);
                wsConnectContext.session.getPolicy().setMaxTextMessageSize(wsMaxSize);

                wsConnectContext.enableAutomaticPings(5, TimeUnit.SECONDS);
            });
        });

        // Add WebSocket Printer Service
        Config.Printer printerConfig = config.getPrinter();
        if (printerConfig.isEnabled()) {
            printerWebSocketService = new PrinterWebSocketService();
            printerWebSocketService.start();

            javalinServer.ws(printerWebSocketService.getChannel(), ws -> {
                ws.onConnect(ctx -> {
                    log.info("{} connected to {}", ctx.host(), printerWebSocketService.getChannel());

                    addSocketToChannel(printerWebSocketService.getChannel(), ctx);
                });

                ws.onClose(ctx -> {
                    log.info("{} disconnected from {}", ctx.host(), printerWebSocketService.getChannel());

                    removeSocketFromChannel(printerWebSocketService.getChannel(), ctx);
                });

                ws.onMessage(ctx -> {
                    String msg = ctx.message();
                    log.info("{} sent message to {} ({} chars)", ctx.host(), printerWebSocketService.getChannel(), msg != null ? msg.length() : 0);

                    messageToService("/printer", msg);
                });
            });

            registerService(printerWebSocketService);
        }

        // Add WebSocket Serial Service
        Config.Serial serialConfig = config.getSerial();
        if (serialConfig.isEnabled()) {
            serialConfig.getMappings().forEach(mapping -> {
                try {
                    log.info("Starting SerialWebSocketService: {}", mapping.toString());
                    SerialWebSocketService serialWebSocketService = new SerialWebSocketService(mapping);
                    serialWebSocketService.start();

                    registerService(serialWebSocketService);

                    javalinServer.ws(serialWebSocketService.getChannel(), ws -> {
                        ws.onConnect(ctx -> {
                            log.info("{} connected to {}", ctx.host(), serialWebSocketService.getChannel());

                            addSocketToChannel(serialWebSocketService.getChannel(), ctx);
                        });

                        ws.onClose(ctx -> {
                            log.info("{} disconnected from {}", ctx.host(), serialWebSocketService.getChannel());

                            removeSocketFromChannel(serialWebSocketService.getChannel(), ctx);
                        });

                        ws.onMessage(ctx -> {
                            String msg = ctx.message();
                            log.info("{} sent message to {} ({} chars)", ctx.host(), serialWebSocketService.getChannel(), msg != null ? msg.length() : 0);

                            messageToService(serialWebSocketService.getChannel(), msg);
                        });

                        ws.onBinaryMessage(ctx -> {
                            byte[] data = ctx.data();
                            log.info("{} sent binary message to {} ({} bytes)", ctx.host(), serialWebSocketService.getChannel(), data != null ? data.length : 0);

                            messageToService(serialWebSocketService.getChannel(), data);
                        });
                    });
                } catch (Exception e) {
                    String message = "Failed to start SerialWebSocketService for " + mapping.getType() + ": " + e.getMessage();
                    log.error(message);

                    try {
                        messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("ERROR", SERIAL_SERVICE, message)));
                    } catch (JsonProcessingException ex) {
                        log.error("Failed to send notification: {}", ex.getMessage());
                    }
                }
            });
        }

        // Strict CORS + Chromium Private Network Access (PNA) handler BEFORE auth.
        // Handles both OPTIONS preflights and regular requests consistently using live config.
        javalinServer.before(ctx -> {
            Config.Server.Cors corsConfig = configService.getConfig().getServer().getCors();
            String origin = ctx.header("Origin");

            if (ctx.method() == HandlerType.OPTIONS) {
                boolean allowed = corsConfig.isAllowAllOrigins()
                        || isOriginAllowed(origin, corsConfig)
                        || isSameOrigin(origin, ctx);
                if (!allowed) {
                    ctx.status(403).contentType(ContentType.APPLICATION_JSON).result("{\"error\":\"Origin not allowed\"}");
                    ctx.skipRemainingHandlers();
                    return;
                }
                if (origin != null && !origin.isBlank()) {
                    ctx.header("Access-Control-Allow-Origin", origin.trim());
                    ctx.header("Vary", "Origin");
                } else {
                    ctx.header("Access-Control-Allow-Origin", "*");
                }
                ctx.header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
                ctx.header("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Requested-With, X-Bridge-Token, X-Confirm");
                ctx.header("Access-Control-Allow-Private-Network", "true");
                ctx.header("Access-Control-Max-Age", "3600");
                ctx.status(200);
                ctx.skipRemainingHandlers();
                return;
            }

            if (corsConfig.isAllowAllOrigins()) {
                if (origin != null && !origin.isBlank()) {
                    ctx.header("Access-Control-Allow-Origin", origin.trim());
                    ctx.header("Vary", "Origin");
                } else {
                    ctx.header("Access-Control-Allow-Origin", "*");
                }
                if ("true".equalsIgnoreCase(ctx.header("Access-Control-Request-Private-Network"))) {
                    ctx.header("Access-Control-Allow-Private-Network", "true");
                }
            } else if (origin != null && !origin.isBlank()) {
                if (isOriginAllowed(origin, corsConfig)) {
                    ctx.header("Access-Control-Allow-Origin", origin.trim());
                    ctx.header("Vary", "Origin");
                    if ("true".equalsIgnoreCase(ctx.header("Access-Control-Request-Private-Network"))) {
                        ctx.header("Access-Control-Allow-Private-Network", "true");
                    }
                } else if (!isSameOrigin(origin, ctx)) {
                    ctx.status(403).contentType(ContentType.APPLICATION_JSON).result("{\"error\":\"Origin not allowed\"}");
                    ctx.skipRemainingHandlers();
                    return;
                }
            }
        });

        // Add HTTP Auth & endpoint security
        javalinServer.before(ctx -> {
            // CORS preflight (OPTIONS) is already handled by the before() above.
            // Skip auth entirely so the preflight always returns 200 with CORS
            // headers — otherwise the browser blocks the actual request.
            if (ctx.method() == HandlerType.OPTIONS) {
                return;
            }

            Config currentConfig = configService.getConfig();
            String path = ctx.path();

            // Health endpoints must always be reachable without authentication so that
            // Docker/Kubernetes/load-balancer/ERP health probes and monitoring work regardless of
            // the global token or endpoint security configuration.
            if ("/system/health".equals(path) || "/health".equals(path)) {
                return;
            }

            // Find matching endpoint rule: exact match first, then prefix match (e.g. /serial/*)
            Config.EndpointRule rule = resolveEndpointRule(currentConfig.getSecurity(), path);

            // Critical endpoints required for the Web UI must always stay enabled
            if (CONFIG_PATH.equals(path)) {
                rule = null; // ignore any disable/password rule
            }

            // Block disabled endpoints with 403 — this must run before the global token
            // check so that a valid token does NOT bypass an endpoint that has been
            // explicitly disabled. (e.g. /printer disabled on a quality-control zone.)
            if (rule != null && !rule.isEnabled()) {
                ctx.res().sendError(403, "Endpoint disabled");
                ctx.skipRemainingHandlers();
                return;
            }

            // Check global token if enabled — read live from configService so that
            // changes via PUT /config.json or PUT /system/server.json take effect
            // immediately without requiring a server restart.
            Config.Authentication currentAuth = currentConfig.getServer().getAuthentication();
            if (currentAuth.isEnabled()) {
                String expectedToken = currentAuth.getToken();
                if (expectedToken != null && !expectedToken.isBlank()
                        && matchesHttpCredential(ctx, expectedToken)) {
                    return;
                }

                // Per-endpoint password accepted as alternative to global token
                if (rule != null && rule.getPassword() != null && !rule.getPassword().isEmpty()
                        && matchesHttpCredential(ctx, rule.getPassword())) {
                    return;
                }

                ctx.header("WWW-Authenticate", "Basic realm=\"Token required\"");
                ctx.res().sendError(401, "Token mismatch");
                ctx.skipRemainingHandlers();
                return;
            }

            // Check endpoint-specific password if set (only reached when global auth is
            // disabled OR no global token is configured — a valid global token returns
            // above before reaching this point).
            if (rule != null && rule.getPassword() != null && !rule.getPassword().isEmpty()) {
                if (matchesHttpCredential(ctx, rule.getPassword())) {
                    return;
                }
                ctx.header("WWW-Authenticate", "Basic realm=\"Password required\"");
                ctx.res().sendError(401, "Password mismatch");
                ctx.skipRemainingHandlers();
            }
        });

        // Add HTTP API endpoints
        registerConfigEndpoints();
        registerPrinterEndpoints();
        registerSerialEndpoints();
        registerSystemEndpoints();
        registerUpdateEndpoints();

        // Re-attach services that must survive a restart (stop() removed them).
        for (WebSocketServiceInterface service : persistentServices) {
            registerService(service);
        }

        try {
            javalinServer.start(serverConfig.getBind(), serverConfig.getPort());
            log.info("{} {} running on {}", Constants.APP_NAME, Constants.VERSION, serverConfig.getUri());
            // A successful bind means a staged auto-update (if any) booted OK —
            // clear its boot marker so the startup check won't roll it back.
            UpdateService.getInstance().commitStagedUpdate();
        } catch (JavalinBindException e) {
            // Do NOT kill the process here: callers (GUI.restart, the restart thread, main)
            // decide how to handle a bind failure. Rethrow so they can log/recover.
            log.error("Unable to bind port {}, another instance is already running?", serverConfig.getPort());
            throw e;
        }

        // Start the update checker scheduler (if enabled in config)
        UpdateService.getInstance().startScheduledChecks();
    }

    synchronized public void stop() throws Exception {
        // Stop the update scheduler before the server shuts down
        UpdateService.getInstance().stopScheduledChecks();

        for (Iterator<WebSocketServiceInterface> it = services.iterator(); it.hasNext(); ) {
            WebSocketServiceInterface service = it.next();
            unregisterService(service);
            service.stop();
            it.remove();
        }

        if (javalinServer != null) {
            javalinServer.stop();
        }
    }

    /**
     * Constant-time string comparison to avoid leaking secrets via timing side-channels.
     * Returns false if either argument is null.
     */
    private static boolean constantTimeEquals(String provided, String expected) {
        if (provided == null || expected == null) {
            return false;
        }
        return MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Extract the token from an {@code Authorization: Bearer <token>} header.
     * Returns null if the header is missing or not a Bearer credential.
     */
    private static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null) {
            return null;
        }
        // RFC 7235: the auth scheme is case-insensitive ("Bearer", "bearer", "BEARER" are all valid).
        String trimmed = authorizationHeader.trim();
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("bearer ")) {
            return null;
        }
        return trimmed.substring("bearer ".length());
    }

    /**
     * Normalizes an HTTP Origin value ({@code scheme://host[:port]}) with case-insensitive
     * scheme and host. Returns {@code null} for invalid origins or origins containing path/query/userinfo.
     */
    static String normalizeOrigin(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            if ((uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || uri.getRawUserInfo() != null) {
                return null;
            }
            int port = uri.getPort();
            StringBuilder sb = new StringBuilder();
            sb.append(scheme.toLowerCase(Locale.ROOT)).append("://").append(host.toLowerCase(Locale.ROOT));
            if (port != -1) {
                sb.append(':').append(port);
            }
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static long resolveTransportMaxPayloadBytes(Config config) {
        long maxPayloadBytes = (config != null && config.getPrintJobs() != null
                && config.getPrintJobs().getMaxPayloadBytes() > 0)
                ? config.getPrintJobs().getMaxPayloadBytes()
                : DEFAULT_MAX_PAYLOAD_BYTES;
        return Math.max(MIN_TRANSPORT_PAYLOAD_BYTES, maxPayloadBytes * 2L);
    }

    /**
     * Writes and flushes an HTTP error body directly to the servlet response during
     * {@code wsBeforeUpgrade}. Javalin 6's {@code JavalinJettyServlet} does not flush
     * deferred {@code ctx.result(...)} streams on WebSocket upgrade routes, so writing
     * directly guarantees clients receive the JSON/text error payload instead of an empty body.
     */
    private static void flushWsUpgradeError(io.javalin.http.Context ctx, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ctx.res().setContentLength(bytes.length);
        try {
            ctx.res().getOutputStream().write(bytes);
            ctx.res().getOutputStream().flush();
        } catch (java.io.IOException e) {
            log.debug("Failed writing WebSocket upgrade error response: {}", e.getMessage());
        }
        ctx.skipRemainingHandlers();
    }

    private static Config.EndpointRule resolveEndpointRule(Config.Security security, String path) {
        if (security == null || security.getEndpoints() == null || path == null) {
            return null;
        }
        Config.EndpointRule rule = security.getEndpoints().get(path);
        if (rule == null) {
            // Try prefix match for dynamic paths like /serial/SCALE → /serial/{type}
            if (path.startsWith(SERIAL_PREFIX)) {
                rule = security.getEndpoints().get("/serial/{type}");
            } else if (path.startsWith("/printer/mappings/")) {
                // /printer/mappings/{type} → /printer/{type}
                rule = security.getEndpoints().get("/printer/{type}");
            }
        }
        return rule;
    }

    /**
     * Checks whether the HTTP/WS-upgrade context carries a credential matching {@code expected}
     * via Bearer header, {@code X-Bridge-Token}, HTTP Basic Auth password, or {@code ?token=} query param.
     */
    private static boolean matchesHttpCredential(io.javalin.http.Context ctx, String expected) {
        if (expected == null || expected.isEmpty()) {
            return false;
        }
        try {
            String bearer = extractBearerToken(ctx.header("Authorization"));
            if (bearer != null && constantTimeEquals(bearer, expected)) {
                return true;
            }
            String bridgeToken = ctx.header("X-Bridge-Token");
            if (bridgeToken != null && constantTimeEquals(bridgeToken, expected)) {
                return true;
            }
            if (ctx.basicAuthCredentials() != null
                    && constantTimeEquals(ctx.basicAuthCredentials().getPassword(), expected)) {
                return true;
            }
            String queryToken = ctx.queryParam("token");
            if (queryToken != null && constantTimeEquals(queryToken, expected)) {
                return true;
            }
        } catch (Exception e) {
            // Malformed Basic Auth header or missing credentials — treat as mismatch
        }
        return false;
    }

    private static Set<String> getNormalizedAllowedOrigins(List<String> allowedOrigins) {
        NormalizedOriginsCache cache = cachedAllowedOrigins;
        if (cache != null && cache.rawSnapshot().equals(allowedOrigins)) {
            return cache.normalized();
        }
        List<String> snapshot = new ArrayList<>(allowedOrigins);
        Set<String> normalized = new HashSet<>(Math.max(4, snapshot.size() * 2));
        for (String allowed : snapshot) {
            String normalizedAllowed = normalizeOrigin(allowed);
            if (normalizedAllowed != null) {
                normalized.add(normalizedAllowed);
            }
        }
        Set<String> immutable = Collections.unmodifiableSet(normalized);
        cachedAllowedOrigins = new NormalizedOriginsCache(snapshot, immutable);
        return immutable;
    }

    /**
     * Evaluates whether {@code origin} is permitted under {@code corsConfig}.
     * When {@code allowAllOrigins} is {@code false}, only origins matching an entry
     * in {@code allowedOrigins} (trimmed, case-insensitive scheme+host) are allowed;
     * an empty allowlist denies all cross-origin requests.
     */
    static boolean isOriginAllowed(String origin, Config.Server.Cors corsConfig) {
        if (corsConfig == null || corsConfig.isAllowAllOrigins()) {
            return true;
        }
        String normalizedOrigin = normalizeOrigin(origin);
        if (normalizedOrigin == null) {
            return false;
        }
        List<String> allowedOrigins = corsConfig.getAllowedOrigins();
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            return false;
        }
        return getNormalizedAllowedOrigins(allowedOrigins).contains(normalizedOrigin);
    }

    private static boolean isSameOrigin(String origin, io.javalin.http.Context ctx) {
        return isSameOrigin(origin, configService.getConfig().getServer());
    }

    /**
     * Checks whether {@code origin} matches this bridge's own configured origin without trusting
     * the incoming HTTP {@code Host} header (prevents DNS-rebinding bypasses).
     */
    static boolean isSameOrigin(String origin, Config.Server serverConfig) {
        if (serverConfig == null) {
            return false;
        }
        String normalizedOrigin = normalizeOrigin(origin);
        if (normalizedOrigin == null) {
            return false;
        }
        java.net.URI uri = java.net.URI.create(normalizedOrigin);
        boolean tlsEnabled = serverConfig.getTls() != null && serverConfig.getTls().isEnabled();
        String expectedScheme = tlsEnabled ? "https" : "http";
        if (!expectedScheme.equals(uri.getScheme())) {
            return false;
        }
        int originPort = uri.getPort();
        if (originPort == -1) {
            originPort = tlsEnabled ? 443 : 80;
        }
        if (originPort != serverConfig.getPort()) {
            return false;
        }
        String originHost = stripBrackets(uri.getHost());
        if (isLoopbackHost(originHost)) {
            return true;
        }
        String configuredAddress = serverConfig.getAddress();
        if (configuredAddress != null) {
            String normalizedAddress = stripBrackets(configuredAddress.trim().toLowerCase(Locale.ROOT));
            if (!normalizedAddress.isEmpty()
                    && !"0.0.0.0".equals(normalizedAddress)
                    && !"::".equals(normalizedAddress)
                    && !"*".equals(normalizedAddress)) {
                return normalizedAddress.equals(originHost);
            }
        }
        return false;
    }

    private static String stripBrackets(String host) {
        if (host != null && host.length() >= 2 && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = stripBrackets(host.toLowerCase(Locale.ROOT));
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
    }

    /**
     * Mask sensitive fields (authentication token, webhook secret, and endpoint passwords)
     * in a config JSON before returning it via API.
     */
    private static String maskToken(String json) {
        return ConfigService.redactSecrets(json);
    }

    /**
     * Check whether the caller provided a confirmation parameter for destructive
     * operations (rollback, apply, restart). This prevents accidental triggers
     * from automated tools or curious users who just POST to the endpoint.
     *
     * Accepts either:
     * - query param: ?confirm=true
     * - header: X-Confirm: true
     *
     * @param ctx the Javalin context
     * @return true if confirmation is provided
     */
    private static boolean isConfirmed(io.javalin.http.Context ctx) {
        String confirm = ctx.queryParam("confirm");
        if (confirm == null) {
            confirm = ctx.header("X-Confirm");
        }
        return "true".equalsIgnoreCase(confirm);
    }

    /*
     * Service to Server listener
     */
    @Override
    public void messageToServer(String channel, String message) {
        log.debug("Received data from channel: {}, Data: {}", channel, message);

        ConcurrentLinkedQueue<WsContext> connectionList = socketChannelSubscriptions.getOrDefault(channel, new ConcurrentLinkedQueue<>());

        for (Iterator<WsContext> it = connectionList.iterator(); it.hasNext(); ) {
            try {
                WsContext conn = it.next();
                conn.send(message);
            } catch (Exception e) {
                log.warn("Exception {}: {}, removing connection from list", e.getClass().getSimpleName(), e.getMessage());
                it.remove();
            }
        }
    }

    @Override
    public void messageToServer(String channel, byte[] message) {
        log.debug("Received data from channel: {}, Data: {}", channel, message);

        ConcurrentLinkedQueue<WsContext> connectionList = socketChannelSubscriptions.getOrDefault(channel, new ConcurrentLinkedQueue<>());

        for (Iterator<WsContext> it = connectionList.iterator(); it.hasNext(); ) {
            WsContext conn = it.next();
            try {
                conn.send(ByteBuffer.wrap(message));
            } catch (Exception e) {
                log.warn("Exception: Removing connection from list");
                it.remove();
            }
        }
    }

    /*
     * Service to Service listener
     */
    @Override
    public void messageToService(String channel, String message) {
        ConcurrentLinkedQueue<WebSocketServiceInterface> services = getServicesForChannel(channel);
        for (WebSocketServiceInterface service : services) {
            log.debug("Sending: {} to channel: {}, service = {}", message, channel, service.getClass().getSimpleName());

            service.messageToService(message);
        }
    }

    @Override
    public void messageToService(String channel, byte[] bytes) {
        ConcurrentLinkedQueue<WebSocketServiceInterface> services = getServicesForChannel(channel);
        for (WebSocketServiceInterface service : services) {
            log.debug("Sending: {} to channel: {}, service = {}", bytes, channel, service.getClass().getSimpleName());

            service.messageToService(bytes);
        }
    }

    @Override
    public void registerService(WebSocketServiceInterface service) {
        service.onRegister(this);
        addServiceToChannel(service.getChannel(), service);
    }

    /**
     * Register a service that must be re-attached automatically after a restart
     * (e.g. the GUI notification listener). Unlike {@link #registerService}, the
     * service is remembered and re-registered by {@link #start()}.
     */
    public void registerPersistentService(WebSocketServiceInterface service) {
        persistentServices.add(service);
        registerService(service);
    }

    @Override
    public void unregisterService(WebSocketServiceInterface service) {
        service.onUnregister();
        removeServiceFromChannel(service.getChannel(), service);
    }

    /*
     * Socket to Channel operations
     */
    void addSocketToChannel(String channel, WsContext socket) {
        socketChannelSubscriptions.computeIfAbsent(channel, k -> new ConcurrentLinkedQueue<>()).add(socket);
    }

    private void removeSocketFromChannel(String channel, WsContext socket) {
        ConcurrentLinkedQueue<WsContext> connectionList = socketChannelSubscriptions.get(channel);
        if (connectionList != null) {
            connectionList.remove(socket);
        }
    }

    /*
     * Service to Channel operations
     */
    private ConcurrentLinkedQueue<WebSocketServiceInterface> getServicesForChannel(String channel) {
        ConcurrentLinkedQueue<WebSocketServiceInterface> services = new ConcurrentLinkedQueue<>();

        services.addAll(serviceChannelSubscriptions.getOrDefault(channel, new ConcurrentLinkedQueue<>()));
        services.addAll(serviceChannelSubscriptions.getOrDefault("*", new ConcurrentLinkedQueue<>()));

        return services;
    }

    private void addServiceToChannel(String channel, WebSocketServiceInterface service) {
        serviceChannelSubscriptions.computeIfAbsent(channel, k -> new ConcurrentLinkedQueue<>()).add(service);

        if (!services.contains(service)) {
            services.add(service);
        }
    }

    private void removeServiceFromChannel(String channel, WebSocketServiceInterface service) {
        ConcurrentLinkedQueue<WebSocketServiceInterface> serviceList = serviceChannelSubscriptions.get(channel);
        if (serviceList != null) {
            serviceList.remove(service);
        }

        services.remove(service);
    }

    /*
     * HTTP API - Config endpoints
     */
    private void registerConfigEndpoints() {
        javalinServer.get(CONFIG_PATH, ctx -> {
            ctx.contentType(ContentType.APPLICATION_JSON).result(maskToken(configService.getConfig().toJson()));
        });

        javalinServer.put(CONFIG_PATH, ctx -> {
            configService.loadFromJson(ctx.body());
            configService.save();

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Setting", "Setting saved successfully")));

            ctx.contentType(ContentType.APPLICATION_JSON).result(maskToken(configService.getConfig().toJson()));
        });

        // POST /config.json — alias for PUT, so clients that can only send POST
        // (e.g. HTML forms, some JS frameworks) can also update the config.
        javalinServer.post(CONFIG_PATH, ctx -> {
            configService.loadFromJson(ctx.body());
            configService.save();

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Setting", "Setting saved successfully")));

            ctx.contentType(ContentType.APPLICATION_JSON).result(maskToken(configService.getConfig().toJson()));
        });
    }

    /**
     * Converts a {@link MediaTray} to the string value expected by the
     * {@code paper_tray} field in {@link io.github.augustinlr17.localhardwarebridge.responses.PrintDocument}.
     * Returns null for trays that have no standard string mapping.
     */
    private static String mediaTrayToString(MediaTray tray) {
        if (tray == null) return null;
        if (tray == MediaTray.MAIN) return "MAIN";
        if (tray == MediaTray.MANUAL) return "MANUAL";
        if (tray == MediaTray.TOP) return "TOP";
        if (tray == MediaTray.BOTTOM) return "BOTTOM";
        if (tray == MediaTray.SIDE) return "SIDE";
        if (tray == MediaTray.ENVELOPE) return "ENVELOPE";
        if (tray == MediaTray.LARGE_CAPACITY) return "LARGE_CAPACITY";
        // Non-standard tray — use its enum name as fallback
        return tray.toString().toUpperCase().replace(' ', '_');
    }

    /*
     * HTTP API - Printer endpoints
     */
    private void registerPrinterEndpoints() {
        // List OS printers (or virtual printers when mockMode is enabled)
        javalinServer.get("/system/printers.json", ctx -> {
            if (configService.getConfig().getPrinter().isMockMode()) {
                ctx.contentType(ContentType.APPLICATION_JSON)
                        .result(objectMapper.writeValueAsString(PrinterWebSocketService.getMockPrinters()));
                return;
            }
            ArrayList<PrintServiceDTO> dtos = new ArrayList<>();
            for (PrintService service : PrinterJob.lookupPrintServices()) {
                String state = "unknown";
                boolean accepting = false;
                try {
                    javax.print.attribute.standard.PrinterState ps = service.getAttribute(javax.print.attribute.standard.PrinterState.class);
                    if (ps != null) {
                        state = ps.toString().toLowerCase();
                    } else {
                        state = "idle";
                    }
                } catch (Exception e) {
                    state = "unknown";
                }
                try {
                    javax.print.attribute.standard.PrinterIsAcceptingJobs acc =
                        service.getAttribute(javax.print.attribute.standard.PrinterIsAcceptingJobs.class);
                    accepting = acc != null && acc == javax.print.attribute.standard.PrinterIsAcceptingJobs.ACCEPTING_JOBS;
                } catch (Exception e) {
                    accepting = false;
                }
                dtos.add(new PrintServiceDTO(service.getName(), "", accepting, state));
            }
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(dtos));
        });

        // List available paper trays for a specific printer
        javalinServer.get("/system/printers/{name}/trays.json", ctx -> {
            String printerName = ctx.pathParam("name");
            if (configService.getConfig().getPrinter().isMockMode()) {
                if (PrinterWebSocketService.findMockPrinterName(printerName) == null) {
                    ctx.status(404).json(Map.of("error", "Printer not found: " + printerName));
                    return;
                }
                ctx.contentType(ContentType.APPLICATION_JSON)
                        .result(objectMapper.writeValueAsString(PrinterWebSocketService.getMockTrays()));
                return;
            }
            PrintService[] services = PrinterJob.lookupPrintServices();
            PrintService target = null;
            for (PrintService s : services) {
                if (s.getName().equalsIgnoreCase(printerName)) {
                    target = s;
                    break;
                }
            }
            if (target == null) {
                ctx.status(404).json(Map.of("error", "Printer not found: " + printerName));
                return;
            }

            ArrayList<PrinterTrayDTO> trays = new ArrayList<>();
            try {
                Media[] media = (Media[]) target.getSupportedAttributeValues(Media.class, null, null);
                if (media != null) {
                    for (Media m : media) {
                        if (m instanceof MediaTray) {
                            MediaTray tray = (MediaTray) m;
                            String value = mediaTrayToString(tray);
                            if (value != null) {
                                trays.add(new PrinterTrayDTO(value, tray.toString()));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.error("Failed to query trays for printer {}: {}", printerName, e.getMessage());
                ctx.status(500).json(Map.of("error", "Failed to query trays: " + String.valueOf(e.getMessage())));
                return;
            }

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(trays));
        });

        // Submit print job
        javalinServer.post("/printer", ctx -> {
            if (printerWebSocketService == null || !configService.getConfig().getPrinter().isEnabled()) {
                ctx.status(503).json(Map.of("error", "Printer service is disabled"));
                return;
            }

            String body = ctx.body();
            int bodyBytes = ctx.contentLength() >= 0
                    ? ctx.contentLength()
                    : (body != null ? body.getBytes(StandardCharsets.UTF_8).length : 0);

            try {
                PrintDocument printDocument = objectMapper.readValue(body, PrintDocument.class);
                log.info("HTTP print request received: type={}, id={}, bytes={}",
                        printDocument.getType(), printDocument.getId(), bodyBytes);
                PrintResult result = printerWebSocketService.printDocument(printDocument);
                ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(result));
            } catch (Exception e) {
                log.error("HTTP print error ({} bytes): {}", bodyBytes, e.getMessage());
                ctx.status(500).json(Map.of("error", String.valueOf(e.getMessage())));
            }
        });

        // Mock / dry-run job inspection endpoints — ONLY active when global mockMode is enabled
        javalinServer.get("/printer/mock/jobs", ctx -> {
            if (!configService.getConfig().getPrinter().isMockMode()) {
                ctx.status(404).json(Map.of("error", "Mock mode is not enabled"));
                return;
            }
            List<MockPrintJobDTO> jobs = printerWebSocketService != null
                    ? printerWebSocketService.getMockJobs()
                    : Collections.emptyList();
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(jobs));
        });

        javalinServer.delete("/printer/mock/jobs", ctx -> {
            if (!configService.getConfig().getPrinter().isMockMode()) {
                ctx.status(404).json(Map.of("error", "Mock mode is not enabled"));
                return;
            }
            int cleared = printerWebSocketService != null ? printerWebSocketService.clearMockJobs() : 0;
            ctx.json(Map.of("status", "cleared", "cleared", cleared));
        });

        // List printer mappings
        javalinServer.get("/printer/mappings", ctx -> {
            Config config = configService.getConfig();
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(config.getPrinter()));
        });

        // Add printer mapping
        javalinServer.post("/printer/mappings", ctx -> {
            Config.PrinterMapping mapping = objectMapper.readValue(ctx.body(), Config.PrinterMapping.class);
            configService.mutatePrinterMappings(m -> m.add(mapping));

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", PRINTER_SERVICE, "Printer mapping added: " + mapping.getType())));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getPrinter()));
        });

        // Update printer mapping by type
        javalinServer.put("/printer/mappings/{type}", ctx -> {
            String type = ctx.pathParam("type");
            Config.PrinterMapping updated = objectMapper.readValue(ctx.body(), Config.PrinterMapping.class);

            final boolean[] found = {false};
            configService.mutatePrinterMappings(mappings -> {
                for (int i = 0; i < mappings.size(); i++) {
                    if (type.equalsIgnoreCase(mappings.get(i).getType())) {
                        mappings.set(i, updated);
                        found[0] = true;
                        break;
                    }
                }
            });

            if (!found[0]) {
                ctx.status(404).json(Map.of("error", "Printer mapping not found: " + type));
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", PRINTER_SERVICE, "Printer mapping updated: " + type)));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getPrinter()));
        });

        // Delete printer mapping by type
        javalinServer.delete("/printer/mappings/{type}", ctx -> {
            String type = ctx.pathParam("type");
            final boolean[] removed = {false};
            configService.mutatePrinterMappings(mappings -> {
                removed[0] = mappings.removeIf(m -> type.equalsIgnoreCase(m.getType()));
            });

            if (!removed[0]) {
                ctx.status(404).json(Map.of("error", "Printer mapping not found: " + type));
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", PRINTER_SERVICE, "Printer mapping deleted: " + type)));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getPrinter()));
        });

        // Enable/disable printer service
        javalinServer.put("/printer/enabled", ctx -> {
            JsonNode node = objectMapper.readTree(ctx.body());
            boolean enabled = node.get(ENABLED_FIELD).asBoolean();
            configService.setPrinterEnabled(enabled);

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", PRINTER_SERVICE, "Printer service " + (node.get(ENABLED_FIELD).asBoolean() ? ENABLED_FIELD : "disabled"))));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getPrinter()));
        });
    }

    /*
     * HTTP API - Serial endpoints
     */
    private void registerSerialEndpoints() {
        // List OS serial ports
        javalinServer.get("/system/serials.json", ctx -> {
            ArrayList<SerialPortDTO> dtos = new ArrayList<>();
            for (SerialPort port : SerialPort.getCommPorts()) {
                dtos.add(new SerialPortDTO(port.getSystemPortName(), port.getPortDescription(), port.getManufacturer()));
            }
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(dtos));
        });

        // List serial mappings (registered BEFORE wildcard /serial/{type})
        javalinServer.get("/serial/mappings", ctx -> {
            Config config = configService.getConfig();
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(config.getSerial()));
        });

        // Add serial mapping
        javalinServer.post("/serial/mappings", ctx -> {
            Config.SerialMapping mapping = objectMapper.readValue(ctx.body(), Config.SerialMapping.class);
            configService.mutateSerialMappings(m -> m.add(mapping));

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", SERIAL_SERVICE, "Serial mapping added: " + mapping.getType())));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getSerial()));
        });

        // Update serial mapping by type
        javalinServer.put("/serial/mappings/{type}", ctx -> {
            String type = ctx.pathParam("type");
            Config.SerialMapping updated = objectMapper.readValue(ctx.body(), Config.SerialMapping.class);

            final boolean[] found = {false};
            configService.mutateSerialMappings(mappings -> {
                for (int i = 0; i < mappings.size(); i++) {
                    if (type.equalsIgnoreCase(mappings.get(i).getType())) {
                        mappings.set(i, updated);
                        found[0] = true;
                        break;
                    }
                }
            });

            if (!found[0]) {
                ctx.status(404).json(Map.of("error", "Serial mapping not found: " + type));
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", SERIAL_SERVICE, "Serial mapping updated: " + type)));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getSerial()));
        });

        // Delete serial mapping by type
        javalinServer.delete("/serial/mappings/{type}", ctx -> {
            String type = ctx.pathParam("type");
            final boolean[] removed = {false};
            configService.mutateSerialMappings(mappings -> {
                removed[0] = mappings.removeIf(m -> type.equalsIgnoreCase(m.getType()));
            });

            if (!removed[0]) {
                ctx.status(404).json(Map.of("error", "Serial mapping not found: " + type));
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", SERIAL_SERVICE, "Serial mapping deleted: " + type)));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getSerial()));
        });

        // Enable/disable serial service
        javalinServer.put("/serial/enabled", ctx -> {
            JsonNode node = objectMapper.readTree(ctx.body());
            boolean enabled = node.get(ENABLED_FIELD).asBoolean();
            configService.setSerialEnabled(enabled);

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", SERIAL_SERVICE, "Serial service " + (node.get(ENABLED_FIELD).asBoolean() ? ENABLED_FIELD : "disabled"))));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getSerial()));
        });

        // Get serial port status (registered BEFORE wildcard /serial/{type})
        javalinServer.get("/serial/status", ctx -> {
            ArrayList<SerialPortDTO> dtos = new ArrayList<>();
            for (SerialPort port : SerialPort.getCommPorts()) {
                SerialPortDTO dto = new SerialPortDTO(port.getSystemPortName(), port.getPortDescription(), port.getManufacturer());
                dtos.add(dto);
            }

            ArrayList<JsonNode> statuses = new ArrayList<>();
            for (SerialPortDTO dto : dtos) {
                ObjectNode statusNode = objectMapper.createObjectNode();
                statusNode.put("port", dto.getName());
                statusNode.put("description", dto.getDescription());
                statusNode.put("manufacturer", dto.getManufacturer());

                SerialPort port = SerialPort.getCommPort(dto.getName());
                statusNode.put("open", port.isOpen());

                Config.SerialMapping mapping = configService.getConfig().getSerial().getMappings().stream()
                    .filter(m -> dto.getName().equals(m.getName()))
                    .findFirst().orElse(null);
                statusNode.put("mapped", mapping != null);
                if (mapping != null) {
                    statusNode.put("type", mapping.getType());
                }

                statuses.add(statusNode);
            }

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(statuses));
        });

        // Get connected WebSocket clients per channel (registered BEFORE wildcard)
        javalinServer.get("/serial/connections", ctx -> {
            ObjectNode connections = objectMapper.createObjectNode();
            for (Map.Entry<String, ConcurrentLinkedQueue<WsContext>> entry : socketChannelSubscriptions.entrySet()) {
                if (entry.getKey().startsWith(SERIAL_PREFIX)) {
                    connections.put(entry.getKey(), entry.getValue().size());
                }
            }
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(connections));
        });

        // Write to serial port by type (wildcard - registered AFTER static routes)
        javalinServer.post("/serial/{type}", ctx -> {
            String type = ctx.pathParam("type");
            String body = ctx.body();
            int bodyBytes = ctx.contentLength() >= 0
                    ? ctx.contentLength()
                    : (body != null ? body.getBytes(StandardCharsets.UTF_8).length : 0);
            log.info("HTTP serial write request received: type={}, bytes={}", type, bodyBytes);

            messageToService(SERIAL_PREFIX + type, body);

            ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"submitted\"}");
        });
    }

    private void handleHealth(io.javalin.http.Context ctx) throws JsonProcessingException {
        ObjectNode health = objectMapper.createObjectNode();
        health.put("status", "UP");
        health.put("appName", Constants.APP_NAME);
        health.put("version", Constants.VERSION);
        health.put("protocolVersion", "2.0");

        Config currentConfig = configService.getConfig();
        health.put("mockMode", currentConfig.getPrinter().isMockMode());
        health.put("printerEnabled", currentConfig.getPrinter().isEnabled());
        health.put("serialEnabled", currentConfig.getSerial().isEnabled());
        health.put("uptimeMillis", System.currentTimeMillis() - START_TIME);

        ObjectNode servicesNode = objectMapper.createObjectNode();
        for (WebSocketServiceInterface svc : services) {
            servicesNode.put(svc.getClass().getSimpleName(), true);
        }
        health.set("services", servicesNode);

        int activeConnections = 0;
        ObjectNode connectionsNode = objectMapper.createObjectNode();
        for (Map.Entry<String, ConcurrentLinkedQueue<WsContext>> entry : socketChannelSubscriptions.entrySet()) {
            connectionsNode.put(entry.getKey(), entry.getValue().size());
            activeConnections += entry.getValue().size();
        }
        health.put("activeConnections", activeConnections);
        health.set("connections", connectionsNode);

        ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(health));
    }

    /*
     * HTTP API - System endpoints
     */
    private void registerSystemEndpoints() {
        // Serve app icon
        javalinServer.get("/icon.png", ctx -> {
            try (var stream = getClass().getClassLoader().getResourceAsStream("icon.png")) {
                if (stream != null) {
                    ctx.contentType("image/png").result(stream.readAllBytes());
                } else {
                    ctx.status(404);
                }
            }
        });

        // Version (includes legacy identifiers for backward compatibility)
        javalinServer.get("/system/version.json", ctx -> {
            VersionDTO dto = new VersionDTO(Constants.APP_NAME, Constants.APP_ID, Constants.VERSION);
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(dto));
        });

        // Restart — requires ?confirm=true or X-Confirm: true header
        javalinServer.post("/system/restart.json", ctx -> {
            if (!isConfirmed(ctx)) {
                ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                        .result("{\"error\": \"Confirmation required. Add ?confirm=true or X-Confirm: true header.\"}");
                return;
            }

            // No-op if a restart is already in progress.
            if (!restarting.compareAndSet(false, true)) {
                ctx.status(409).contentType(ContentType.APPLICATION_JSON).result(ALREADY_RESTARTING);
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(WARNING_LEVEL, "Restart", "Server is restarting...")));

            // Respond before restarting: stop()/start() must NOT run on this Jetty
            // worker thread, otherwise javalinServer.stop() deadlocks shutting down the
            // very thread pool that is serving this request.
            ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"restarting\"}");

            Thread restartThread = new Thread(() -> {
                try {
                    // Allow Jetty worker thread to finish flushing HTTP 200 response before stopping connectors.
                    ThreadUtil.silentSleep(150);
                    stop();
                    ThreadUtil.silentSleep(500);
                    start();
                    messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Restart", "Server restarted successfully")));
                } catch (Exception e) {
                    log.error("Failed to restart server", e);
                } finally {
                    restarting.set(false);
                }
            }, "server-restart");
            restartThread.setDaemon(false);
            restartThread.start();
        });

        // Shutdown endpoint — stops the server permanently (System.exit(0)).
        // Used by SingleInstanceGuard to free the port so a new instance can take over.
        // Unlike /system/restart.json, this does NOT restart — the process exits cleanly.
        // systemd's Restart=on-failure does NOT trigger on exit code 0, so the service
        // stays stopped until manually started or the new instance binds the port.
        javalinServer.post("/system/shutdown", ctx -> {
            if (!isConfirmed(ctx)) {
                ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                        .result("{\"error\": \"Confirmation required. Add ?confirm=true or X-Confirm: true header.\"}");
                return;
            }

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(WARNING_LEVEL, "Shutdown", "Server is shutting down...")));

            ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"shutting down\"}");

            Thread shutdownThread = new Thread(() -> {
                try {
                    ThreadUtil.silentSleep(500);
                    stop();
                    System.exit(0);
                } catch (Exception e) {
                    log.error("Failed to shut down server", e);
                    System.exit(1);
                }
            }, "server-shutdown");
            shutdownThread.setDaemon(false);
            shutdownThread.start();
        });

        // Health check (both /health and /system/health return identical JSON without auth)
        javalinServer.get("/health", this::handleHealth);
        javalinServer.get("/system/health", this::handleHealth);

        // Send notification
        javalinServer.post("/system/notification", ctx -> {
            try {
                String body = ctx.body();
                if (body == null || body.isBlank()) {
                    ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                            .result("{\"error\": \"Request body is empty\"}");
                    return;
                }
                NotificationDTO notification = objectMapper.readValue(body, NotificationDTO.class);
                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(notification));

                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"sent\"}");
            } catch (Exception e) {
                log.error("Failed to send notification: {}", e.getMessage());
                ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                        .result(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // List all WebSocket connections
        javalinServer.get("/system/connections", ctx -> {
            ObjectNode connections = objectMapper.createObjectNode();
            for (Map.Entry<String, ConcurrentLinkedQueue<WsContext>> entry : socketChannelSubscriptions.entrySet()) {
                connections.put(entry.getKey(), entry.getValue().size());
            }
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(connections));
        });

        // Server config (bind, port, auth, tls) — token masked in response
        javalinServer.get("/system/server.json", ctx -> {
            ctx.contentType(ContentType.APPLICATION_JSON)
                    .result(maskToken(objectMapper.writeValueAsString(configService.getConfig().getServer())));
        });

        // Update server config — token masked in response
        javalinServer.put("/system/server.json", ctx -> {
            Config.Server updated = objectMapper.readValue(ctx.body(), Config.Server.class);
            configService.setServerConfig(updated);

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Server", "Server configuration updated. Restart required.")));

            ctx.contentType(ContentType.APPLICATION_JSON)
                    .result(maskToken(objectMapper.writeValueAsString(configService.getConfig().getServer())));
        });

        // Downloader config
        javalinServer.get("/system/downloader.json", ctx -> {
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getDownloader()));
        });

        // Update downloader config
        javalinServer.put("/system/downloader.json", ctx -> {
            Config.Downloader updated = objectMapper.readValue(ctx.body(), Config.Downloader.class);
            configService.setDownloaderConfig(updated);

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getDownloader()));
        });

        // GUI config
        javalinServer.get("/system/gui.json", ctx -> {
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getGui()));
        });

        // Update GUI config
        javalinServer.put("/system/gui.json", ctx -> {
            Config.GUI updated = objectMapper.readValue(ctx.body(), Config.GUI.class);
            configService.setGuiConfig(updated);

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getGui()));
        });

        // Install systemd service (Linux only) — also migrates from legacy service name
        javalinServer.post("/system/install-service", ctx -> {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("linux")) {
                ctx.status(400).result("{\"error\": \"Service installation is only available on Linux\"}");
                return;
            }

            String jarPath = Paths.get(Server.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().toString();
            String javaHome = System.getProperty("java.home");
            String javaExec = javaHome + "/bin/java";

            // Copy the JAR to a stable location so the service doesn't break if
            // the user moves/deletes the download.
            String installDir = SystemdServiceGenerator.getInstallDir();
            String installedJarPath = SystemdServiceGenerator.getInstalledJarPath();

            String serviceContent = SystemdServiceGenerator.generateServiceUnit(
                javaExec, jarPath, installDir, Constants.VERSION);

            String serviceName = "local-hardware-bridge.service";
            String legacyServiceName = Constants.LEGACY_SERVICE_NAME + ".service";
            Path serviceFile = Path.of(SYSTEMD_PATH + serviceName);

            try {
                // Copy the JAR to /opt/local-hardware-bridge/ (stable location)
                Path installDirPath = Path.of(installDir);
                Files.createDirectories(installDirPath);
                Files.copy(Path.of(jarPath), Path.of(installedJarPath),
                    StandardCopyOption.REPLACE_EXISTING);

                // Migrate from legacy service name if it exists
                Path legacyServiceFile = Path.of(SYSTEMD_PATH + legacyServiceName);
                if (Files.exists(legacyServiceFile)) {
                    log.info("Migrating legacy service {} to {}", legacyServiceName, serviceName);
                    ProcessBuilder disableLegacy = new ProcessBuilder(SYSTEMCTL, "disable", NOW_FLAG, legacyServiceName);
                    disableLegacy.redirectErrorStream(true).start().waitFor();
                    Files.deleteIfExists(legacyServiceFile);
                }

                Files.writeString(serviceFile, serviceContent, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

                ProcessBuilder daemonReload = new ProcessBuilder(SYSTEMCTL, "daemon-reload");
                daemonReload.redirectErrorStream(true).start().waitFor();

                ProcessBuilder enable = new ProcessBuilder(SYSTEMCTL, "enable", NOW_FLAG, serviceName);
                enable.redirectErrorStream(true).start().waitFor();

                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Service", "Systemd service installed and started")));

                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"installed\", \"service\": \"" + serviceName + "\"}");
            } catch (Exception e) {
                log.error("Failed to install systemd service", e);
                ctx.status(500).result(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Uninstall systemd service (Linux only) — also cleans up legacy service
        javalinServer.post("/system/uninstall-service", ctx -> {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("linux")) {
                ctx.status(400).result("{\"error\": \"Service uninstallation is only available on Linux\"}");
                return;
            }

            String serviceName = "local-hardware-bridge.service";
            String legacyServiceName = Constants.LEGACY_SERVICE_NAME + ".service";

            try {
                // Uninstall current service
                ProcessBuilder disable = new ProcessBuilder(SYSTEMCTL, "disable", NOW_FLAG, serviceName);
                disable.redirectErrorStream(true).start().waitFor();
                Files.deleteIfExists(Path.of(SYSTEMD_PATH + serviceName));

                // Also clean up legacy service if it exists
                ProcessBuilder disableLegacy = new ProcessBuilder(SYSTEMCTL, "disable", NOW_FLAG, legacyServiceName);
                disableLegacy.redirectErrorStream(true).start().waitFor();
                Files.deleteIfExists(Path.of(SYSTEMD_PATH + legacyServiceName));

                ProcessBuilder daemonReload = new ProcessBuilder(SYSTEMCTL, "daemon-reload");
                daemonReload.redirectErrorStream(true).start().waitFor();

                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", "Service", "Systemd service uninstalled")));

                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"uninstalled\"}");
            } catch (Exception e) {
                log.error("Failed to uninstall systemd service", e);
                ctx.status(500).result(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });
    }

    /*
     * HTTP API - Update endpoints
     */
    private void registerUpdateEndpoints() {
        UpdateService updateService = UpdateService.getInstance();

        // Get update status
        javalinServer.get("/system/update/status", ctx -> {
            UpdateStatusDTO status = updateService.getStatus();
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(status));
        });

        // Trigger an update check (synchronous)
        javalinServer.get("/system/update/check", ctx -> {
            try {
                UpdateStatusDTO status = updateService.checkNow();
                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                        "INFO",
                        UPDATE_SERVICE,
                        status.isUpdateAvailable()
                                ? "Update " + status.getLatestVersion() + " is available"
                                : "Already up to date (" + Constants.VERSION + ")")));
                ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(status));
            } catch (Exception e) {
                log.error("Update check failed", e);
                ctx.status(500).json(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Download the update JAR (if available)
        javalinServer.post("/system/update/download", ctx -> {
            try {
                if (!updateService.getStatus().isUpdateAvailable()) {
                    ctx.status(409).json("{\"error\": \"No update available. Call /system/update/check first.\"}");
                    return;
                }
                java.nio.file.Path downloaded = updateService.downloadUpdate();
                if (downloaded == null) {
                    ctx.status(500).json("{\"error\": \"Download did not produce a file\"}");
                    return;
                }
                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                        "INFO", UPDATE_SERVICE, "Update downloaded: " + downloaded.getFileName() + ". Restart to apply.")));
                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"downloaded\", \"path\": \"" + downloaded + "\"}");
            } catch (Exception e) {
                log.error("Update download failed", e);
                ctx.status(500).json(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Apply the update: replaces the JAR and triggers a restart — requires ?confirm=true
        javalinServer.post("/system/update/apply", ctx -> {
            try {
                // Check for pending update BEFORE requiring confirmation — no point
                // asking for confirm if there's nothing to apply.
                java.nio.file.Path pending = updateService.consumePendingUpdate();
                if (pending == null) {
                    ctx.status(409).json("{\"error\": \"No pending update to apply. Download first.\"}");
                    return;
                }

                if (!isConfirmed(ctx)) {
                    ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                            .result("{\"error\": \"Confirmation required. Add ?confirm=true or X-Confirm: true header.\"}");
                    return;
                }

                // Guard against overlapping restarts
                if (!restarting.compareAndSet(false, true)) {
                    ctx.status(409).contentType(ContentType.APPLICATION_JSON).result(ALREADY_RESTARTING);
                    return;
                }

                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                        WARNING_LEVEL, UPDATE_SERVICE, "Applying update and restarting...")));

                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"applying\", \"pending\": \"" + pending + "\"}");

                Thread updateThread = new Thread(() -> {
                    try {
                        stop();
                        updateService.applyUpdate(pending);
                        updateService.cleanupOldUpdates();
                        ThreadUtil.silentSleep(500);
                        start();
                        messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                                "INFO", UPDATE_SERVICE, "Update applied and server restarted successfully")));
                    } catch (Exception e) {
                        log.error("Failed to apply update", e);
                        // Windows: the running JAR is locked by this JVM and cannot be
                        // replaced in-place. Complete the update by relaunching FROM the
                        // downloaded JAR (promote mode) — this exits the JVM.
                        try {
                            java.nio.file.Path cur = updateService.currentJarPath();
                            if (cur != null && java.nio.file.Files.isRegularFile(pending)) {
                                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                                        WARNING_LEVEL, UPDATE_SERVICE, "Restarting to complete the update...")));
                                updateService.relaunchFromJar(pending, cur); // exits the JVM
                            }
                        } catch (Exception relaunchEx) {
                            log.error("Relaunch-based update also failed", relaunchEx);
                        }
                        try {
                            updateService.rollback();
                        } catch (Exception rollbackEx) {
                            log.error("Rollback also failed", rollbackEx);
                        }
                        try {
                            start();
                        } catch (Exception startEx) {
                            log.error("Restart after failed update also failed", startEx);
                        }
                    } finally {
                        restarting.set(false);
                    }
                }, "update-apply");
                updateThread.setDaemon(false);
                updateThread.start();
            } catch (Exception e) {
                log.error("Failed to apply update", e);
                ctx.status(500).json(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Rollback to the previous version (if a .bak exists) — requires ?confirm=true
        javalinServer.post("/system/update/rollback", ctx -> {
            try {
                if (!isConfirmed(ctx)) {
                    ctx.status(400).contentType(ContentType.APPLICATION_JSON)
                            .result("{\"error\": \"Confirmation required. Add ?confirm=true or X-Confirm: true header.\"}");
                    return;
                }

                if (!restarting.compareAndSet(false, true)) {
                    ctx.status(409).contentType(ContentType.APPLICATION_JSON).result(ALREADY_RESTARTING);
                    return;
                }

                messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                        WARNING_LEVEL, UPDATE_SERVICE, "Rolling back to previous version...")));

                ctx.contentType(ContentType.APPLICATION_JSON).result("{\"status\": \"rolling-back\"}");

                Thread rollbackThread = new Thread(() -> {
                    try {
                        stop();
                        updateService.rollback();
                        ThreadUtil.silentSleep(500);
                        start();
                        messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO(
                                "INFO", UPDATE_SERVICE, "Rollback complete and server restarted")));
                    } catch (Exception e) {
                        log.error("Rollback failed", e);
                        try {
                            start();
                        } catch (Exception startEx) {
                            log.error("Restart after failed rollback also failed", startEx);
                        }
                    } finally {
                        restarting.set(false);
                    }
                }, "update-rollback");
                rollbackThread.setDaemon(false);
                rollbackThread.start();
            } catch (Exception e) {
                log.error("Rollback failed", e);
                ctx.status(500).json(ERROR_JSON_PREFIX + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Get/update update config section
        javalinServer.get("/system/update.json", ctx -> {
            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getUpdate()));
        });

        javalinServer.put("/system/update.json", ctx -> {
            Config.Update updated = objectMapper.readValue(ctx.body(), Config.Update.class);
            configService.setUpdateConfig(updated);

            // Restart the scheduler if settings changed
            updateService.stopScheduledChecks();
            updateService.startScheduledChecks();

            messageToService(NOTIFICATION_CHANNEL, objectMapper.writeValueAsString(new NotificationDTO("INFO", UPDATE_SERVICE, "Update settings saved")));

            ctx.contentType(ContentType.APPLICATION_JSON).result(objectMapper.writeValueAsString(configService.getConfig().getUpdate()));
        });
    }
}
