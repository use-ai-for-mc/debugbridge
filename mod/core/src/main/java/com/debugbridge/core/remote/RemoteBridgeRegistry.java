package com.debugbridge.core.remote;

import com.debugbridge.core.server.BridgeServer;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Manages outbound ephemeral connections to one or more external remote debuggers,
 * keyed by normalized endpoint URL (e.g. {@code https://imf.chenweikeng.com}).
 */
public final class RemoteBridgeRegistry {
    private final Supplier<BridgeServer> serverSupplier;
    private final String mcVersion;
    private final BiConsumer<Boolean, String> playerNotifier;
    private final ConcurrentHashMap<String, RemoteBridgeClient> clients = new ConcurrentHashMap<>();

    public RemoteBridgeRegistry(
            Supplier<BridgeServer> serverSupplier, String mcVersion, BiConsumer<Boolean, String> playerNotifier) {
        this.serverSupplier = serverSupplier;
        this.mcVersion = mcVersion;
        this.playerNotifier = playerNotifier != null ? playerNotifier : (err, msg) -> {};
    }

    public static String endpointDisplayHost(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return "unknown";
        try {
            URI u = URI.create(baseUrl);
            String host = u.getHost();
            int port = u.getPort();
            if (host != null) {
                return port > 0 ? (host + ":" + port) : host;
            }
        } catch (Exception ignore) {
        }
        return baseUrl;
    }

    public CompletableFuture<RemoteBridgeClient.PairResult> pairAndConnect(String rawEndpoint, String rawCode) {
        final String targetBase;
        try {
            targetBase = RemoteBridgeClient.normalizeBaseUrl(rawEndpoint);
        } catch (Exception e) {
            String msg = "Invalid debugger endpoint: " + e.getMessage();
            playerNotifier.accept(true, msg);
            return CompletableFuture.completedFuture(new RemoteBridgeClient.PairResult(false, null, null, null, msg));
        }

        RemoteBridgeClient client = clients.compute(targetBase, (key, existing) -> {
            if (existing != null) {
                existing.shutdown();
            }
            return new RemoteBridgeClient(serverSupplier, mcVersion, playerNotifier);
        });
        return client.pairAndConnect(targetBase, rawCode).whenComplete((res, err) -> {
            if (err != null || (res != null && !res.ok())) {
                clients.remove(targetBase, client);
                client.shutdown();
            }
        });
    }

    /**
     * Disconnects either all remote debuggers (when {@code endpointFilter} is
     * null, blank, or {@code "all"}) or the matching endpoint(s) by host/URL.
     *
     * @return number of sessions disconnected
     */
    public int disconnect(String endpointFilter) {
        String trimmed = endpointFilter == null ? "" : endpointFilter.trim();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("all")) {
            int count = 0;
            for (Map.Entry<String, RemoteBridgeClient> entry : clients.entrySet()) {
                if (clients.remove(entry.getKey(), entry.getValue())) {
                    if (entry.getValue().getStatus().isActiveOrConnecting()) {
                        count++;
                    }
                    entry.getValue().shutdown();
                }
            }
            if (count > 0) {
                playerNotifier.accept(false, "Disconnected " + count + " remote debugger session(s).");
            }
            return count;
        }

        String normalizedFilter = null;
        try {
            normalizedFilter = RemoteBridgeClient.normalizeBaseUrl(trimmed);
        } catch (Exception ignore) {
        }
        String lowerRaw = trimmed.toLowerCase(Locale.ROOT);
        int count = 0;
        for (Map.Entry<String, RemoteBridgeClient> entry : clients.entrySet()) {
            String key = entry.getKey();
            String host = endpointDisplayHost(key).toLowerCase(Locale.ROOT);
            if (key.equalsIgnoreCase(normalizedFilter)
                    || host.equals(lowerRaw)
                    || key.toLowerCase(Locale.ROOT).contains(lowerRaw)) {
                if (clients.remove(key, entry.getValue())) {
                    count++;
                    entry.getValue().shutdown();
                    playerNotifier.accept(false, "Disconnected remote debugger (" + endpointDisplayHost(key) + ").");
                }
            }
        }
        return count;
    }

    public List<RemoteBridgeClient.StatusSnapshot> listStatuses() {
        List<RemoteBridgeClient.StatusSnapshot> out = new ArrayList<>();
        for (Map.Entry<String, RemoteBridgeClient> entry : clients.entrySet()) {
            RemoteBridgeClient.StatusSnapshot st = entry.getValue().getStatus();
            if (st.state() == RemoteBridgeClient.State.DISCONNECTED) {
                clients.remove(entry.getKey(), entry.getValue());
            } else {
                out.add(st);
            }
        }
        out.sort(Comparator.comparing(RemoteBridgeClient.StatusSnapshot::endpointHost));
        return out;
    }

    public void shutdownAll() {
        for (Map.Entry<String, RemoteBridgeClient> entry : clients.entrySet()) {
            if (clients.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().shutdown();
            }
        }
    }
}
