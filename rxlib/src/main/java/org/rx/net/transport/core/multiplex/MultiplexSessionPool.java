package org.rx.net.transport.core.multiplex;

import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import org.rx.core.Tasks;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.socks.SocksConfig;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Bounded Scheme B session pool managing shared {@link MultiplexTransportSession} instances per
 * strictly isolated {@link MultiplexSessionConfig.SessionPoolKey} (N6.1).
 *
 * <p>Key properties:
 * <ul>
 *   <li>Single-flight session creation: concurrent initial streams under the same key share ONE
 *       connecting session instead of spawning N parent sessions.</li>
 *   <li>Default cap: max 2 live sessions per compatible key, max 64 streams &amp; 64 flows per session,
 *       idle sessions reclaimed after {@code idleTimeoutMillis} (default 60s) via one shared {@link Tasks} timer.</li>
 *   <li>Exposes exact telemetry: session reuse hits vs new cold/warm sessions, active sessions/streams/flows.</li>
 * </ul>
 * </p>
 */
public final class MultiplexSessionPool implements AutoCloseable {
    public static final int DEFAULT_MAX_SESSIONS_PER_KEY = 2;
    public static final long DEFAULT_IDLE_TIMEOUT_MILLIS = 60_000L;
    private static final long REAPER_INTERVAL_MILLIS = 10_000L;

    private final int maxSessionsPerKey;
    private final RecoveryMemoryBudget memoryBudget;
    private final ConcurrentHashMap<MultiplexSessionConfig.SessionPoolKey, List<MultiplexTransportSession>> pools =
            new ConcurrentHashMap<>();
    private final Object poolLock = new Object();
    private volatile ScheduledFuture<?> reaperTask;
    private volatile boolean closed;

    private final AtomicLong sessionReuseHits = new AtomicLong();
    private final AtomicLong sessionCreates = new AtomicLong();
    private final AtomicLong warmZeroRttCreates = new AtomicLong();
    private final AtomicLong coldCreates = new AtomicLong();

    public MultiplexSessionPool() {
        this(DEFAULT_MAX_SESSIONS_PER_KEY, RecoveryMemoryBudget.GLOBAL);
    }

    public MultiplexSessionPool(int maxSessionsPerKey, RecoveryMemoryBudget memoryBudget) {
        this.maxSessionsPerKey = Math.max(1, maxSessionsPerKey);
        this.memoryBudget = memoryBudget == null ? RecoveryMemoryBudget.GLOBAL : memoryBudget;
    }

    public ChannelFuture openStream(EventLoop preferredLoop,
                                    MultiplexSessionConfig config,
                                    SocksConfig rawSocksConfig,
                                    Supplier<NativeProtocol.NativeGrant> grantSupplier,
                                    Runnable onGrantRejected,
                                    byte[] metadata,
                                    byte[] optionalEarlyData,
                                    boolean allowEarlyForward,
                                    Consumer<MultiplexStreamChannel> preConnectInit) {
        return openStream(preferredLoop, config, MultiplexSocketSnapshot.fromSocksConfig(rawSocksConfig),
                grantSupplier, onGrantRejected, metadata, optionalEarlyData, allowEarlyForward,
                preConnectInit, 0L, null);
    }

    public ChannelFuture openStream(EventLoop preferredLoop,
                                    MultiplexSessionConfig config,
                                    MultiplexSocketSnapshot socketSnapshot,
                                    Supplier<NativeProtocol.NativeGrant> grantSupplier,
                                    Runnable onGrantRejected,
                                    byte[] metadata,
                                    byte[] optionalEarlyData,
                                    boolean allowEarlyForward,
                                    Consumer<MultiplexStreamChannel> preConnectInit,
                                    long openDeadlineNanos,
                                    MultiplexCarrierAdapter carrierAdapter) {
        if (openDeadlineNanos != 0L && openDeadlineNanos - System.nanoTime() <= 0L) {
            MultiplexStreamChannel failedCh = new MultiplexStreamChannel(null, 0, null, config.tcpServerEndpoint);
            DefaultChannelPromise failed = new DefaultChannelPromise(failedCh, preferredLoop);
            failed.tryFailure(new java.util.concurrent.TimeoutException("Multiplex stream open deadline exceeded"));
            return failed;
        }
        MultiplexTransportSession session = acquireSession(preferredLoop, config, socketSnapshot,
                grantSupplier, onGrantRejected, false, openDeadlineNanos, carrierAdapter);
        if (session == null) {
            MultiplexStreamChannel failedCh = new MultiplexStreamChannel(null, 0, null, config.tcpServerEndpoint);
            DefaultChannelPromise failed = new DefaultChannelPromise(failedCh, preferredLoop);
            failed.tryFailure(new IOException("Multiplex session pool closed or at capacity"));
            return failed;
        }
        return session.openStreamChannel(metadata, optionalEarlyData, allowEarlyForward, preConnectInit, openDeadlineNanos);
    }

    public CompletableFuture<MultiplexTransportSession.DatagramFlowHandle> openDatagramFlow(
            EventLoop preferredLoop,
            MultiplexSessionConfig config,
            SocksConfig rawSocksConfig,
            Supplier<NativeProtocol.NativeGrant> grantSupplier,
            Runnable onGrantRejected,
            byte[] metadata,
            byte[] optionalEarlyDatagram,
            int ttlMillis,
            MultiplexTransportSession.DatagramWireAdapter wireAdapter) {
        MultiplexTransportSession session = acquireSession(preferredLoop, config,
                MultiplexSocketSnapshot.fromSocksConfig(rawSocksConfig),
                grantSupplier, onGrantRejected, true, 0L, null);
        if (session == null) {
            CompletableFuture<MultiplexTransportSession.DatagramFlowHandle> f = new CompletableFuture<>();
            f.completeExceptionally(new IOException("Multiplex session pool closed or at capacity"));
            return f;
        }
        return session.openDatagramFlow(metadata, optionalEarlyDatagram, ttlMillis, wireAdapter);
    }

    private MultiplexTransportSession acquireSession(EventLoop preferredLoop,
                                                     MultiplexSessionConfig config,
                                                     MultiplexSocketSnapshot socketSnapshot,
                                                     Supplier<NativeProtocol.NativeGrant> grantSupplier,
                                                     Runnable onGrantRejected,
                                                     boolean forDatagram,
                                                     long openDeadlineNanos,
                                                     MultiplexCarrierAdapter carrierAdapter) {
        if (closed) {
            return null;
        }
        MultiplexSessionConfig.SessionPoolKey key = config.poolKey();
        int keyCap = config.maxSessionsPerKey > 0
                ? Math.min(maxSessionsPerKey, config.maxSessionsPerKey)
                : maxSessionsPerKey;
        long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        long stuckConnectMs = Math.max(config.controlTimingPolicy != null ? 5_000L : 20_000L,
                config.connectTimeoutMillis + 15_000L);
        List<MultiplexTransportSession> evicted = null;
        MultiplexTransportSession chosen;
        synchronized (poolLock) {
            if (closed) {
                return null;
            }
            List<MultiplexTransportSession> list = pools.get(key);
            if (list != null) {
                MultiplexTransportSession best = null;
                int bestLoad = Integer.MAX_VALUE;
                for (int i = list.size() - 1; i >= 0; i--) {
                    MultiplexTransportSession s = list.get(i);
                    boolean stuckConnecting = s.lifecycleState() == MultiplexTransportSession.LifecycleState.CONNECTING
                            && s.connectStartMillis() > 0L
                            && (now - s.connectStartMillis()) >= stuckConnectMs;
                    if (s.isClosed() || s.lifecycleState() == MultiplexTransportSession.LifecycleState.DRAINING
                            || s.isDeadCarrier() || stuckConnecting) {
                        list.remove(i);
                        if (!s.isClosed()) {
                            if (evicted == null) {
                                evicted = new ArrayList<>();
                            }
                            evicted.add(s);
                        }
                        continue;
                    }
                    boolean hasCap = forDatagram ? s.canAcceptMoreFlows() : s.canAcceptMoreStreams();
                    if (hasCap) {
                        int load = s.activeStreamCount() + s.activeFlowCount();
                        // Single-flight: prefer existing active or connecting session with room!
                        if (load < bestLoad) {
                            best = s;
                            bestLoad = load;
                        }
                    }
                }
                if (best != null) {
                    sessionReuseHits.incrementAndGet();
                    if (DiagnosticMetrics.isEnabled()) {
                        DiagnosticMetrics.record("rx.core.parent.reuse.count", 1D, "role=" + roleMetricTag(config.roleTag));
                    }
                    chosen = best;
                    list = null;
                } else if (list.size() >= keyCap) {
                    if (DiagnosticMetrics.isEnabled()) {
                        DiagnosticMetrics.record("rx.core.parent.reject.count", 1D, "role=" + roleMetricTag(config.roleTag));
                    }
                    chosen = null;
                    list = null;
                } else {
                    chosen = null;
                }
            } else {
                list = new ArrayList<>(keyCap);
                pools.put(key, list);
                chosen = null;
            }

            if (chosen == null && list != null) {
                NativeProtocol.NativeGrant grant = (config.zeroRttEnabled && grantSupplier != null)
                        ? grantSupplier.get() : null;
                final List<MultiplexTransportSession> bucket = list;
                final MultiplexTransportSession[] holder = new MultiplexTransportSession[1];
                MultiplexTransportSession created = MultiplexTransportSession.createClient(
                        preferredLoop, config, socketSnapshot, grant, memoryBudget, onGrantRejected,
                        () -> removeSession(key, bucket, holder[0]), carrierAdapter, openDeadlineNanos);
                holder[0] = created;
                bucket.add(created);
                sessionCreates.incrementAndGet();
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("rx.core.parent.create.count", 1D, "role=" + roleMetricTag(config.roleTag));
                }
                if (grant != null && !grant.isExpired(System.currentTimeMillis() / 1000L)) {
                    warmZeroRttCreates.incrementAndGet();
                } else {
                    coldCreates.incrementAndGet();
                }
                ensureReaperStarted();
                chosen = created;
            }
        }
        if (evicted != null) {
            for (MultiplexTransportSession dead : evicted) {
                dead.close();
            }
        }
        return chosen;
    }

    private void removeSession(MultiplexSessionConfig.SessionPoolKey key,
                               List<MultiplexTransportSession> bucket,
                               MultiplexTransportSession session) {
        if (session == null) {
            return;
        }
        synchronized (poolLock) {
            bucket.remove(session);
            if (bucket.isEmpty()) {
                pools.remove(key, bucket);
            }
        }
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.core.parent.close.count", 1D, "role=other");
        }
    }

    static String roleMetricTag(String rawRole) {
        if ("pooled".equals(rawRole) || "event".equals(rawRole) || "data".equals(rawRole)) {
            return rawRole;
        }
        return "other";
    }

    private void ensureReaperStarted() {
        if (reaperTask != null || closed) {
            return;
        }
        reaperTask = Tasks.schedulePeriod(this::reapIdleSessions, REAPER_INTERVAL_MILLIS);
    }

    private void reapIdleSessions() {
        if (closed) {
            return;
        }
        long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        List<MultiplexTransportSession> toClose = new ArrayList<>();
        synchronized (poolLock) {
            for (Map.Entry<MultiplexSessionConfig.SessionPoolKey, List<MultiplexTransportSession>> e : pools.entrySet()) {
                List<MultiplexTransportSession> list = e.getValue();
                for (int i = list.size() - 1; i >= 0; i--) {
                    MultiplexTransportSession s = list.get(i);
                    if (s.isClosed()) {
                        list.remove(i);
                    } else if (s.isDeadCarrier()
                            || (s.activeStreamCount() == 0 && s.activeFlowCount() == 0
                                && s.lifecycleState() == MultiplexTransportSession.LifecycleState.ACTIVE
                                && (now - s.lastActivityMillis()) >= DEFAULT_IDLE_TIMEOUT_MILLIS)) {
                        list.remove(i);
                        toClose.add(s);
                    }
                }
                if (list.isEmpty()) {
                    pools.remove(e.getKey(), list);
                }
            }
        }
        for (MultiplexTransportSession s : toClose) {
            s.close();
        }
    }

    public void drainAllForReload() {
        List<MultiplexTransportSession> all = snapshotSessions();
        for (MultiplexTransportSession s : all) {
            s.sendGoAwayAndDrain(1);
        }
    }

    public List<MultiplexTransportSession> snapshotSessions() {
        List<MultiplexTransportSession> out = new ArrayList<>();
        synchronized (poolLock) {
            for (List<MultiplexTransportSession> list : pools.values()) {
                out.addAll(list);
            }
        }
        return out;
    }

    public int activeSessionCount() {
        synchronized (poolLock) {
            int c = 0;
            for (List<MultiplexTransportSession> list : pools.values()) {
                c += list.size();
            }
            return c;
        }
    }

    public long sessionReuseHits() {
        return sessionReuseHits.get();
    }

    public long sessionCreates() {
        return sessionCreates.get();
    }

    public long warmZeroRttCreates() {
        return warmZeroRttCreates.get();
    }

    public long coldCreates() {
        return coldCreates.get();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        ScheduledFuture<?> t = reaperTask;
        reaperTask = null;
        if (t != null) {
            t.cancel(false);
        }
        List<MultiplexTransportSession> all;
        synchronized (poolLock) {
            all = new ArrayList<>();
            for (List<MultiplexTransportSession> list : pools.values()) {
                all.addAll(list);
            }
            pools.clear();
        }
        for (MultiplexTransportSession s : all) {
            s.closeAndWait(2_000L);
        }
    }
}
