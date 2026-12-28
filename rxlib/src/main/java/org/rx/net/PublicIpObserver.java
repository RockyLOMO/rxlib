package org.rx.net;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.netty.util.NetUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.http.HttpClient;
import org.rx.net.http.HttpClientConfig;

import java.net.URI;
import java.net.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Ordered independent HTTPS sources, strict IPv4 parsing, two agreeing votes, and per-source failure cooldown. */
@Slf4j
public final class PublicIpObserver {
    interface Reader { String read(String endpoint) throws Exception; }

    static final long INITIAL_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(60);
    static final long MAX_COOLDOWN_NANOS = TimeUnit.MINUTES.toNanos(10);
    static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_BACKOFF_ENTRIES = 32;
    private static final BackoffState PRODUCTION_BACKOFF = new BackoffState();

    private PublicIpObserver() { }

    static final class EndpointHealth {
        int consecutiveFailures;
        long cooldownUntilNanos;
        long lastWarnNanos;
        int suppressedWarns;
    }

    static final class BackoffState {
        private final ConcurrentHashMap<String, EndpointHealth> states = new ConcurrentHashMap<>();

        boolean isCoolingDown(String endpoint, long nowNanos) {
            EndpointHealth h = states.get(endpoint);
            return h != null && h.consecutiveFailures > 0 && (nowNanos - h.cooldownUntilNanos) < 0L;
        }

        void recordSuccess(String endpoint) {
            states.remove(endpoint);
        }

        void recordFailure(String endpoint, int index, String host, Throwable error, long nowNanos) {
            if (states.size() >= MAX_BACKOFF_ENTRIES && !states.containsKey(endpoint)) {
                states.clear();
            }
            EndpointHealth h = states.computeIfAbsent(endpoint, k -> new EndpointHealth());
            synchronized (h) {
                h.consecutiveFailures++;
                long cooldown = INITIAL_COOLDOWN_NANOS;
                if (h.consecutiveFailures == 2) {
                    cooldown = INITIAL_COOLDOWN_NANOS * 3L;
                } else if (h.consecutiveFailures >= 3) {
                    cooldown = MAX_COOLDOWN_NANOS;
                }
                h.cooldownUntilNanos = nowNanos + cooldown;
                if (h.consecutiveFailures == 1 || (nowNanos - h.lastWarnNanos) >= WARN_INTERVAL_NANOS) {
                    int suppressed = h.suppressedWarns;
                    h.suppressedWarns = 0;
                    h.lastWarnNanos = nowNanos;
                    log.warn("public IPv4 source failed index={} host={} type={} failures={} cooldown={}s suppressed={}",
                            index, host, error.getClass().getSimpleName(), h.consecutiveFailures,
                            TimeUnit.NANOSECONDS.toSeconds(cooldown), suppressed);
                } else {
                    h.suppressedWarns++;
                }
            }
        }
    }

    private static final class Client {
        static final HttpClient INSTANCE = create();
        @lombok.SneakyThrows private static HttpClient create() {
            HttpClientConfig config = new HttpClientConfig().setTimeoutMillis(3000)
                    .setSslContext(io.netty.handler.ssl.SslContextBuilder.forClient()
                            .sslProvider(io.netty.handler.ssl.SslProvider.JDK).build());
            config.setVerifyHostname(true); config.setIpv4Only(true); config.setProxy(Proxy.NO_PROXY);
            config.setEnableLog(false); config.setFollowRedirects(false);
            return new HttpClient(config);
        }
    }

    public static String observe(String[] endpoints) {
        return observe(endpoints, endpoint -> {
            HttpClient.Request request = HttpClient.request(io.netty.handler.codec.http.HttpMethod.GET, endpoint)
                    .proxy(Proxy.NO_PROXY).timeoutMillis(3000);
            try (HttpClient.Response response = Client.INSTANCE.execute(request)) {
                if (response.code() != 200 || response.bodyStream().getLength() > 2048) {
                    throw new IllegalStateException("IP observer HTTP response rejected");
                }
                return response.bodyAsString();
            }
        }, PRODUCTION_BACKOFF, System::nanoTime);
    }

    static String observe(String[] endpoints, Reader reader) {
        return observe(endpoints, reader, null, System::nanoTime);
    }

    static String observe(String[] endpoints, Reader reader, BackoffState backoff, LongSupplier clockNanos) {
        if (endpoints == null || endpoints.length == 0) {
            throw new IllegalStateException("no two independent HTTPS sources agree on a global IPv4");
        }
        Map<String, Integer> votes = new HashMap<>();
        Set<String> hosts = new HashSet<>();
        int count = Math.min(8, endpoints.length);
        boolean[] deferred = backoff == null ? null : new boolean[count];
        long nowNanos = clockNanos.getAsLong();

        // Pass 1: query healthy (non-cooling-down) independent endpoints first.
        for (int i = 0; i < count; i++) {
            String endpoint = endpoints[i];
            if (backoff != null && endpoint != null && backoff.isCoolingDown(endpoint, nowNanos)) {
                deferred[i] = true;
                continue;
            }
            String agreed = probeOne(i, endpoint, reader, backoff, clockNanos, votes, hosts);
            if (agreed != null) {
                return agreed;
            }
        }
        // Pass 2: if healthy sources did not reach 2 agreeing votes, fall back to cooling-down sources.
        if (deferred != null) {
            for (int i = 0; i < count; i++) {
                if (!deferred[i]) {
                    continue;
                }
                String agreed = probeOne(i, endpoints[i], reader, backoff, clockNanos, votes, hosts);
                if (agreed != null) {
                    return agreed;
                }
            }
        }
        throw new IllegalStateException("no two independent HTTPS sources agree on a global IPv4");
    }

    private static String probeOne(int index, String endpoint, Reader reader, BackoffState backoff,
                                   LongSupplier clockNanos, Map<String, Integer> votes, Set<String> hosts) {
        String hostForLog = "invalid";
        try {
            URI uri = URI.create(endpoint);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("IP observer must be HTTPS without credentials");
            }
            hostForLog = uri.getHost().toLowerCase(Locale.ROOT);
            if (!hosts.add(hostForLog)) {
                return null;
            }
            String ip = parse(uri, reader.read(endpoint));
            if (backoff != null) {
                backoff.recordSuccess(endpoint);
            }
            int vote = votes.getOrDefault(ip, 0) + 1;
            if (vote >= 2) {
                return ip;
            }
            votes.put(ip, vote);
        } catch (Exception error) {
            if (backoff != null && endpoint != null) {
                backoff.recordFailure(endpoint, index, hostForLog, error, clockNanos.getAsLong());
            } else {
                log.warn("public IPv4 source failed index={} type={}", index, error.getClass().getSimpleName());
            }
        }
        return null;
    }

    static String parse(URI uri, String body) {
        if (body == null || body.length() > 2048) throw new IllegalArgumentException("invalid IP response");
        String ip;
        if ("myip.ipip.net".equalsIgnoreCase(uri.getHost()) && "/json".equals(uri.getPath())) {
            JSONObject response = JSON.parseObject(body);
            JSONObject data = response == null ? null : response.getJSONObject("data");
            Object value = data == null ? null : data.get("ip");
            if (!(value instanceof String)) throw new IllegalArgumentException("missing data.ip");
            ip = (String) value;
        } else ip = body.trim();
        if (!NetUtil.isValidIpV4Address(ip) || !Sockets.isGlobalIpv4(Sockets.parseIpAddress(ip)))
            throw new IllegalArgumentException("response is not one global IPv4 literal");
        return ip;
    }
}
