package org.rx.net.socks;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Cache;
import org.rx.core.CachePolicy;
import org.rx.core.Disposable;
import org.rx.core.ObjectPool;
import org.rx.core.Tasks;
import org.rx.core.cache.MemoryCache;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.NetObjectPool;
import org.rx.net.Sockets;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.socks.Socks5Client.Socks5UdpLease;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.SocksUdpUpstream;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Demand-driven TCP warm pool &amp; UDP lease pool manager.
 * <ul>
 *     <li>Uses a single shared lazy maintenance scheduler across all TCP warm pools (zero per-pool timers;
 *         cancelled automatically when no pools remain).</li>
 *     <li>Idle pools shrink target capacity to 0 and stop dialing once inactive past {@code maxIdleMillis}.</li>
 *     <li>Enforces process-wide budgets on pool key count, ready warm channels, and concurrent in-flight dials.</li>
 *     <li>Wires route-generation-scoped {@link UpstreamSupport} onto warmed channels for adaptive UDP health feedback.</li>
 * </ul>
 */
@Slf4j
public final class Socks5UpstreamPoolManager extends Disposable {
    public static final Socks5UpstreamPoolManager INSTANCE = new Socks5UpstreamPoolManager();
    public static final int DEFAULT_MAX_TCP_POOLS = 64;
    public static final int DEFAULT_MAX_UDP_POOLS = 64;
    public static final int DEFAULT_MAX_TOTAL_WARM_CHANNELS = 64;
    public static final int DEFAULT_MAX_IN_FLIGHT_CREATES = 8;

    @Getter
    @RequiredArgsConstructor
    public static final class TcpWarmPoolStats {
        private final int poolCount;
        private final int readyChannels;
        private final int inFlightCreates;
        private final long hits;
        private final long misses;
        private final long unusedExpired;
        private final long createFailures;
        private final boolean schedulerActive;
    }

    public static final class TcpWarmPool extends Disposable {
        final Socks5UpstreamPoolManager owner;
        final TcpWarmPoolKey key;
        final SocksConfig config;
        final AuthenticEndpoint serverEndpoint;
        final InetSocketAddress adaptiveUdpClient;
        final UpstreamSupport upstreamSupport;
        final Object queueLock = new Object();
        final ConcurrentLinkedDeque<Channel> readyChannels = new ConcurrentLinkedDeque<>();
        final AtomicInteger createFailures = new AtomicInteger();
        final AtomicBoolean refilling = new AtomicBoolean();
        final AtomicLong hits = new AtomicLong();
        final AtomicLong misses = new AtomicLong();
        final AtomicLong unusedExpired = new AtomicLong();
        boolean queueClosed;
        volatile long lastBorrowAtMillis;
        volatile long nextRefillAt;

        TcpWarmPool(Socks5UpstreamPoolManager owner, TcpWarmPoolKey key, SocksConfig config,
                    AuthenticEndpoint serverEndpoint, InetSocketAddress adaptiveUdpClient,
                    UpstreamSupport upstreamSupport) {
            this.owner = owner;
            this.key = key;
            this.config = config;
            this.serverEndpoint = serverEndpoint;
            this.adaptiveUdpClient = adaptiveUdpClient;
            this.upstreamSupport = upstreamSupport;
            this.lastBorrowAtMillis = System.currentTimeMillis();
        }

        Channel borrow() {
            lastBorrowAtMillis = System.currentTimeMillis();
            for (; ; ) {
                Channel channel;
                int remainingReady;
                synchronized (queueLock) {
                    if (queueClosed) {
                        channel = null;
                        remainingReady = 0;
                    } else {
                        channel = readyChannels.pollFirst();
                        if (channel != null) {
                            owner.releaseWarmChannelSlot();
                        }
                        remainingReady = readyChannels.size();
                    }
                }
                if (channel == null) {
                    misses.incrementAndGet();
                    owner.totalMisses.incrementAndGet();
                    if (DiagnosticMetrics.isEnabled()) {
                        DiagnosticMetrics.record("socks.tcp.warm.miss.count", 1D, "key=" + key);
                    }
                    scheduleDemandRefill();
                    return null;
                }
                Socks5WarmupHandler handler = channel.pipeline().get(Socks5WarmupHandler.class);
                if (handler == null || !channel.isActive()) {
                    retire(channel, "inactive", false);
                    continue;
                }
                long age = System.currentTimeMillis() - handler.getReadyAtMillis();
                if (age >= config.getTcpWarmPoolMaxIdleMillis()) {
                    retire(channel, "stale-age", true);
                    continue;
                }
                hits.incrementAndGet();
                owner.totalHits.incrementAndGet();
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("socks.tcp.warm.hit.count", 1D, "key=" + key);
                }
                if (remainingReady < targetSize(System.currentTimeMillis())) {
                    scheduleDemandRefill();
                }
                return channel;
            }
        }

        int targetSize(long nowMillis) {
            if (isClosed() || (upstreamSupport != null && upstreamSupport.isClosed())) {
                return 0;
            }
            int configured = Math.max(0, config.getTcpWarmPoolMinSize());
            if (configured == 0) {
                return 0;
            }
            long idleWindow = Math.max(1000L, config.getTcpWarmPoolMaxIdleMillis());
            if (nowMillis - lastBorrowAtMillis >= idleWindow) {
                // Idle upstream: shrink warm target to 0 and stop dialing until new demand arrives.
                return 0;
            }
            return configured;
        }

        boolean isIdleExpired(long nowMillis) {
            long idleWindow = Math.max(1000L, config.getTcpWarmPoolMaxIdleMillis());
            return readyChannels.isEmpty() && !refilling.get() && nowMillis - lastBorrowAtMillis >= idleWindow * 2L;
        }

        void maintain(long nowMillis) {
            if (isClosed()) {
                return;
            }
            // Evict expired or inactive channels first so unused connections never linger.
            pruneStale(nowMillis);
            int target = targetSize(nowMillis);
            if (target == 0) {
                // Drain surplus ready channels atomically under queueLock once the pool goes idle.
                java.util.List<Channel> drained = drainReadyChannels(false);
                for (Channel surplus : drained) {
                    retire(surplus, "idle-shrink", true);
                }
                return;
            }
            if (nowMillis < nextRefillAt || readyChannels.size() >= target) {
                return;
            }
            scheduleDemandRefill();
        }

        private void pruneStale(long nowMillis) {
            long maxIdle = Math.max(1000L, config.getTcpWarmPoolMaxIdleMillis());
            java.util.List<Channel> inactiveList = null;
            java.util.List<Channel> expiredList = null;
            synchronized (queueLock) {
                if (queueClosed || readyChannels.isEmpty()) {
                    return;
                }
                for (java.util.Iterator<Channel> it = readyChannels.iterator(); it.hasNext(); ) {
                    Channel ch = it.next();
                    Socks5WarmupHandler h = ch.pipeline().get(Socks5WarmupHandler.class);
                    boolean inactive = h == null || !ch.isActive();
                    boolean expired = !inactive && (nowMillis - h.getReadyAtMillis() >= maxIdle);
                    if (inactive || expired) {
                        it.remove();
                        owner.releaseWarmChannelSlot();
                        if (inactive) {
                            if (inactiveList == null) {
                                inactiveList = new java.util.ArrayList<>();
                            }
                            inactiveList.add(ch);
                        } else {
                            if (expiredList == null) {
                                expiredList = new java.util.ArrayList<>();
                            }
                            expiredList.add(ch);
                        }
                    }
                }
            }
            if (inactiveList != null) {
                for (Channel ch : inactiveList) {
                    retire(ch, "inactive", false);
                }
            }
            if (expiredList != null) {
                for (Channel ch : expiredList) {
                    retire(ch, "stale-age", true);
                }
            }
        }

        private java.util.List<Channel> drainReadyChannels(boolean markClosed) {
            java.util.List<Channel> drained = new java.util.ArrayList<>();
            synchronized (queueLock) {
                if (markClosed) {
                    queueClosed = true;
                }
                Channel ch;
                while ((ch = readyChannels.pollFirst()) != null) {
                    owner.releaseWarmChannelSlot();
                    drained.add(ch);
                }
            }
            return drained;
        }

        private void scheduleDemandRefill() {
            if (isClosed() || !refilling.compareAndSet(false, true)) {
                return;
            }
            boolean submitted = false;
            try {
                submitted = Sockets.scheduler().tryExecute(() -> {
                    try {
                        refill();
                    } finally {
                        refilling.set(false);
                    }
                });
            } finally {
                if (!submitted) {
                    refilling.set(false);
                }
            }
        }

        void refill() {
            if (isClosed()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now < nextRefillAt) {
                return;
            }
            int target = targetSize(now);
            while (!isClosed() && readyChannels.size() < target) {
                if (!tryReserve(owner.totalWarmChannels, owner.maxTotalWarmChannels)) {
                    break;
                }
                if (!tryReserve(owner.inFlightCreates, owner.maxInFlightCreates)) {
                    owner.releaseWarmChannelSlot();
                    break;
                }
                Channel channel = null;
                try {
                    channel = createWarmChannel();
                } finally {
                    owner.inFlightCreates.updateAndGet(v -> v > 0 ? v - 1 : 0);
                }
                if (channel == null) {
                    owner.releaseWarmChannelSlot();
                    owner.totalCreateFailures.incrementAndGet();
                    int failures = Math.min(createFailures.incrementAndGet(), 10);
                    long delay = Math.min(config.getTcpWarmPoolRefillIntervalMillis() * (1L << failures), 30_000L);
                    nextRefillAt = System.currentTimeMillis() + delay;
                    if (DiagnosticMetrics.isEnabled()) {
                        DiagnosticMetrics.record("socks.tcp.warm.create.backoff.count", 1D, "key=" + key + ",delay=" + delay);
                    }
                    break;
                }
                boolean accepted;
                synchronized (queueLock) {
                    if (queueClosed || isClosed() || targetSize(System.currentTimeMillis()) == 0 || !channel.isActive()) {
                        accepted = false;
                    } else {
                        readyChannels.offerLast(channel);
                        accepted = true;
                    }
                }
                if (!accepted) {
                    owner.releaseWarmChannelSlot();
                    retire(channel, "closed-during-create", false);
                    break;
                }
                createFailures.set(0);
                nextRefillAt = 0L;
                target = targetSize(System.currentTimeMillis());
            }
        }

        private Channel createWarmChannel() {
            final long totalTimeoutMillis = Math.max(config.getConnectTimeoutMillis(), 1000L);
            try {
                return NetObjectPool.awaitAsync(totalTimeoutMillis, new NetObjectPool.AsyncResourceOp<Channel>() {
                    private final java.util.concurrent.atomic.AtomicReference<Channel> channelRef = new java.util.concurrent.atomic.AtomicReference<>();
                    private final AtomicBoolean aborted = new AtomicBoolean();
                    private volatile ChannelFuture connectFuture;
                    private volatile Socks5WarmupHandler warmupHandler;

                    @Override
                    public CompletableFuture<Channel> start(long timeoutMillis) {
                        Socks5WarmupHandler handler = new Socks5WarmupHandler(
                                serverEndpoint.getConnectEndpoint(), serverEndpoint.getUsername(),
                                serverEndpoint.getPassword(), (int) Math.min(Integer.MAX_VALUE, timeoutMillis));
                        handler.setAdaptiveTcp(config.isAdaptiveTcp());
                        handler.setAdaptiveProfile(config.getAdaptiveProfile());
                        handler.setUdpHop(config.isUdpHop());
                        handler.setAdaptiveUdpMtu(config.resolveDailyUdpMtu());
                        handler.setAdaptiveUdpAddress(adaptiveUdpClient);
                        handler.setUpstreamSupport(upstreamSupport);
                        this.warmupHandler = handler;

                        final CompletableFuture<Channel> combined = new CompletableFuture<Channel>() {
                            @Override
                            public boolean cancel(boolean mayInterruptIfRunning) {
                                boolean cancelled = super.cancel(mayInterruptIfRunning);
                                if (cancelled) {
                                    abort();
                                }
                                return cancelled;
                            }
                        };

                        ChannelFuture cf = Sockets.bootstrap(config, serverEndpoint.getConnectEndpoint(), ch -> {
                            channelRef.set(ch);
                            if (aborted.get() || isClosed() || combined.isDone()) {
                                if (ch.isOpen()) {
                                    ch.close();
                                }
                                return;
                            }
                            Sockets.addTcpClientHandler(ch, config, serverEndpoint.getInetEndpoint());
                            SocksConnectionTagRegistry.bindOnActive(ch, key.getTrafficUser());
                            ch.pipeline().addLast(handler);
                        }).connect(serverEndpoint.getConnectEndpoint());
                        this.connectFuture = cf;

                        cf.addListener((io.netty.channel.ChannelFutureListener) f -> {
                            if (!f.isSuccess()) {
                                if (f.channel() != null && f.channel().isOpen()) {
                                    f.channel().close();
                                }
                                combined.completeExceptionally(f.cause());
                            } else if (aborted.get() || isClosed() || combined.isDone()) {
                                if (f.channel() != null && f.channel().isOpen()) {
                                    f.channel().close();
                                }
                            }
                        });
                        handler.readyFuture().whenComplete((ch, err) -> {
                            if (err != null) {
                                if (ch != null && ch.isOpen()) {
                                    ch.close();
                                }
                                combined.completeExceptionally(err);
                                return;
                            }
                            if (aborted.get() || isClosed() || !combined.complete(ch)) {
                                if (ch != null && ch.isOpen()) {
                                    ch.close();
                                }
                            }
                        });
                        if (aborted.get() || isClosed()) {
                            abort();
                        }
                        return combined;
                    }

                    @Override
                    public void abort() {
                        if (aborted.compareAndSet(false, true)) {
                            Socks5WarmupHandler h = warmupHandler;
                            if (h != null) {
                                h.readyFuture().cancel(true);
                            }
                            ChannelFuture cf = connectFuture;
                            if (cf != null) {
                                cf.cancel(false);
                                if (cf.channel() != null && cf.channel().isOpen()) {
                                    cf.channel().close();
                                }
                            }
                            Channel ch = channelRef.get();
                            if (ch != null && ch.isOpen()) {
                                ch.close();
                            }
                        }
                    }
                }, NetObjectPool.channelDestroyer());
            } catch (Throwable e) {
                log.warn("create warm channel fail {}", serverEndpoint, e);
                return null;
            }
        }

        void retire(Channel channel, String reason, boolean countUnused) {
            if (countUnused) {
                unusedExpired.incrementAndGet();
                owner.totalUnusedExpired.incrementAndGet();
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("socks.tcp.warm.unused.expired.count", 1D, "key=" + key + ",reason=" + reason);
                }
            }
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("socks.tcp.warm.retire.count", 1D, "key=" + key + ",reason=" + reason);
            }
            Sockets.closeOnFlushed(channel);
        }

        @Override
        protected void dispose() {
            for (Channel channel : drainReadyChannels(true)) {
                Sockets.closeOnFlushed(channel);
            }
        }
    }

    public static final class UdpLeasePool extends Disposable {
        final UdpLeasePoolKey key;
        final SocksConfig config;
        final AuthenticEndpoint serverEndpoint;
        final long effectiveIdleMillis;
        final NetObjectPool<Socks5UdpLease> delegate;
        final AtomicInteger borrowGate = new AtomicInteger();
        volatile long lastBorrowAtMillis = System.currentTimeMillis();

        UdpLeasePool(UdpLeasePoolKey key, SocksConfig config, AuthenticEndpoint serverEndpoint,
                     long effectiveIdleMillis, org.rx.util.function.Func<Socks5UdpLease> factory) {
            this.key = key;
            this.config = config;
            this.serverEndpoint = serverEndpoint;
            this.effectiveIdleMillis = effectiveIdleMillis;
            int minSize = Math.max(0, config.getUdpLeasePoolMinSize());
            int maxSize = Math.max(Math.max(1, minSize), config.getUdpLeasePoolMaxSize());
            ObjectPool.Config<Socks5UdpLease> poolConfig = ObjectPool.Config
                    .of(minSize, maxSize, factory,
                            lease -> lease != null && !lease.isClosed() && lease.getTcpControl().isActive())
                    .borrowTimeout(config.getConnectTimeoutMillis())
                    .idleTimeout(effectiveIdleMillis)
                    // UDP sessions can be long-lived; never force-close borrowed leases on short leak threshold.
                    .leakDetectionThreshold(0L)
                    .closeObjectOnLeak(false)
                    .destroyHandler(Socks5UdpLease::close)
                    .maintainExecutor(Sockets.scheduler())
                    .name("socks-udp:" + key)
                    .releaseObserver(this::onLeaseReleased);
            this.delegate = new NetObjectPool<>(poolConfig);
        }

        UdpLeasePool(UdpLeasePoolKey key, SocksConfig config, AuthenticEndpoint serverEndpoint,
                     long effectiveIdleMillis, NetObjectPool<Socks5UdpLease> delegate) {
            this.key = key;
            this.config = config;
            this.serverEndpoint = serverEndpoint;
            this.effectiveIdleMillis = effectiveIdleMillis;
            this.delegate = delegate;
        }

        void onLeaseReleased(Boolean discarded) {
            if (Boolean.TRUE.equals(discarded)) {
                DiagnosticMetrics.record("socks.udp.lease.pool.recycle.count", 1D, "result=discard");
                recordState("discard");
            } else {
                DiagnosticMetrics.record("socks.udp.lease.pool.recycle.count", 1D, "result=success");
                recordState("recycle");
            }
        }

        boolean isClosing() {
            return isClosed() || borrowGate.get() < 0;
        }

        private boolean tryEnterBorrow() {
            while (true) {
                int cur = borrowGate.get();
                if (cur < 0 || isClosed()) {
                    return false;
                }
                if (borrowGate.compareAndSet(cur, cur + 1)) {
                    return true;
                }
            }
        }

        private void exitBorrow() {
            borrowGate.decrementAndGet();
        }

        boolean tryMarkClosingIfIdle() {
            if (delegate.borrowedSize() > 0) {
                return false;
            }
            if (!borrowGate.compareAndSet(0, Integer.MIN_VALUE)) {
                return false;
            }
            if (delegate.borrowedSize() > 0) {
                borrowGate.compareAndSet(Integer.MIN_VALUE, 0);
                return false;
            }
            return true;
        }

        boolean isIdleExpired(long nowMillis) {
            long idleWindow = Math.max(1000L, effectiveIdleMillis);
            return borrowGate.get() == 0 && delegate.borrowedSize() == 0
                    && nowMillis - lastBorrowAtMillis >= idleWindow;
        }

        public ObjectPool.Lease<Socks5UdpLease> borrowLease() {
            if (!tryEnterBorrow()) {
                return null;
            }
            lastBorrowAtMillis = System.currentTimeMillis();
            try {
                ObjectPool.Lease<Socks5UdpLease> poolLease = delegate.borrowLease();
                DiagnosticMetrics.record("socks.udp.lease.pool.borrow.count", 1D, "result=hit");
                recordState("borrow-hit");
                return poolLease;
            } catch (TimeoutException e) {
                DiagnosticMetrics.record("socks.udp.lease.pool.borrow.count", 1D, "result=miss");
                recordState("borrow-miss");
                return null;
            } finally {
                exitBorrow();
            }
        }

        public int size() {
            return delegate.size();
        }

        public int idleSize() {
            return delegate.idleSize();
        }

        public int borrowedSize() {
            return delegate.borrowedSize();
        }

        void recordState(String action) {
            DiagnosticMetrics.record("socks.udp.lease.pool.idle.count", delegate.idleSize(),
                    "action=" + action);
            DiagnosticMetrics.record("socks.udp.lease.pool.borrowed.count", delegate.borrowedSize(),
                    "action=" + action);
        }

        @Override
        protected void dispose() {
            borrowGate.set(Integer.MIN_VALUE);
            delegate.close();
        }
    }

    private final ConcurrentMap<TcpWarmPoolKey, TcpWarmPool> tcpPools = new ConcurrentHashMap<>();
    private final ConcurrentMap<UdpLeasePoolKey, UdpLeasePool> udpPools = new ConcurrentHashMap<>();
    private final ConcurrentMap<UdpLeasePoolKey, AtomicInteger> udpRpcFailures = new ConcurrentHashMap<>();
    private final Cache<UdpLeasePoolKey, Boolean> breakerCache = new MemoryCache<>();
    private final AtomicInteger totalWarmChannels = new AtomicInteger();
    private final AtomicInteger inFlightCreates = new AtomicInteger();
    private final AtomicLong totalHits = new AtomicLong();
    private final AtomicLong totalMisses = new AtomicLong();
    private final AtomicLong totalUnusedExpired = new AtomicLong();
    private final AtomicLong totalCreateFailures = new AtomicLong();
    private final Object schedulerLock = new Object();
    private final Object tcpRegistryLock = new Object();
    private final Object udpRegistryLock = new Object();
    private volatile ScheduledFuture<?> sharedMaintenanceTask;
    volatile int maxTcpPools = DEFAULT_MAX_TCP_POOLS;
    volatile int maxUdpPools = DEFAULT_MAX_UDP_POOLS;
    volatile int maxTotalWarmChannels = DEFAULT_MAX_TOTAL_WARM_CHANNELS;
    volatile int maxInFlightCreates = DEFAULT_MAX_IN_FLIGHT_CREATES;

    private Socks5UpstreamPoolManager() {
    }

    public int udpPoolCount() {
        return udpPools.size();
    }

    void releaseWarmChannelSlot() {
        totalWarmChannels.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    public TcpWarmPoolStats tcpWarmPoolStats() {
        ScheduledFuture<?> task = sharedMaintenanceTask;
        return new TcpWarmPoolStats(
                tcpPools.size(),
                totalWarmChannels.get(),
                inFlightCreates.get(),
                totalHits.get(),
                totalMisses.get(),
                totalUnusedExpired.get(),
                totalCreateFailures.get(),
                task != null && !task.isCancelled());
    }

    public Channel borrowWarmChannel(SocksTcpUpstream upstream) {
        SocksConfig config = (SocksConfig) upstream.getConfig();
        if (config == null || !config.isTcpWarmPoolEnabled()) {
            return null;
        }
        TcpWarmPoolKey key = upstream.warmPoolKey();
        TcpWarmPool pool = tcpPools.get(key);
        if (pool == null || pool.isClosed()) {
            java.util.List<TcpWarmPool> evicted = null;
            synchronized (tcpRegistryLock) {
                pool = tcpPools.get(key);
                if (pool != null && pool.isClosed()) {
                    tcpPools.remove(key, pool);
                    pool = null;
                }
                if (pool == null) {
                    evicted = evictTcpPoolsLocked();
                    pool = new TcpWarmPool(
                            this, key, config, upstream.getServerEndpoint(),
                            upstream.getAdaptiveUdpClient(), upstream.getUpstreamSupport());
                    tcpPools.put(key, pool);
                }
            }
            if (evicted != null) {
                for (TcpWarmPool old : evicted) {
                    old.close();
                }
            }
            ensureSharedMaintenanceStarted(config.getTcpWarmPoolRefillIntervalMillis());
        }
        return pool.borrow();
    }

    private java.util.List<TcpWarmPool> evictTcpPoolsLocked() {
        int cap = Math.max(1, maxTcpPools);
        if (tcpPools.size() < cap) {
            return null;
        }
        java.util.List<TcpWarmPool> evicted = new java.util.ArrayList<>();
        while (tcpPools.size() >= cap) {
            TcpWarmPoolKey oldestKey = null;
            TcpWarmPool oldestPool = null;
            long oldestBorrow = Long.MAX_VALUE;
            for (Map.Entry<TcpWarmPoolKey, TcpWarmPool> entry : tcpPools.entrySet()) {
                long ts = entry.getValue().lastBorrowAtMillis;
                if (ts < oldestBorrow) {
                    oldestBorrow = ts;
                    oldestKey = entry.getKey();
                    oldestPool = entry.getValue();
                }
            }
            if (oldestKey == null || !tcpPools.remove(oldestKey, oldestPool)) {
                break;
            }
            evicted.add(oldestPool);
        }
        return evicted;
    }

    private void ensureSharedMaintenanceStarted(int hintIntervalMillis) {
        if (sharedMaintenanceTask != null && !sharedMaintenanceTask.isCancelled()) {
            return;
        }
        synchronized (schedulerLock) {
            if (sharedMaintenanceTask != null && !sharedMaintenanceTask.isCancelled()) {
                return;
            }
            long period = Math.max(500L, Math.min(5000L, hintIntervalMillis > 0 ? hintIntervalMillis : 1000L));
            sharedMaintenanceTask = Sockets.schedulePeriod(this::maintainPools, period);
        }
    }

    private void stopSharedMaintenanceIfEmpty() {
        if (!tcpPools.isEmpty() || !udpPools.isEmpty()) {
            return;
        }
        synchronized (schedulerLock) {
            if (tcpPools.isEmpty() && udpPools.isEmpty() && sharedMaintenanceTask != null) {
                sharedMaintenanceTask.cancel(false);
                sharedMaintenanceTask = null;
            }
        }
    }

    void maintainPools() {
        maintainTcpPools();
        maintainUdpPools();
        if (tcpPools.isEmpty() && udpPools.isEmpty()) {
            stopSharedMaintenanceIfEmpty();
        }
    }

    void maintainTcpPools() {
        if (tcpPools.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<TcpWarmPoolKey, TcpWarmPool> entry : tcpPools.entrySet()) {
            TcpWarmPool pool = entry.getValue();
            pool.maintain(now);
            if (pool.isIdleExpired(now) && tcpPools.remove(entry.getKey(), pool)) {
                pool.close();
            }
        }
    }

    void maintainUdpPools() {
        if (udpPools.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        java.util.List<UdpLeasePool> evicted = null;
        for (Map.Entry<UdpLeasePoolKey, UdpLeasePool> entry : udpPools.entrySet()) {
            UdpLeasePool pool = entry.getValue();
            if (pool.isIdleExpired(now) && pool.tryMarkClosingIfIdle()) {
                if (udpPools.remove(entry.getKey(), pool)) {
                    if (evicted == null) {
                        evicted = new java.util.ArrayList<>();
                    }
                    evicted.add(pool);
                } else {
                    pool.borrowGate.compareAndSet(Integer.MIN_VALUE, 0);
                }
            }
        }
        if (evicted != null) {
            for (UdpLeasePool pool : evicted) {
                udpRpcFailures.remove(pool.key);
                pool.close();
            }
        }
    }

    private java.util.List<UdpLeasePool> evictUdpPoolsLocked() {
        int cap = Math.max(1, maxUdpPools);
        if (udpPools.size() < cap) {
            return null;
        }
        java.util.List<UdpLeasePool> evicted = new java.util.ArrayList<>();
        while (udpPools.size() >= cap) {
            UdpLeasePoolKey oldestKey = null;
            UdpLeasePool oldestPool = null;
            long oldestBorrow = Long.MAX_VALUE;
            for (Map.Entry<UdpLeasePoolKey, UdpLeasePool> entry : udpPools.entrySet()) {
                UdpLeasePool candidate = entry.getValue();
                if (candidate.delegate.borrowedSize() > 0 || candidate.borrowGate.get() != 0) {
                    continue;
                }
                long ts = candidate.lastBorrowAtMillis;
                if (ts < oldestBorrow) {
                    oldestBorrow = ts;
                    oldestKey = entry.getKey();
                    oldestPool = candidate;
                }
            }
            if (oldestKey == null || oldestPool == null) {
                // All existing pools have active borrows; never forcibly kill active UDP sessions for key cap.
                break;
            }
            if (oldestPool.tryMarkClosingIfIdle()) {
                if (udpPools.remove(oldestKey, oldestPool)) {
                    evicted.add(oldestPool);
                } else {
                    oldestPool.borrowGate.compareAndSet(Integer.MIN_VALUE, 0);
                    break;
                }
            } else {
                break;
            }
        }
        return evicted;
    }

    private static boolean tryReserve(AtomicInteger counter, int limit) {
        while (true) {
            int cur = counter.get();
            if (cur >= limit) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    public UdpLeasePool udpPool(SocksUdpUpstream upstream) {
        SocksConfig config = (SocksConfig) upstream.getConfig();
        if (config == null || !config.isUdpLeasePoolEnabled()) {
            return null;
        }
        long idleHint = upstream.resolveRelayIdleHintMillis();
        if (idleHint > 0 && idleHint < 1000L) {
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("socks.udp.lease.disabled.count", 1D, "reason=remote-idle");
            }
            return null;
        }
        long effectiveIdle = idleHint > 0 ? Math.min(config.getUdpLeasePoolMaxIdleMillis(), idleHint) : config.getUdpLeasePoolMaxIdleMillis();
        UdpLeasePoolKey key = upstream.poolKey();
        UdpLeasePool existing = udpPools.get(key);
        if (existing != null && !existing.isClosing()) {
            return existing;
        }

        final long defaultTimeout = Math.max(config.getConnectTimeoutMillis(), 1000L);
        final AuthenticEndpoint serverEp = upstream.getServerEndpoint();
        java.util.List<UdpLeasePool> evicted = null;
        UdpLeasePool pool;
        synchronized (udpRegistryLock) {
            pool = udpPools.get(key);
            if (pool != null && pool.isClosing()) {
                udpPools.remove(key, pool);
                pool = null;
            }
            if (pool == null) {
                evicted = evictUdpPoolsLocked();
                org.rx.util.function.Func<Socks5UdpLease> factory = NetObjectPool.asyncFactory(
                        defaultTimeout,
                        () -> new NetObjectPool.AsyncResourceOp<Socks5UdpLease>() {
                            private volatile CompletableFuture<Socks5UdpLease> inFlight;

                            @Override
                            public CompletableFuture<Socks5UdpLease> start(long timeoutMillis) {
                                Socks5Client client = new Socks5Client(serverEp, config);
                                CompletableFuture<Socks5UdpLease> f = client.udpAssociateLeaseAsync(timeoutMillis);
                                this.inFlight = f;
                                return f;
                            }

                            @Override
                            public void abort() {
                                CompletableFuture<Socks5UdpLease> f = this.inFlight;
                                if (f != null) {
                                    f.cancel(true);
                                }
                            }
                        },
                        Socks5UdpLease::close);
                pool = new UdpLeasePool(key, config, serverEp, effectiveIdle, factory);
                udpPools.put(key, pool);
            }
        }
        if (evicted != null) {
            for (UdpLeasePool old : evicted) {
                udpRpcFailures.remove(old.key);
                old.close();
            }
        }
        ensureSharedMaintenanceStarted(1000);
        return pool;
    }

    public boolean isUdpBreakerOpen(UdpLeasePoolKey key) {
        return breakerCache.containsKey(key);
    }

    public void onUdpRpcSuccess(UdpLeasePoolKey key) {
        udpRpcFailures.remove(key);
        breakerCache.remove(key);
    }

    public void onUdpRpcFailure(UdpLeasePoolKey key, SocksConfig config, String phase, Throwable cause) {
        AtomicInteger failures = udpRpcFailures.computeIfAbsent(key, k -> new AtomicInteger());
        int count = failures.incrementAndGet();
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("socks.udp.lease.rpc.fail.count", 1D, "phase=" + phase);
        }
        if (count >= config.getUdpLeaseRpcBreakerThreshold()) {
            breakerCache.put(key, Boolean.TRUE,
                    CachePolicy.absolute(config.getUdpLeaseRpcBreakerOpenSeconds()));
            failures.set(0);
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("socks.udp.lease.breaker.open.count", 1D, "action=open");
            }
        }
        if (cause != null) {
            log.warn("udp lease rpc {} fail {}", phase, key, cause);
        }
    }

    public void closeEndpoint(AuthenticEndpoint endpoint) {
        for (Map.Entry<TcpWarmPoolKey, TcpWarmPool> entry : tcpPools.entrySet()) {
            if (entry.getKey().isSameEndpoint(endpoint) && tcpPools.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close();
            }
        }
        for (Map.Entry<UdpLeasePoolKey, UdpLeasePool> entry : udpPools.entrySet()) {
            if (entry.getKey().isSameEndpoint(endpoint) && udpPools.remove(entry.getKey(), entry.getValue())) {
                udpRpcFailures.remove(entry.getKey());
                entry.getValue().close();
            }
        }
        stopSharedMaintenanceIfEmpty();
    }

    @Override
    protected void dispose() {
        closeAll();
    }

    public void closeAll() {
        for (TcpWarmPool pool : tcpPools.values()) {
            pool.close();
        }
        tcpPools.clear();
        for (UdpLeasePool pool : udpPools.values()) {
            pool.close();
        }
        udpPools.clear();
        udpRpcFailures.clear();
        stopSharedMaintenanceIfEmpty();
    }
}
