package com.debugbridge.core.remote;

import com.debugbridge.core.ErrorFormatter;
import com.debugbridge.core.block.ClientBlockGlowManager;
import com.debugbridge.core.entity.ClientEntityGlowManager;
import com.debugbridge.core.protocol.BridgeRequest;
import com.debugbridge.core.protocol.BridgeResponse;
import com.debugbridge.core.server.BridgeServer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

/**
 * Outbound encrypted WebSocket bridge client for NAT-traversed remote debugging
 * against any compatible external DebugBridge hub (e.g. {@code imf.chenweikeng.com}).
 *
 * <p><b>Ephemeral session security invariant:</b> Pairing codes are exchanged
 * once for an ephemeral session token bound to {@link #JVM_BOOT_ID}. Neither
 * the pairing code nor the session token is EVER written to disk. Restarting
 * Minecraft generates a new {@code JVM_BOOT_ID} and starts completely unbound,
 * while {@link #shutdown()} sends close code {@code 1000 ("client_shutdown")}
 * so the remote hub invalidates the session immediately.
 */
public final class RemoteBridgeClient {
    private static final Logger LOG = Logger.getLogger("DebugBridge");
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    private static final int PING_INTERVAL_SECONDS = 25;
    private static final long INITIAL_BACKOFF_MS = 1_000L;
    private static final long MAX_BACKOFF_MS = 30_000L;

    /** Permanent close codes from server indicating token revocation / invalid auth. */
    private static final int CLOSE_UNAUTHORIZED = 4001;

    private static final int CLOSE_FORBIDDEN = 4003;
    private static final int CLOSE_USER_DISCONNECT = 4008;

    /** Unique per-JVM launch identifier — changes every time Minecraft restarts. */
    private static final String JVM_BOOT_ID = UUID.randomUUID().toString();

    public enum State {
        DISCONNECTED,
        PAIRING,
        CONNECTING,
        CONNECTED,
        RECONNECTING
    }

    public record StatusSnapshot(
            State state,
            String baseUrl,
            String endpointHost,
            String wsUrl,
            String accountLabel,
            long connectedSinceMs,
            long lastActivityAtMs,
            String lastError) {
        public boolean isActiveOrConnecting() {
            return state == State.PAIRING
                    || state == State.CONNECTING
                    || state == State.CONNECTED
                    || state == State.RECONNECTING;
        }
    }

    public record PairResult(boolean ok, String baseUrl, String accountLabel, String wsUrl, String error) {}

    private final Supplier<BridgeServer> serverSupplier;
    private final String mcVersion;
    private final BiConsumer<Boolean, String> playerNotifier;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService requestWorkers;
    private final Object stateLock = new Object();
    private final AtomicInteger connectionGeneration = new AtomicInteger(0);

    // Purely in-memory ephemeral credentials — NEVER persisted to disk.
    private volatile State state = State.DISCONNECTED;
    private volatile boolean desiredConnected = false;
    private volatile String baseUrl = "";
    private volatile String wsUrl = null;
    private volatile String sessionToken = null;
    private volatile String accountLabel = null;
    private volatile long connectedSinceMs = 0L;
    private volatile long lastActivityAtMs = 0L;
    private volatile String lastError = null;
    private volatile int reconnectAttempt = 0;

    private WebSocketClient activeSocket = null;
    private ScheduledFuture<?> reconnectFuture = null;

    public RemoteBridgeClient(
            Supplier<BridgeServer> serverSupplier, String mcVersion, BiConsumer<Boolean, String> playerNotifier) {
        this.serverSupplier = serverSupplier;
        this.mcVersion = mcVersion != null ? mcVersion : "unknown";
        this.playerNotifier = playerNotifier != null ? playerNotifier : (err, msg) -> {};
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "debugbridge-remote-sched");
            t.setDaemon(true);
            return t;
        });
        this.requestWorkers = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "debugbridge-remote-worker");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public static String getJvmBootId() {
        return JVM_BOOT_ID;
    }

    public StatusSnapshot getStatus() {
        String url = this.baseUrl;
        return new StatusSnapshot(
                state,
                url,
                RemoteBridgeRegistry.endpointDisplayHost(url),
                wsUrl,
                accountLabel,
                connectedSinceMs,
                lastActivityAtMs,
                lastError);
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "[::1]".equals(h);
    }

    /**
     * Normalizes an explicit debugger endpoint (e.g. {@code imf.chenweikeng.com},
     * {@code https://dbg.example.com}, or {@code localhost:12022}). Loopback hosts
     * without a scheme default to {@code http://}; all remote hosts require {@code https://}.
     */
    public static String normalizeBaseUrl(String rawEndpoint) {
        if (rawEndpoint == null || rawEndpoint.isBlank()) {
            throw new IllegalArgumentException("Debugger endpoint is required (e.g. /debugbridge pair <host> <code>).");
        }
        String url = rawEndpoint.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            String lower = url.toLowerCase(Locale.ROOT);
            boolean loopback = lower.equals("localhost")
                    || lower.startsWith("localhost:")
                    || lower.equals("127.0.0.1")
                    || lower.startsWith("127.0.0.1:")
                    || lower.startsWith("[::1]");
            url = (loopback ? "http://" : "https://") + url;
        }
        URI parsed = URI.create(url);
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        String host = parsed.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Invalid endpoint host: " + rawEndpoint);
        }
        if ("http".equals(scheme) && !isLoopbackHost(host)) {
            throw new IllegalArgumentException(
                    "Plain http:// is only allowed for localhost; use https:// for remote debuggers.");
        }
        return url;
    }

    /**
     * Exchange a short-lived single-use pairing code at {@code rawEndpoint} for an
     * in-memory ephemeral session token and open the outbound WebSocket connection.
     */
    public CompletableFuture<PairResult> pairAndConnect(String rawEndpoint, String rawCode) {
        String code = rawCode == null ? "" : rawCode.trim();
        if (code.isEmpty()) {
            return CompletableFuture.completedFuture(
                    new PairResult(false, null, null, null, "Pairing code must not be empty."));
        }
        final String targetBase;
        try {
            targetBase = normalizeBaseUrl(rawEndpoint);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(
                    new PairResult(false, null, null, null, "Invalid endpoint: " + e.getMessage()));
        }

        disconnectInternal("re_pair", false, false);

        synchronized (stateLock) {
            this.state = State.PAIRING;
            this.baseUrl = targetBase;
            this.lastError = null;
        }

        JsonObject reqBody = new JsonObject();
        reqBody.addProperty("code", code);
        reqBody.addProperty("boot_id", JVM_BOOT_ID);
        reqBody.addProperty("mc_version", mcVersion);

        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(targetBase + "/api/debugbridge/pair"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(reqBody), StandardCharsets.UTF_8))
                .build();

        String hostDisplay = RemoteBridgeRegistry.endpointDisplayHost(targetBase);
        return httpClient
                .sendAsync(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .handle((resp, err) -> {
                    if (err != null) {
                        String msg = "Pairing with " + hostDisplay + " failed: " + ErrorFormatter.format(err);
                        failPairing(msg);
                        return new PairResult(false, targetBase, null, null, msg);
                    }
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        String detail = extractErrorDetail(resp.body(), "HTTP " + resp.statusCode());
                        String msg = "Pairing rejected by " + hostDisplay + ": " + detail;
                        failPairing(msg);
                        return new PairResult(false, targetBase, null, null, msg);
                    }
                    try {
                        JsonObject body = JsonParser.parseString(resp.body()).getAsJsonObject();
                        String resolvedWsUrl = body.get("ws_url").getAsString();
                        String token = body.get("session_token").getAsString();
                        String label = body.has("account_label")
                                        && !body.get("account_label").isJsonNull()
                                ? body.get("account_label").getAsString()
                                : null;
                        connectWithEphemeralToken(targetBase, resolvedWsUrl, token, label);
                        return new PairResult(true, targetBase, label, resolvedWsUrl, null);
                    } catch (Exception parseErr) {
                        String msg = "Invalid pairing response from " + hostDisplay + ": " + parseErr.getMessage();
                        failPairing(msg);
                        return new PairResult(false, targetBase, null, null, msg);
                    }
                });
    }

    public void connectWithEphemeralToken(String resolvedBaseUrl, String resolvedWsUrl, String token, String label) {
        URI uri = URI.create(resolvedWsUrl);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if ("ws".equals(scheme) && !isLoopbackHost(host)) {
            throw new IllegalArgumentException("Unencrypted ws:// is only permitted on loopback.");
        }

        synchronized (stateLock) {
            cancelReconnectLocked();
            closeActiveSocketLocked(1000, "superseded");
            this.baseUrl = resolvedBaseUrl != null ? resolvedBaseUrl : "";
            this.wsUrl = resolvedWsUrl;
            this.sessionToken = token;
            this.accountLabel = label;
            this.desiredConnected = true;
            this.reconnectAttempt = 0;
            this.lastError = null;
            this.state = State.CONNECTING;
            openSocketLocked();
        }
    }

    public void disconnectByUser() {
        String hostDisplay = RemoteBridgeRegistry.endpointDisplayHost(this.baseUrl);
        boolean wasActive = disconnectInternal("user_disconnect", true, false);
        if (wasActive) {
            playerNotifier.accept(false, "Disconnected remote debugger (" + hostDisplay + ").");
        }
    }

    /**
     * Called on {@code Minecraft.close()} or registry removal to immediately notify
     * the remote hub and wipe all in-memory session material.
     */
    public void shutdown() {
        disconnectInternal("client_shutdown", true, true);
        scheduler.shutdownNow();
        requestWorkers.shutdownNow();
    }

    private boolean disconnectInternal(String reason, boolean wipeGlow, boolean waitFlush) {
        WebSocketClient sockToClose;
        boolean hadSession;
        synchronized (stateLock) {
            hadSession = desiredConnected || sessionToken != null || activeSocket != null;
            desiredConnected = false;
            sessionToken = null;
            connectedSinceMs = 0L;
            reconnectAttempt = 0;
            state = State.DISCONNECTED;
            connectionGeneration.incrementAndGet();
            cancelReconnectLocked();
            sockToClose = activeSocket;
            activeSocket = null;
        }
        if (sockToClose != null) {
            try {
                sockToClose.close(1000, reason);
                if (waitFlush) {
                    long deadline = System.currentTimeMillis() + 500L;
                    while (!sockToClose.isClosed() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(15L);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignore) {
            }
        }
        if (wipeGlow) {
            ClientEntityGlowManager.clear();
            ClientBlockGlowManager.clear();
        }
        return hadSession;
    }

    private void failPairing(String msg) {
        synchronized (stateLock) {
            this.state = State.DISCONNECTED;
            this.desiredConnected = false;
            this.sessionToken = null;
            this.lastError = msg;
        }
        playerNotifier.accept(true, msg);
    }

    private void openSocketLocked() {
        final String token = this.sessionToken;
        final String targetWs = this.wsUrl;
        if (!desiredConnected || token == null || targetWs == null) {
            state = State.DISCONNECTED;
            return;
        }

        final int gen = connectionGeneration.incrementAndGet();
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer " + token,
                "X-DebugBridge-Boot-Id", JVM_BOOT_ID,
                "X-DebugBridge-MC-Version", mcVersion);

        WebSocketClient sock = new WebSocketClient(URI.create(targetWs), headers) {
            @Override
            public void onOpen(ServerHandshake handshake) {
                boolean firstConnect;
                String summary;
                synchronized (stateLock) {
                    if (gen != connectionGeneration.get() || !desiredConnected) {
                        close(1000, "stale");
                        return;
                    }
                    firstConnect = reconnectAttempt == 0 && connectedSinceMs == 0L;
                    reconnectAttempt = 0;
                    state = State.CONNECTED;
                    if (connectedSinceMs == 0L) {
                        connectedSinceMs = System.currentTimeMillis();
                    }
                    lastActivityAtMs = System.currentTimeMillis();
                    lastError = null;
                    String host = RemoteBridgeRegistry.endpointDisplayHost(baseUrl);
                    summary = (accountLabel != null && !accountLabel.isBlank()) ? (host + " as " + accountLabel) : host;
                }
                LOG.info("[DebugBridge] Connected to remote debugger (" + summary + ")");
                if (firstConnect) {
                    playerNotifier.accept(
                            false,
                            "Connected to "
                                    + summary
                                    + ". Ephemeral session expires when Minecraft closes or /debugbridge disconnect.");
                } else {
                    playerNotifier.accept(false, "Reconnected to " + summary + ".");
                }
            }

            @Override
            public void onMessage(String message) {
                if (gen != connectionGeneration.get()) return;
                requestWorkers.submit(() -> handleInboundFrame(this, gen, message));
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                handleSocketClosed(gen, code, reason, remote);
            }

            @Override
            public void onError(Exception ex) {
                if (gen != connectionGeneration.get()) return;
                String errText = ex != null && ex.getMessage() != null ? ex.getMessage() : "socket error";
                LOG.log(Level.FINE, "[DebugBridge] Remote WebSocket error: " + errText);
                synchronized (stateLock) {
                    lastError = errText;
                }
            }
        };

        sock.setConnectionLostTimeout(PING_INTERVAL_SECONDS);
        sock.setTcpNoDelay(true);
        this.activeSocket = sock;
        sock.connect();
    }

    private void handleInboundFrame(WebSocketClient sock, int gen, String rawMessage) {
        if (gen != connectionGeneration.get() || !sock.isOpen()) {
            return;
        }
        String reqId = "unknown";
        try {
            BridgeRequest req = GSON.fromJson(rawMessage, BridgeRequest.class);
            if (req == null || req.type == null) {
                sendSafe(sock, BridgeResponse.error("unknown", "INVALID_MESSAGE: missing request type"));
                return;
            }
            if (req.id != null) {
                reqId = req.id;
            }
            if ("ping".equals(req.type)) {
                JsonObject pong = new JsonObject();
                pong.addProperty("pong", true);
                pong.addProperty("ts", System.currentTimeMillis());
                sendSafe(sock, BridgeResponse.success(reqId, pong, null));
                return;
            }
            lastActivityAtMs = System.currentTimeMillis();
            BridgeServer srv = serverSupplier.get();
            if (srv == null) {
                sendSafe(sock, BridgeResponse.error(reqId, "BRIDGE_NOT_READY: local BridgeServer not started"));
                return;
            }
            BridgeResponse resp = srv.dispatchRequest(req);
            sendSafe(sock, resp);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "[DebugBridge] Remote request handling error (id=" + reqId + ")", e);
            sendSafe(sock, BridgeResponse.error(reqId, "INTERNAL_ERROR: " + ErrorFormatter.format(e)));
        }
    }

    private static void sendSafe(WebSocketClient sock, BridgeResponse resp) {
        try {
            if (sock != null && sock.isOpen()) {
                sock.send(GSON.toJson(resp.toJson()));
            }
        } catch (Exception e) {
            LOG.log(Level.FINE, "[DebugBridge] Failed sending remote response", e);
        }
    }

    private void handleSocketClosed(int gen, int code, String reason, boolean remote) {
        ClientEntityGlowManager.clear();
        ClientBlockGlowManager.clear();

        String hostDisplay = RemoteBridgeRegistry.endpointDisplayHost(this.baseUrl);
        String cleanReason = (reason == null || reason.isBlank()) ? ("code " + code) : reason;
        boolean permanentStop =
                code == CLOSE_UNAUTHORIZED || code == CLOSE_FORBIDDEN || code == CLOSE_USER_DISCONNECT || code == 1008;

        synchronized (stateLock) {
            if (gen != connectionGeneration.get()) {
                return;
            }
            activeSocket = null;
            if (!desiredConnected || sessionToken == null) {
                state = State.DISCONNECTED;
                return;
            }
            if (permanentStop) {
                desiredConnected = false;
                sessionToken = null;
                connectedSinceMs = 0L;
                state = State.DISCONNECTED;
                lastError = cleanReason;
                cancelReconnectLocked();
            } else {
                state = State.RECONNECTING;
                lastError = cleanReason;
                int attempt = reconnectAttempt++;
                long exp = INITIAL_BACKOFF_MS << Math.min(attempt, 5);
                long capped = Math.min(MAX_BACKOFF_MS, exp);
                long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(250L, capped / 4));
                long delayMs = Math.min(MAX_BACKOFF_MS, capped + jitter);
                LOG.info("[DebugBridge] Remote connection to "
                        + hostDisplay
                        + " closed ("
                        + cleanReason
                        + "); reconnecting in "
                        + delayMs
                        + "ms");
                cancelReconnectLocked();
                reconnectFuture = scheduler.schedule(
                        () -> {
                            synchronized (stateLock) {
                                if (desiredConnected && sessionToken != null) {
                                    state = State.CONNECTING;
                                    openSocketLocked();
                                }
                            }
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS);
                return;
            }
        }

        LOG.info("[DebugBridge] Remote session on " + hostDisplay + " ended: " + cleanReason);
        playerNotifier.accept(
                code != CLOSE_USER_DISCONNECT,
                "Remote session on "
                        + hostDisplay
                        + " ended ("
                        + cleanReason
                        + "). Run /debugbridge pair "
                        + hostDisplay
                        + " <code> to reconnect.");
    }

    private void cancelReconnectLocked() {
        if (reconnectFuture != null) {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
    }

    private void closeActiveSocketLocked(int code, String reason) {
        if (activeSocket != null) {
            WebSocketClient old = activeSocket;
            activeSocket = null;
            try {
                old.close(code, reason);
            } catch (Exception ignore) {
            }
        }
    }

    private static String extractErrorDetail(String rawJson, String fallback) {
        if (rawJson == null || rawJson.isBlank()) return fallback;
        try {
            JsonObject obj = JsonParser.parseString(rawJson).getAsJsonObject();
            if (obj.has("detail") && obj.get("detail").isJsonPrimitive()) {
                return obj.get("detail").getAsString();
            }
            if (obj.has("error") && obj.get("error").isJsonPrimitive()) {
                return obj.get("error").getAsString();
            }
        } catch (Exception ignore) {
        }
        return rawJson.length() > 160 ? rawJson.substring(0, 160) + "..." : rawJson;
    }
}
