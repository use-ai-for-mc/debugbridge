package com.debugbridge.core.remote;

import static org.junit.jupiter.api.Assertions.*;

import com.debugbridge.core.mapping.PassthroughResolver;
import com.debugbridge.core.screenshot.ScreenshotProvider;
import com.debugbridge.core.script.DirectDispatcher;
import com.debugbridge.core.server.BridgeServer;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RemoteBridgeClientTest {
    private HttpServer mockHttpHub1;
    private MockRemoteWsHub mockWsHub1;
    private HttpServer mockHttpHub2;
    private MockRemoteWsHub mockWsHub2;
    private BridgeServer localBridge;
    private RemoteBridgeRegistry registry;
    private Path tempDir;
    private Path lastCapturedTempFile;
    private final List<String> notifications = new CopyOnWriteArrayList<>();

    static final class MockRemoteWsHub extends WebSocketServer {
        volatile String lastAuthHeader;
        volatile String lastBootId;
        final LinkedBlockingQueue<String> inboundMessages = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<WebSocket> connects = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> closes = new LinkedBlockingQueue<>();

        MockRemoteWsHub() {
            super(new InetSocketAddress("127.0.0.1", 0));
            setReuseAddr(true);
        }

        @Override
        public void onOpen(WebSocket conn, ClientHandshake handshake) {
            lastAuthHeader = handshake.getFieldValue("Authorization");
            lastBootId = handshake.getFieldValue("X-DebugBridge-Boot-Id");
            connects.offer(conn);
        }

        @Override
        public void onClose(WebSocket conn, int code, String reason, boolean remote) {
            closes.offer(code + ":" + reason);
        }

        @Override
        public void onMessage(WebSocket conn, String message) {
            inboundMessages.offer(message);
        }

        @Override
        public void onError(WebSocket conn, Exception ex) {}

        @Override
        public void onStart() {}
    }

    private static HttpServer startPairingHttpServer(MockRemoteWsHub wsHub, String expectedCode, String label)
            throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/api/debugbridge/pair", exchange -> {
            String reqJson = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject req = JsonParser.parseString(reqJson).getAsJsonObject();
            String code = req.get("code").getAsString();
            if (!expectedCode.equals(code)) {
                byte[] err = "{\"detail\":\"Invalid or expired pairing code\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            String wsUrl = "ws://127.0.0.1:" + wsHub.getPort() + "/ws/debugbridge";
            String resp = "{\"ws_url\":\""
                    + wsUrl
                    + "\",\"session_token\":\"ephem_tok_"
                    + expectedCode
                    + "\",\"account_label\":\""
                    + label
                    + "\"}";
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        http.start();
        return http;
    }

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("remote-bridge-test-");
        Files.createDirectories(tempDir.resolve("logs"));
        Files.writeString(
                tempDir.resolve("logs/latest.log"),
                "[12:00:01] [Render thread/INFO]: Starting game --accessToken secret_tok_123\n"
                        + "[12:00:02] [Render thread/INFO]: [CHAT] <PlayerA> private message\n"
                        + "[12:00:03] [Render thread/WARN]: [imaginemorefun] HUD layout warning\n");

        ScreenshotProvider stubScreenshot = (downscale, quality, timeoutMs) -> {
            Path p = Files.createTempFile(tempDir, "shot-", ".jpg");
            byte[] fakeJpeg = new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
            Files.write(p, fakeJpeg);
            lastCapturedTempFile = p;
            return new ScreenshotProvider.Capture(p.toString(), 640, 360, fakeJpeg.length);
        };

        localBridge =
                new BridgeServer(0, new PassthroughResolver("26.2"), new DirectDispatcher(), null, stubScreenshot);
        localBridge.setGameDir(tempDir);

        mockWsHub1 = new MockRemoteWsHub();
        mockWsHub1.start();
        mockWsHub2 = new MockRemoteWsHub();
        mockWsHub2.start();
        long deadline = System.currentTimeMillis() + 3000;
        while ((mockWsHub1.getPort() <= 0 || mockWsHub2.getPort() <= 0) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        mockHttpHub1 = startPairingHttpServer(mockWsHub1, "7K9P-2X", "@alice");
        mockHttpHub2 = startPairingHttpServer(mockWsHub2, "ABCD-99", "@dev2");

        registry = new RemoteBridgeRegistry(
                () -> localBridge, "26.2", (isErr, msg) -> notifications.add((isErr ? "ERR:" : "INFO:") + msg));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (registry != null) {
            registry.shutdownAll();
        }
        if (mockHttpHub1 != null) mockHttpHub1.stop(0);
        if (mockHttpHub2 != null) mockHttpHub2.stop(0);
        if (mockWsHub1 != null) mockWsHub1.stop(500);
        if (mockWsHub2 != null) mockWsHub2.stop(500);
        if (tempDir != null) {
            Files.walk(tempDir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                }
            });
        }
    }

    @Test
    void supportsMultipleSimultaneousDebuggersAndSelectiveDisconnect() throws Exception {
        String ep1 = "127.0.0.1:" + mockHttpHub1.getAddress().getPort();
        String ep2 = "localhost:" + mockHttpHub2.getAddress().getPort();

        assertTrue(
                registry.pairAndConnect(ep1, "7K9P-2X").get(5, TimeUnit.SECONDS).ok());
        assertTrue(
                registry.pairAndConnect(ep2, "ABCD-99").get(5, TimeUnit.SECONDS).ok());

        WebSocket conn1 = mockWsHub1.connects.poll(5, TimeUnit.SECONDS);
        WebSocket conn2 = mockWsHub2.connects.poll(5, TimeUnit.SECONDS);
        assertNotNull(conn1);
        assertNotNull(conn2);
        assertEquals(2, registry.listStatuses().size());

        // Both debuggers can concurrently dispatch requests to the client
        conn1.send("{\"id\":\"r1\",\"type\":\"execute\",\"payload\":{\"code\":\"return 20 + 22\"}}");
        JsonObject r1 = JsonParser.parseString(mockWsHub1.inboundMessages.poll(5, TimeUnit.SECONDS))
                .getAsJsonObject();
        assertTrue(r1.get("success").getAsBoolean());
        assertEquals(42, r1.getAsJsonObject("result").get("value").getAsInt());

        conn2.send("{\"id\":\"r2\",\"type\":\"screenshot\",\"payload\":{\"inlineBase64\":true}}");
        JsonObject r2 = JsonParser.parseString(mockWsHub2.inboundMessages.poll(5, TimeUnit.SECONDS))
                .getAsJsonObject();
        assertTrue(r2.get("success").getAsBoolean());
        JsonObject shot = r2.getAsJsonObject("result");
        assertFalse(shot.has("path"));
        assertEquals(7, Base64.getDecoder().decode(shot.get("base64Jpeg").getAsString()).length);
        assertFalse(Files.exists(lastCapturedTempFile));

        // Disconnect only ep1; ep2 remains active!
        assertEquals(1, registry.disconnect(ep1));
        String close1 = mockWsHub1.closes.poll(5, TimeUnit.SECONDS);
        assertNotNull(close1);
        assertTrue(close1.startsWith("1000:client_shutdown"), "Got: " + close1);
        assertEquals(1, registry.listStatuses().size());

        conn2.send("{\"id\":\"r3\",\"type\":\"clientLogs\",\"payload\":{\"lines\":20}}");
        JsonObject r3 = JsonParser.parseString(mockWsHub2.inboundMessages.poll(5, TimeUnit.SECONDS))
                .getAsJsonObject();
        assertTrue(r3.get("success").getAsBoolean());
        String joined = r3.getAsJsonObject("result").getAsJsonArray("lines").toString();
        assertFalse(joined.contains("secret_tok_123"));
        assertTrue(joined.contains("HUD layout warning"));

        // Game close shuts down all remaining debuggers
        registry.shutdownAll();
        String close2 = mockWsHub2.closes.poll(5, TimeUnit.SECONDS);
        assertNotNull(close2);
        assertTrue(close2.startsWith("1000:client_shutdown"), "Got: " + close2);
        assertEquals(0, registry.listStatuses().size());
    }

    @Test
    void serverRevocationStopsReconnectingImmediately() throws Exception {
        String ep1 = "127.0.0.1:" + mockHttpHub1.getAddress().getPort();
        assertTrue(
                registry.pairAndConnect(ep1, "7K9P-2X").get(5, TimeUnit.SECONDS).ok());
        WebSocket conn = mockWsHub1.connects.poll(5, TimeUnit.SECONDS);
        assertNotNull(conn);

        conn.close(4001, "Token revoked");
        long deadline = System.currentTimeMillis() + 3000;
        while (!registry.listStatuses().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(30);
        }
        assertTrue(registry.listStatuses().isEmpty());
        assertNull(mockWsHub1.connects.poll(1200, TimeUnit.MILLISECONDS));
    }

    @Test
    void requiresExplicitEndpointAndRejectsPlainHttpForRemoteHost() {
        assertThrows(IllegalArgumentException.class, () -> RemoteBridgeClient.normalizeBaseUrl(""));
        assertThrows(
                IllegalArgumentException.class,
                () -> RemoteBridgeClient.normalizeBaseUrl("http://debugger.example.com"));
        assertEquals("https://debugger.example.com", RemoteBridgeClient.normalizeBaseUrl("debugger.example.com/"));
        assertEquals("http://localhost:12022", RemoteBridgeClient.normalizeBaseUrl("localhost:12022"));
    }
}
