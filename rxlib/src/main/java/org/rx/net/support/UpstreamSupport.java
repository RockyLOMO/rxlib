package org.rx.net.support;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.socks.SocksRpcContract;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Getter
@Setter
@ToString
public class UpstreamSupport {
    public enum Capability {
        TCP,
        UDP,
        ADAPTIVE_UDP,
        RPC,
        DNS_UDP,
        DNS_TCP
    }

    private static final class CapabilityHealth {
        final AtomicInteger consecutiveFailures = new AtomicInteger();
        volatile long degradedUntilNanos;
    }

    public static final String POOL_GENERATION = "rssRouteGeneration";
    public static final int DEFAULT_PASSIVE_FAILURE_THRESHOLD = 3;
    public static final long DEFAULT_PASSIVE_COOLDOWN_MILLIS = 15_000L;
    private String routeId;
    private boolean standardSocks5;
    private org.rx.net.EgressConfig egressConfig = org.rx.net.EgressConfig.none();

    public org.rx.net.EgressCodec getEgressCodec() {
        return egressConfig == null || egressConfig.getTcpCodec() == null
                ? org.rx.net.EgressCodec.NONE : egressConfig.getTcpCodec();
    }

    public void setEgressCodec(org.rx.net.EgressCodec codec) {
        org.rx.net.EgressCodec eff = codec == null ? org.rx.net.EgressCodec.NONE : codec;
        org.rx.net.EgressConfig next = this.egressConfig == null
                ? org.rx.net.EgressConfig.none() : this.egressConfig.copy();
        next.setTcpCodec(eff);
        next.setAllowedCodecs(null);
        next.validateClient();
        this.egressConfig = next;
    }

    public void setEgressConfig(org.rx.net.EgressConfig cfg) {
        this.egressConfig = cfg == null ? org.rx.net.EgressConfig.none() : cfg.copy();
    }
    private AuthenticEndpoint endpoint;
    private SocksRpcContract facade;
    private AuthenticEndpoint tcpClient;
    private InetSocketAddress udpClient;
    private InetSocketAddress adaptiveUdpClient;
    private int udpPort;
    private boolean udp2raw;
    private volatile boolean udpHopRequested;
    private volatile int hopPortFirst;
    private volatile int hopPortLast;
    private int configuredWeight;
    private volatile boolean healthy = true;
    private volatile boolean closed;
    private volatile int healthFailureCount;
    private volatile org.rx.net.socks.SocksRpcCapabilities cachedCapabilities;
    private volatile org.rx.net.transport.core.wire.NativeProtocol.NativeGrant cachedNativeGrant;
    private volatile long configGeneration;

    public void markClosed() {
        closed = true;
        org.rx.net.transport.core.wire.NativeProtocol.NativeGrant g = cachedNativeGrant;
        cachedNativeGrant = null;
        if (g != null) {
            g.wipeSecret();
        }
    }

    public org.rx.net.transport.core.wire.NativeProtocol.NativeGrant peekValidNativeGrant() {
        org.rx.net.transport.core.wire.NativeProtocol.NativeGrant g = cachedNativeGrant;
        if (g == null) {
            return null;
        }
        if (g.isExpired(System.currentTimeMillis() / 1000L)) {
            cachedNativeGrant = null;
            g.wipeSecret();
            return null;
        }
        return g;
    }

    public void updateNativeGrant(org.rx.net.transport.core.wire.NativeProtocol.NativeGrant grant) {
        org.rx.net.transport.core.wire.NativeProtocol.NativeGrant prev = this.cachedNativeGrant;
        this.cachedNativeGrant = grant;
        if (prev != null && prev != grant) {
            prev.wipeSecret();
        }
    }
    private UpstreamSupport connectionTracker;
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final CapabilityHealth[] capabilityHealth = initCapabilityHealth();

    private static CapabilityHealth[] initCapabilityHealth() {
        CapabilityHealth[] states = new CapabilityHealth[Capability.values().length];
        for (int i = 0; i < states.length; i++) {
            states[i] = new CapabilityHealth();
        }
        return states;
    }

    public UpstreamSupport(AuthenticEndpoint endpoint, SocksRpcContract facade) {
        this.endpoint = endpoint;
        this.facade = facade;
    }

    public void recordSuccess(Capability capability) {
        if (capability == null) {
            return;
        }
        CapabilityHealth state = capabilityHealth[capability.ordinal()];
        state.consecutiveFailures.set(0);
        state.degradedUntilNanos = 0L;
    }

    public void recordFailure(Capability capability) {
        recordFailure(capability, DEFAULT_PASSIVE_FAILURE_THRESHOLD, DEFAULT_PASSIVE_COOLDOWN_MILLIS);
    }

    public void recordFailure(Capability capability, int threshold, long cooldownMillis) {
        if (capability == null) {
            return;
        }
        int effectiveThreshold = Math.max(1, threshold);
        long effectiveCooldown = Math.max(1L, cooldownMillis);
        CapabilityHealth state = capabilityHealth[capability.ordinal()];
        int failures = state.consecutiveFailures.incrementAndGet();
        if (failures >= effectiveThreshold) {
            state.degradedUntilNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveCooldown);
            DiagnosticMetrics.record("rss.upstream.capability.degraded", 1D,
                    "route=" + (routeId == null ? String.valueOf(endpoint) : routeId) + ",cap=" + capability.name());
        }
    }

    public boolean isCapabilityDegraded(Capability capability) {
        if (capability == null) {
            return false;
        }
        long until = capabilityHealth[capability.ordinal()].degradedUntilNanos;
        return until != 0L && System.nanoTime() - until < 0L;
    }

    public boolean isCapabilityHealthy(Capability capability) {
        if (capability == null) {
            return healthy;
        }
        if (capability == Capability.ADAPTIVE_UDP) {
            return !isCapabilityDegraded(Capability.ADAPTIVE_UDP);
        }
        if (capability == Capability.RPC && facade == null) {
            return false;
        }
        if (!healthy) {
            return false;
        }
        return !isCapabilityDegraded(capability);
    }

    public boolean isDnsCapable() {
        return standardSocks5 || facade != null;
    }

    public int capabilityFailureCount(Capability capability) {
        return capability == null ? 0 : capabilityHealth[capability.ordinal()].consecutiveFailures.get();
    }

    public void resetCapabilityHealth(Capability capability) {
        recordSuccess(capability);
    }

    public int retainConnection() {
        UpstreamSupport tracker = connectionTracker;
        if (tracker != null) {
            return tracker.retainConnection();
        }
        return changeActiveConnections(1);
    }

    public int releaseConnection() {
        UpstreamSupport tracker = connectionTracker;
        if (tracker != null) {
            return tracker.releaseConnection();
        }
        return changeActiveConnections(-1);
    }

    private int changeActiveConnections(int delta) {
        int count = delta > 0 ? activeConnections.incrementAndGet() : activeConnections.decrementAndGet();
        if (count < 0) {
            activeConnections.compareAndSet(count, 0);
            count = 0;
        }
        DiagnosticMetrics.record("rss.upstream.active.connections", count, "endpoint=" + endpoint);
        return count;
    }

    public int activeConnectionCount() {
        UpstreamSupport tracker = connectionTracker;
        if (tracker != null) {
            return tracker.activeConnectionCount();
        }
        return activeConnections.get();
    }
}
