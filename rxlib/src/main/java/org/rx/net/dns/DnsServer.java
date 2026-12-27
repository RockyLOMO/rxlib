package org.rx.net.dns;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.handler.codec.dns.*;
import io.netty.util.AttributeKey;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Cache;
import org.rx.core.RxConfig;
import org.rx.core.Tasks;
import org.rx.core.cache.H2StoreCache;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.Sockets;

import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
public class DnsServer extends DnsResolverSupport {
    public static final int DEFAULT_NEGATIVE_TTL = 5;

    static final AttributeKey<DnsServer> ATTR_SVR = AttributeKey.valueOf("svr");
    static final AttributeKey<DnsClient> ATTR_UPSTREAM = AttributeKey.valueOf("upstream");
    static final AttributeKey<InetSocketAddress> ATTR_UDP_SENDER = AttributeKey.valueOf("dnsUdpSender");
    final ServerBootstrap serverBootstrap;
    final DnsClient upstreamClient;
    final List<Channel> tcpChannels;
    final List<Channel> udpChannels;
    @Getter
    volatile DnsDoHConfig dohConfig = new DnsDoHConfig();
    volatile DnsQueryHandler queryHandler;

    @FunctionalInterface
    public interface WireFetcher {
        byte[] fetch() throws Exception;
    }

    public DnsServer(int port) {
        this(port, null);
    }

    //AES or TLS mainly for TCP
    public DnsServer(int port, Collection<InetSocketAddress> nameServerList) {
        this(port, nameServerList, DnsClient.localSystemFallback(), true);
    }

    public DnsServer(int port, Collection<InetSocketAddress> nameServerList, boolean localSystemFallback) {
        this(port, nameServerList, localSystemFallback, false);
    }

    private DnsServer(int port, Collection<InetSocketAddress> nameServerList, boolean localSystemFallback,
                      boolean fallbackToDirectNameServers) {
        responseCache = newResponseCache();
        boolean upstreamLocalSystemFallback = localSystemFallback;
        if (nameServerList == null || nameServerList.isEmpty()) {
            if (fallbackToDirectNameServers) {
                nameServerList = DnsClient.directNameServers();
                if (nameServerList.isEmpty()) {
                    upstreamLocalSystemFallback = true;
                }
            } else {
                nameServerList = java.util.Collections.emptyList();
            }
        }

        upstreamClient = new DnsClient(nameServerList, upstreamLocalSystemFallback);
        serverBootstrap = Sockets.serverBootstrap(channel -> channel.pipeline().addLast(new DnsTcpPortMuxHandler(this)))
                .attr(ATTR_SVR, this).attr(ATTR_UPSTREAM, upstreamClient);
        InetSocketAddress bindAddress = Sockets.newAnyEndpoint(port);
        tcpChannels = Sockets.bindChannels(serverBootstrap, bindAddress, null);

        io.netty.bootstrap.Bootstrap udpBootstrap = Sockets.udpBootstrap(null, channel -> channel.pipeline().addLast(
                        DnsDatagramSourceHandler.DEFAULT, new DatagramDnsQueryDecoder(), new DatagramDnsResponseEncoder(), DnsHandler.DEFAULT))
                .attr(ATTR_SVR, this).attr(ATTR_UPSTREAM, upstreamClient);
        udpChannels = Sockets.bindChannels(udpBootstrap, bindAddress, null);
        syncBackgroundRefreshTimer();
    }

    /**
     * Installs an instance-local {@link RxConfig.DnsCacheConfig} override (never mutating {@link RxConfig#INSTANCE}),
     * rebuilds {@code responseCache}, and starts/stops the single 1000ms periodic hot-L1 background refresher (D1/D5).
     */
    public synchronized void setCacheConfig(RxConfig.DnsCacheConfig cacheConfig) {
        checkNotClosed();
        applyCacheConfigOverride(cacheConfig);
        syncBackgroundRefreshTimer();
    }

    private void syncBackgroundRefreshTimer() {
        stopBackgroundRefreshTimer();
        RxConfig.DnsCacheConfig cfg = effectiveCacheConfig();
        if (responseCache != null && (cfg.isPrefetch() || cfg.isServeExpired())) {
            backgroundRefreshTimer = Tasks.schedulePeriod(
                    () -> runBackgroundRefreshTick(System.currentTimeMillis()),
                    cfg.getBackgroundRefreshPeriodMillis());
        }
    }

    /**
     * Unified DNS Core cache + foreground single-flight + stale-while-revalidate entry point for wire-returning
     * adapters (such as {@code RssDnsInterceptor}) so all DNS paths share ONE cache, ONE single-flight table,
     * ONE negative-TTL cap, and ONE 1000ms hot-L1 background refresher (D1–D7).
     */
    public byte[] resolveCachedWire(String cacheKey, DefaultDnsQuery query, boolean isTcp,
                                    Object refreshContext, WireFetcher fetcher) throws Exception {
        Cache<String, DnsResponseCacheEntry> cache = responseCache;
        if (cache == null || cacheKey == null || query == null) {
            return fetcher.fetch();
        }
        RxConfig.DnsCacheConfig cfg = effectiveCacheConfig();
        DefaultDnsQuestion question = query.recordAt(DnsSection.QUESTION);
        if (question == null) {
            return fetcher.fetch();
        }
        String domain = DnsResolveCore.normalizeDomain(question.name());
        int qType = question.type().intValue();
        int qClass = question.dnsClass();
        long now = System.currentTimeMillis();

        long lookup = DiagnosticMetrics.startNanos();
        DnsResponseCacheEntry cached = getCachedEntryFast(cache, cacheKey, domain);
        boolean freshHit = cached != null && cached.isFresh(now);
        DiagnosticMetrics.recordElapsedMillis("rx.dns.cache.lookup.ms", lookup, freshHit ? "result=hit" : "result=miss");
        if (freshHit) {
            cached.recordForegroundAccess(now);
            responseCacheFreshHits.incrementAndGet();
            if (cached.shouldPrefetch(cfg, now)) {
                triggerAsyncWireRefresh(cacheKey, domain, qType, qClass, refreshContext, cached);
            }
            return encodeCachedEntry(cached, query, isTcp, false, cached.staleReplyTtl(cfg, now), now);
        }

        boolean staleUsable = cached != null && cached.isServeExpiredAllowed(cfg, now);
        if (staleUsable) {
            cached.recordForegroundAccess(now);
        }
        if (staleUsable && cfg.getServeExpiredClientTimeoutMillis() == 0) {
            responseCacheStaleHits.incrementAndGet();
            triggerAsyncWireRefresh(cacheKey, domain, qType, qClass, refreshContext, cached);
            return encodeCachedEntry(cached, query, isTcp, true, cached.staleReplyTtl(cfg, now), now);
        }

        responseCacheMisses.incrementAndGet();

        // Foreground single-flight coalescing (D4): avoid upstream storms while enforcing per-client timeout!
        CompletableFuture<byte[]> created = new CompletableFuture<>();
        CompletableFuture<byte[]> inFlight = foregroundWireInFlight.putIfAbsent(cacheKey, created);
        if (inFlight == null) {
            if (staleUsable && cfg.getServeExpiredClientTimeoutMillis() > 0) {
                // Run upstream fetch asynchronously so this caller enforces serveExpiredClientTimeoutMillis cleanly!
                final CompletableFuture<byte[]> ownerFuture = created;
                final DnsResponseCacheEntry staleEntry = cached;
                boolean submitted = Sockets.scheduler().tryExecute(() ->
                        executeForegroundFetchAndCache(cacheKey, query.id(), domain, qType, qClass, isTcp,
                                refreshContext, staleEntry, cfg, fetcher, ownerFuture));
                if (!submitted) {
                    foregroundWireInFlight.remove(cacheKey, ownerFuture);
                    ownerFuture.complete(null);
                    responseCacheStaleHits.incrementAndGet();
                    responseCacheUpstreamFailServedExpired.incrementAndGet();
                    return encodeCachedEntry(staleEntry, query, isTcp, true, staleEntry.staleReplyTtl(cfg, now), now);
                }
                return awaitInFlightOrServeStale(ownerFuture, staleEntry, query, isTcp, cfg);
            }
            // No usable stale entry: execute directly on caller thread (never submits blocking task to same pool -> zero deadlock!).
            byte[] fresh = executeForegroundFetchAndCache(cacheKey, query.id(), domain, qType, qClass, isTcp,
                    refreshContext, null, cfg, fetcher, created);
            return fresh != null ? stampWireId(fresh, query.id()) : null;
        }

        // Coalesced waiter joining an existing in-flight foreground fetch
        long joined = DiagnosticMetrics.startNanos();
        try {
            if (staleUsable && cfg.getServeExpiredClientTimeoutMillis() > 0) {
                return awaitInFlightOrServeStale(inFlight, cached, query, isTcp, cfg);
            }
            long waitMs = Math.max(5000L, cfg.getServeExpiredClientTimeoutMillis() > 0
                    ? cfg.getServeExpiredClientTimeoutMillis() * 2L : 5000L);
            byte[] shared = inFlight.get(waitMs, TimeUnit.MILLISECONDS);
            return shared != null ? stampWireId(shared, query.id()) : null;
        } catch (TimeoutException te) {
            if (staleUsable) {
                long t = System.currentTimeMillis();
                responseCacheStaleHits.incrementAndGet();
                responseCacheUpstreamFailServedExpired.incrementAndGet();
                return encodeCachedEntry(cached, query, isTcp, true, cached.staleReplyTtl(cfg, t), t);
            }
            return null;
        } finally {
            DiagnosticMetrics.recordElapsedMillis("rx.dns.flight.ms", joined, "role=waiter");
        }
    }

    private byte[] awaitInFlightOrServeStale(CompletableFuture<byte[]> inFlight,
                                             DnsResponseCacheEntry staleEntry,
                                             DefaultDnsQuery query, boolean isTcp,
                                             RxConfig.DnsCacheConfig cfg) {
        try {
            byte[] fresh = inFlight.get(cfg.getServeExpiredClientTimeoutMillis(), TimeUnit.MILLISECONDS);
            if (fresh != null && fresh.length >= 12) {
                int rcode = fresh[3] & 0x0F;
                if (rcode != DnsResponseCode.SERVFAIL.intValue() && rcode != DnsResponseCode.REFUSED.intValue()) {
                    return stampWireId(fresh, query.id());
                }
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        responseCacheStaleHits.incrementAndGet();
        responseCacheUpstreamFailServedExpired.incrementAndGet();
        return encodeCachedEntry(staleEntry, query, isTcp, true, staleEntry.staleReplyTtl(cfg, now), now);
    }

    private byte[] executeForegroundFetchAndCache(String cacheKey, int queryId, String domain, int qType, int qClass,
                                                  boolean isTcp, Object refreshContext, DnsResponseCacheEntry previous,
                                                  RxConfig.DnsCacheConfig cfg, WireFetcher fetcher,
                                                  CompletableFuture<byte[]> future) {
        byte[] result = null;
        long started = DiagnosticMetrics.startNanos();
        try {
            result = fetcher.fetch();
            if (result != null && result.length >= 12) {
                cacheRawWireResponse(cacheKey, domain, qType, qClass, isTcp, result, refreshContext, previous, cfg, false);
            }
            future.complete(result);
            return result;
        } catch (Throwable err) {
            future.complete(null);
            return null;
        } finally {
            foregroundWireInFlight.remove(cacheKey, future);
            DiagnosticMetrics.recordElapsedMillis("rx.dns.flight.ms", started, "role=leader");
        }
    }

    private void triggerAsyncWireRefresh(String cacheKey, String domain, int qType, int qClass,
                                         Object refreshContext, DnsResponseCacheEntry previous) {
        BackgroundWireRefresher refresher = this.backgroundWireRefresher;
        if (refresher == null || !refresher.isValid(refreshContext)) {
            return;
        }
        if (foregroundWireInFlight.containsKey(cacheKey) || responseRefreshPromises.containsKey(cacheKey)) {
            return;
        }
        io.netty.util.concurrent.Promise<DnsResponseCacheEntry> promise =
                new io.netty.util.concurrent.DefaultPromise<>(upstreamClient.executor);
        if (responseRefreshPromises.putIfAbsent(cacheKey, promise) != null) {
            return;
        }
        responseCachePrefetchStarted.incrementAndGet();
        if (!Sockets.scheduler().tryExecute(() -> {
            try {
                runWireRefreshInternal(cacheKey, domain, qType, qClass, refreshContext, previous, refresher, promise,
                        System.currentTimeMillis(), false);
            } finally {
                responseRefreshPromises.remove(cacheKey, promise);
            }
        })) {
            responseRefreshPromises.remove(cacheKey, promise);
            promise.trySuccess(null);
        }
    }

    private void runWireRefreshInternal(String cacheKey, String domain, int qType, int qClass,
                                        Object refreshContext, DnsResponseCacheEntry previous,
                                        BackgroundWireRefresher refresher,
                                        io.netty.util.concurrent.Promise<DnsResponseCacheEntry> promise,
                                        long tickNowMillis, boolean releaseBgInFlight) {
        RxConfig.DnsCacheConfig cfg = effectiveCacheConfig();
        try {
            if (!refresher.isValid(refreshContext)) {
                if (releaseBgInFlight) {
                    backgroundRefreshInFlight.set(false);
                }
                if (promise != null) {
                    promise.trySuccess(null);
                }
                return;
            }
            byte[] wire = refresher.refresh(domain, qType, qClass, refreshContext);
            if (wire == null || wire.length < 12 || !refresher.isValid(refreshContext)) {
                if (previous != null) {
                    previous.markRefreshFailed(tickNowMillis, cfg.getBackgroundFailureCooldownMillis());
                }
                if (releaseBgInFlight) {
                    backgroundRefreshInFlight.set(false);
                }
                responseCachePrefetchFailure.incrementAndGet();
                if (promise != null) {
                    promise.trySuccess(null);
                }
                return;
            }
            DnsResponseCacheEntry updated = cacheRawWireResponse(
                    cacheKey, domain, qType, qClass, false, wire, refreshContext, previous, cfg, true);
            if (releaseBgInFlight) {
                backgroundRefreshInFlight.set(false);
            }
            if (updated != null) {
                responseCachePrefetchSuccess.incrementAndGet();
                responseCacheBgRefreshSuccess.incrementAndGet();
            } else {
                if (previous != null) {
                    previous.markRefreshFailed(tickNowMillis, cfg.getBackgroundFailureCooldownMillis());
                }
                responseCachePrefetchFailure.incrementAndGet();
            }
            if (promise != null) {
                promise.trySuccess(updated);
            }
        } catch (Throwable err) {
            if (previous != null) {
                previous.markRefreshFailed(tickNowMillis, cfg.getBackgroundFailureCooldownMillis());
            }
            if (releaseBgInFlight) {
                backgroundRefreshInFlight.set(false);
            }
            responseCachePrefetchFailure.incrementAndGet();
            if (promise != null) {
                promise.tryFailure(err);
            }
            log.debug("dns background wire refresh failed domain={} type={}: {}", domain, qType, err.toString());
        } finally {
            if (releaseBgInFlight) {
                backgroundRefreshInFlight.set(false);
            }
        }
    }

    /**
     * Single 1000ms periodic hot-L1 background refresh tick (D5):
     * <ul>
     *   <li>Strictly max 1 in-flight background refresh ({@link #backgroundRefreshInFlight}); skips immediately if busy.</li>
     *   <li>Scans ONLY resident L1 memory entries ({@link #forEachResponseCacheInMemory}) — ZERO H2 DB IO!</li>
     *   <li>Selects at most 1 eligible hot positive entry (hit in foreground within 30min, {@code accessCount >= 2},
     *       at {@code <= 10%} remaining TTL or within stale retain window, outside 30s failure cooldown).</li>
     *   <li>Validates context before querying AND before writing back; preserves hot metadata without promoting cold entries.</li>
     * </ul>
     */
    void runBackgroundRefreshTick(long nowMillis) {
        if (isClosed() || responseCache == null) {
            return;
        }
        RxConfig.DnsCacheConfig cfg = effectiveCacheConfig();
        if (!cfg.isPrefetch() && !cfg.isServeExpired()) {
            return;
        }
        if (!backgroundRefreshInFlight.compareAndSet(false, true)) {
            responseCacheBgRefreshSkippedBusy.incrementAndGet();
            return;
        }
        boolean dispatched = false;
        try {
            final AtomicReference<String> bestKey = new AtomicReference<>();
            final AtomicReference<DnsResponseCacheEntry> bestEntry = new AtomicReference<>();
            final long[] bestExpire = {Long.MAX_VALUE};
            final BackgroundWireRefresher refresher = this.backgroundWireRefresher;

            forEachResponseCacheInMemory((key, entry) -> {
                if (entry == null || !entry.isHotEligibleForBackgroundRefresh(cfg, nowMillis)) {
                    return;
                }
                if (foregroundWireInFlight.containsKey(key) || foregroundUpstreamInFlight.containsKey(key)
                        || responseRefreshPromises.containsKey(key)) {
                    return;
                }
                if (entry.refreshContext != null && (refresher == null || !refresher.isValid(entry.refreshContext))) {
                    return;
                }
                long exp = entry.freshExpireMillis();
                if (exp < bestExpire[0]) {
                    bestExpire[0] = exp;
                    bestKey.set(key);
                    bestEntry.set(entry);
                }
            });

            String chosenKey = bestKey.get();
            DnsResponseCacheEntry chosen = bestEntry.get();
            if (chosenKey == null || chosen == null) {
                return;
            }
            responseCacheBgRefreshStarted.incrementAndGet();

            if (chosen.refreshContext != null || (refresher != null && queryHandler != null)) {
                final BackgroundWireRefresher activeRefresher = refresher;
                if (activeRefresher == null) {
                    return;
                }
                dispatched = Sockets.scheduler().tryExecute(() -> {
                    try {
                        runWireRefreshInternal(chosenKey, chosen.queryDomain, chosen.queryType, chosen.queryClass,
                                chosen.refreshContext, chosen, activeRefresher, null, nowMillis, true);
                    } finally {
                        backgroundRefreshInFlight.set(false);
                    }
                });
            } else {
                // Standard DnsServer upstream refresh
                DefaultDnsQuestion q = new DefaultDnsQuestion(chosen.queryDomain,
                        DnsRecordType.valueOf(chosen.queryType), chosen.queryClass);
                io.netty.util.concurrent.Promise<DnsResponseCacheEntry> p =
                        new io.netty.util.concurrent.DefaultPromise<>(upstreamClient.executor);
                if (responseRefreshPromises.putIfAbsent(chosenKey, p) != null) {
                    return;
                }
                dispatched = true;
                responseCachePrefetchStarted.incrementAndGet();
                upstreamClient.query(q).addListener(f -> {
                    try {
                        @SuppressWarnings("unchecked")
                        io.netty.channel.AddressedEnvelope<DnsResponse, InetSocketAddress> env =
                                (io.netty.channel.AddressedEnvelope<DnsResponse, InetSocketAddress>) f.getNow();
                        if (!f.isSuccess()) {
                            responseCachePrefetchFailure.incrementAndGet();
                            chosen.markRefreshFailed(System.currentTimeMillis(), cfg.getBackgroundFailureCooldownMillis());
                            p.tryFailure(f.cause());
                            if (env != null) {
                                env.release();
                            }
                            return;
                        }
                        try {
                            DnsResponseCacheEntry updated = DnsResolveCore.cacheUpstreamResponse(
                                    this, chosenKey, env.content(), cfg,
                                    chosen.queryDomain, chosen.queryType, chosen.queryClass, null, chosen, true);
                            if (updated != null) {
                                responseCachePrefetchSuccess.incrementAndGet();
                                responseCacheBgRefreshSuccess.incrementAndGet();
                            } else {
                                responseCachePrefetchFailure.incrementAndGet();
                                chosen.markRefreshFailed(System.currentTimeMillis(), cfg.getBackgroundFailureCooldownMillis());
                            }
                            p.trySuccess(updated);
                        } finally {
                            env.release();
                        }
                    } catch (Throwable e) {
                        responseCachePrefetchFailure.incrementAndGet();
                        chosen.markRefreshFailed(System.currentTimeMillis(), cfg.getBackgroundFailureCooldownMillis());
                        p.tryFailure(e);
                    } finally {
                        responseRefreshPromises.remove(chosenKey, p);
                        backgroundRefreshInFlight.set(false);
                    }
                });
            }
        } finally {
            if (!dispatched) {
                backgroundRefreshInFlight.set(false);
            }
        }
    }

    /** Deterministic test trigger for the single 1000ms hot-L1 background refresh cycle. */
    public void runBackgroundRefreshTickForTest(long nowMillis) {
        runBackgroundRefreshTick(nowMillis);
    }

    public long getResponseCacheFreshHits() {
        return responseCacheFreshHits.get();
    }

    public long getResponseCacheStaleHits() {
        return responseCacheStaleHits.get();
    }

    public long getResponseCacheMisses() {
        return responseCacheMisses.get();
    }

    public long getResponseCacheBgRefreshStarted() {
        return responseCacheBgRefreshStarted.get();
    }

    public long getResponseCacheBgRefreshSuccess() {
        return responseCacheBgRefreshSuccess.get();
    }

    public long getResponseCacheBgRefreshSkippedBusy() {
        return responseCacheBgRefreshSkippedBusy.get();
    }

    private DnsResponseCacheEntry getCachedEntryFast(Cache<String, DnsResponseCacheEntry> cache,
                                                     String cacheKey, String domain) {
        if (cache instanceof H2StoreCache) {
            DnsResponseCacheEntry hit = ((H2StoreCache<String, DnsResponseCacheEntry>) cache).getIfInMemory(cacheKey);
            if (hit != null) {
                return hit;
            }
        }
        return DnsResolveCore.getCachedResponse(this, cacheKey, domain);
    }

    private DnsResponseCacheEntry cacheRawWireResponse(String cacheKey, String domain, int qType, int qClass,
                                                       boolean isTcp, byte[] wire, Object refreshContext,
                                                       DnsResponseCacheEntry previous, RxConfig.DnsCacheConfig cfg,
                                                       boolean backgroundWrite) {
        if (wire == null || wire.length < 12) {
            return null;
        }
        int wireId = ((wire[0] & 0xFF) << 8) | (wire[1] & 0xFF);
        DefaultDnsQuery synthetic = new DefaultDnsQuery(wireId);
        synthetic.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(domain, DnsRecordType.valueOf(qType), qClass));
        DefaultDnsResponse decoded = null;
        try {
            // Pass isTcp=true so DoHMessageCodec creates a plain DefaultDnsResponse from synthetic DefaultDnsQuery.
            decoded = DoHMessageCodec.decodeWireResponse(synthetic, wire, true);
            return DnsResolveCore.cacheUpstreamResponse(
                    this, cacheKey, decoded, cfg, domain, qType, qClass, refreshContext, previous, backgroundWrite);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (decoded != null) {
                decoded.release();
            }
            synthetic.release();
        }
    }

    private static byte[] encodeCachedEntry(DnsResponseCacheEntry entry, DefaultDnsQuery query, boolean isTcp,
                                            boolean stale, int staleReplyTtl, long now) {
        // Always encode via plain DefaultDnsResponse (query may be DefaultDnsQuery even when isTcp=false).
        DefaultDnsResponse resp = entry.newResponse(query, true, stale, staleReplyTtl, now);
        ByteBuf out = Unpooled.buffer(256);
        try {
            DoHMessageCodec.encodeResponse(out, resp);
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return bytes;
        } finally {
            out.release();
            resp.release();
        }
    }

    private static byte[] stampWireId(byte[] wire, int queryId) {
        byte[] copy = java.util.Arrays.copyOf(wire, wire.length);
        if (copy.length >= 2) {
            copy[0] = (byte) ((queryId >>> 8) & 0xFF);
            copy[1] = (byte) (queryId & 0xFF);
        }
        return copy;
    }

    @Override
    protected void dispose() {
        stopBackgroundRefreshTimer();
        resolvingPromises.clear();
        responseRefreshPromises.clear();
        foregroundWireInFlight.clear();
        for (Channel channel : tcpChannels) {
            closeChannel(channel);
        }
        for (Channel channel : udpChannels) {
            closeChannel(channel);
        }
        upstreamClient.close();
        Sockets.closeBootstrap(serverBootstrap);
        closeCaches();
    }

    private void closeChannel(Channel channel) {
        if (channel != null) {
            if (channel.eventLoop().inEventLoop()) {
                channel.close();
            } else {
                channel.close().syncUninterruptibly();
            }
        }
    }

    public DnsServer enableDoH(DnsDoHConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config");
        }
        config.setEnabled(true);
        dohConfig = config;
        return this;
    }

    public void setQueryHandler(DnsQueryHandler queryHandler) {
        this.queryHandler = queryHandler;
    }

    public DnsQueryHandler getQueryHandler() {
        return queryHandler;
    }

    public List<java.net.InetAddress> resolveDirectAddresses(String domain) throws Exception {
        return upstreamClient.resolveAll(domain);
    }

    public void clearCache() {
        clearDnsCache();
        upstreamClient.clearCache();
    }
}
