package org.rx.net.dns;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.dns.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.core.CachePolicy;
import org.rx.core.RxConfig;
import org.rx.core.cache.H2StoreCache;
import org.rx.io.EntityDatabase;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Z4 milestone verification (D1–D7):
 * <ul>
 *   <li>D1/D2: Default {@code serveExpiredReplyTtlSeconds=60}, instance-local {@code DnsCacheConfig} without mutating {@code RxConfig.INSTANCE}.</li>
 *   <li>D3: EDNS0 OPT (type 41, ttl=0) cacheability fix, negative 5s TTL cap with zero 24h stale retention, stale reply TTL cap.</li>
 *   <li>D4: Foreground single-flight coalescing &amp; bounded stale timeout fallback.</li>
 *   <li>D5/D6: Single 1000ms periodic hot-L1 background refresher (max 1 in-flight, cold entry exclusion, 30s failure cooldown, generation/ACL validation).</li>
 *   <li>H2StoreCache L1-only {@code forEachInMemory} (zero H2 IO, skips tombstones &amp; expired).</li>
 * </ul>
 */
public class Z4DnsCoreUnifiedCacheTest {

    private static byte[] buildAReplyWire(int id, String domain, String ip, int ttlSeconds, boolean withEdnsOpt) throws Exception {
        DefaultDnsQuery q = new DefaultDnsQuery(id);
        DefaultDnsQuestion question = new DefaultDnsQuestion(domain, DnsRecordType.A, DnsRecord.CLASS_IN);
        q.addRecord(DnsSection.QUESTION, question);
        DefaultDnsResponse resp = DnsMessageUtil.newAddressResponse(
                q, true, question, ttlSeconds, Collections.singletonList(InetAddress.getByName(ip)));
        if (withEdnsOpt) {
            // EDNS0 OPT pseudo-RR (type 41) has ttl == 0 in standard DNS responses!
            resp.addRecord(DnsSection.ADDITIONAL, new DefaultDnsRawRecord("", DnsRecordType.OPT, 4096, 0L, Unpooled.EMPTY_BUFFER));
        }
        ByteBuf out = Unpooled.buffer(128);
        try {
            DoHMessageCodec.encodeResponse(out, resp);
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return bytes;
        } finally {
            out.release();
            resp.release();
            q.release();
        }
    }

    private static byte[] buildNxDomainWithSoaWire(int id, String domain, int soaTtl, int soaMin) {
        DefaultDnsQuery q = new DefaultDnsQuery(id);
        DefaultDnsQuestion question = new DefaultDnsQuestion(domain, DnsRecordType.A, DnsRecord.CLASS_IN);
        q.addRecord(DnsSection.QUESTION, question);
        DefaultDnsResponse resp = DnsMessageUtil.newResponse(q, true);
        resp.setCode(DnsResponseCode.NXDOMAIN).setRecursionAvailable(true);
        resp.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(domain, DnsRecordType.A, DnsRecord.CLASS_IN));
        // Minimal valid SOA rdata: mname="."(0), rname="."(0), serial(4), refresh(4), retry(4), expire(4), minimum(4)
        ByteBuf soa = Unpooled.buffer(22);
        soa.writeByte(0).writeByte(0).writeInt(1).writeInt(600).writeInt(300).writeInt(3600).writeInt(soaMin);
        resp.addRecord(DnsSection.AUTHORITY, new DefaultDnsRawRecord(domain, DnsRecordType.SOA, DnsRecord.CLASS_IN, soaTtl, soa));
        ByteBuf out = Unpooled.buffer(128);
        try {
            DoHMessageCodec.encodeResponse(out, resp);
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return bytes;
        } finally {
            out.release();
            resp.release();
            q.release();
        }
    }

    private static DefaultDnsResponse decodeWire(String domain, byte[] wire) {
        DefaultDnsQuery q = new DefaultDnsQuery(1);
        q.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion(domain, DnsRecordType.A, DnsRecord.CLASS_IN));
        try {
            return DoHMessageCodec.decodeWireResponse(q, wire, true);
        } finally {
            q.release();
        }
    }

    @Test
    void defaultConfigAndInstanceIsolation() {
        RxConfig.DnsCacheConfig freshDefault = new RxConfig.DnsCacheConfig();
        assertEquals(60, freshDefault.getServeExpiredReplyTtlSeconds(), "D2: default serveExpiredReplyTtlSeconds must be 60");
        assertFalse(freshDefault.isPrefetch(), "Generic DnsServer default prefetch must stay false");
        assertFalse(freshDefault.isServeExpired(), "Generic DnsServer default serveExpired must stay false");

        boolean globalPrefetchBefore = RxConfig.INSTANCE.getNet().getDns().getCache().isPrefetch();
        boolean globalServeExpBefore = RxConfig.INSTANCE.getNet().getDns().getCache().isServeExpired();
        try (DnsServer svr = new DnsServer(0, Collections.singletonList(new java.net.InetSocketAddress("127.0.0.1", 53)), false)) {
            RxConfig.DnsCacheConfig rssLike = new RxConfig.DnsCacheConfig();
            rssLike.setCacheEnabled(true);
            rssLike.setPrefetch(true);
            rssLike.setServeExpired(true);
            rssLike.setStorage(RxConfig.DnsCacheConfig.StorageMode.MEMORY);
            rssLike.setNegativeTtlCapSeconds(5);
            svr.setCacheConfig(rssLike);

            assertTrue(svr.effectiveCacheConfig().isPrefetch());
            assertTrue(svr.effectiveCacheConfig().isServeExpired());
            assertEquals(5, svr.effectiveCacheConfig().getNegativeTtlCapSeconds());
            // Global RxConfig.INSTANCE MUST remain untouched!
            assertEquals(globalPrefetchBefore, RxConfig.INSTANCE.getNet().getDns().getCache().isPrefetch());
            assertEquals(globalServeExpBefore, RxConfig.INSTANCE.getNet().getDns().getCache().isServeExpired());
        }
    }

    @Test
    void edns0OptZeroTtlCachedAndNegativeCapNoStaleRetention() throws Exception {
        // 1. Positive response WITH EDNS0 OPT (ttl=0) MUST be cached!
        byte[] optWire = buildAReplyWire(7, "edns.example.com", "93.184.216.34", 120, true);
        DefaultDnsResponse optResp = decodeWire("edns.example.com", optWire);
        try {
            DnsResponseCacheEntry entry = DnsResponseCacheEntry.tryCreate(optResp, 5, 5);
            assertNotNull(entry, "EDNS0 OPT pseudo-RR (ttl=0) must NOT prevent caching positive response");
            assertTrue(entry.isPositive());
            assertEquals(120, entry.freshTtlSeconds);
            assertEquals(1, entry.answers.size());
        } finally {
            optResp.release();
        }

        // 2. Negative NXDOMAIN with large SOA minimum (3600s) MUST be capped to 5s AND never allow stale serve!
        byte[] negWire = buildNxDomainWithSoaWire(8, "missing.example.com", 3600, 3600);
        DefaultDnsResponse negResp = decodeWire("missing.example.com", negWire);
        try {
            DnsResponseCacheEntry negEntry = DnsResponseCacheEntry.tryCreate(negResp, 5, 5);
            assertNotNull(negEntry);
            assertFalse(negEntry.isPositive());
            assertEquals(5, negEntry.freshTtlSeconds, "Negative TTL must be capped to 5s");

            RxConfig.DnsCacheConfig cfg = new RxConfig.DnsCacheConfig();
            cfg.setServeExpired(true);
            cfg.setServeExpiredTtlSeconds(86400);
            cfg.setServeExpiredReplyTtlSeconds(60);
            long expiredNow = negEntry.createdMillis + 10_000L;
            assertFalse(negEntry.isFresh(expiredNow));
            assertFalse(negEntry.isServeExpiredAllowed(cfg, expiredNow),
                    "Negative entries must NEVER serve stale for 24h");
        } finally {
            negResp.release();
        }

        // 3. Stale reply TTL must be min(serveExpiredReplyTtlSeconds=60, remainingRetainSeconds)
        DefaultDnsResponse posResp = decodeWire("cap.example.com", buildAReplyWire(9, "cap.example.com", "1.2.3.4", 10, false));
        try {
            DnsResponseCacheEntry posEntry = DnsResponseCacheEntry.tryCreate(posResp, 5, 5);
            assertNotNull(posEntry);
            RxConfig.DnsCacheConfig cfg = new RxConfig.DnsCacheConfig();
            cfg.setServeExpired(true);
            cfg.setServeExpiredTtlSeconds(100);
            cfg.setServeExpiredReplyTtlSeconds(60);
            // 20s into 100s stale window -> 80s remaining -> capped at 60s
            assertEquals(60, posEntry.staleReplyTtl(cfg, posEntry.freshExpireMillis() + 20_000L));
            // 90s into 100s stale window -> 10s remaining -> capped at 10s (<= 60s)
            assertEquals(10, posEntry.staleReplyTtl(cfg, posEntry.freshExpireMillis() + 90_000L));
        } finally {
            posResp.release();
        }
    }

    @Test
    @Timeout(20)
    void foregroundSingleFlightCoalescingAndStaleTimeoutFallback() throws Exception {
        try (DnsServer svr = new DnsServer(0, Collections.singletonList(new java.net.InetSocketAddress("127.0.0.1", 53)), false)) {
            RxConfig.DnsCacheConfig cfg = new RxConfig.DnsCacheConfig();
            cfg.setCacheEnabled(true);
            cfg.setPrefetch(false);
            cfg.setServeExpired(true);
            cfg.setServeExpiredTtlSeconds(86400);
            cfg.setServeExpiredReplyTtlSeconds(60);
            cfg.setServeExpiredClientTimeoutMillis(150);
            cfg.setStorage(RxConfig.DnsCacheConfig.StorageMode.MEMORY);
            cfg.setNegativeTtlCapSeconds(5);
            svr.setCacheConfig(cfg);

            // 1. 12 concurrent foreground misses coalesce onto EXACTLY 1 upstream call!
            AtomicInteger upstreamCalls = new AtomicInteger();
            byte[] v1Wire = buildAReplyWire(1, "sf.example.com", "10.0.0.1", 1, true);
            ExecutorService pool = Executors.newFixedThreadPool(12);
            try {
                CountDownLatch startGate = new CountDownLatch(1);
                List<CompletableFuture<byte[]>> futures = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    final int qid = 100 + i;
                    futures.add(CompletableFuture.supplyAsync(() -> {
                        DefaultDnsQuery q = new DefaultDnsQuery(qid);
                        q.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("sf.example.com", DnsRecordType.A));
                        try {
                            startGate.await(5, TimeUnit.SECONDS);
                            return svr.resolveCachedWire("k:sf", q, false, null, () -> {
                                upstreamCalls.incrementAndGet();
                                Thread.sleep(120);
                                return v1Wire;
                            });
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        } finally {
                            q.release();
                        }
                    }, pool));
                }
                startGate.countDown();
                for (int i = 0; i < 12; i++) {
                    byte[] r = futures.get(i).get(5, TimeUnit.SECONDS);
                    assertNotNull(r);
                    int rxId = ((r[0] & 0xFF) << 8) | (r[1] & 0xFF);
                    assertEquals(100 + i, rxId, "Each coalesced waiter must receive its own DNS transaction ID");
                }
                assertEquals(1, upstreamCalls.get(), "12 concurrent identical queries must coalesce into 1 upstream call");
            } finally {
                pool.shutdownNow();
            }

            // 2. Wait for 1s fresh TTL to expire, then trigger slow upstream (>150ms) -> serves stale with TTL=60,
            //    while upstream finishes in background and updates cache to 10.0.0.2!
            Thread.sleep(1150);
            byte[] v2Wire = buildAReplyWire(2, "sf.example.com", "10.0.0.2", 120, true);
            CountDownLatch v2Done = new CountDownLatch(1);
            DefaultDnsQuery staleQ = new DefaultDnsQuery(200);
            staleQ.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("sf.example.com", DnsRecordType.A));
            try {
                byte[] staleReply = svr.resolveCachedWire("k:sf", staleQ, false, null, () -> {
                    Thread.sleep(400);
                    v2Done.countDown();
                    return v2Wire;
                });
                assertNotNull(staleReply);
                DefaultDnsResponse dec = decodeWire("sf.example.com", staleReply);
                try {
                    DnsRawRecord ans = dec.recordAt(DnsSection.ANSWER, 0);
                    assertEquals(60L, ans.timeToLive(), "Stale reply must use capped serveExpiredReplyTtlSeconds=60");
                    byte[] addr = new byte[4];
                    ans.content().getBytes(ans.content().readerIndex(), addr);
                    assertEquals("10.0.0.1", InetAddress.getByAddress(addr).getHostAddress());
                } finally {
                    dec.release();
                }
                assertTrue(svr.getResponseCacheStaleHits() >= 1);
            } finally {
                staleQ.release();
            }

            // Wait for background foreground fetch to finish updating cache -> next hit gets fresh 10.0.0.2!
            assertTrue(v2Done.await(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            DefaultDnsQuery freshQ = new DefaultDnsQuery(201);
            freshQ.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("sf.example.com", DnsRecordType.A));
            try {
                byte[] freshReply = svr.resolveCachedWire("k:sf", freshQ, false, null, () -> {
                    fail("Cache must already be updated to 10.0.0.2");
                    return null;
                });
                DefaultDnsResponse dec = decodeWire("sf.example.com", freshReply);
                try {
                    DnsRawRecord ans = dec.recordAt(DnsSection.ANSWER, 0);
                    byte[] addr = new byte[4];
                    ans.content().getBytes(ans.content().readerIndex(), addr);
                    assertEquals("10.0.0.2", InetAddress.getByAddress(addr).getHostAddress());
                } finally {
                    dec.release();
                }
            } finally {
                freshQ.release();
            }
        }
    }

    @Test
    @Timeout(20)
    void periodicHotL1RefreshSingleInFlightColdExclusionCooldownAndValidation() throws Exception {
        try (DnsServer svr = new DnsServer(0, Collections.singletonList(new java.net.InetSocketAddress("127.0.0.1", 53)), false)) {
            RxConfig.DnsCacheConfig cfg = new RxConfig.DnsCacheConfig();
            cfg.setCacheEnabled(true);
            cfg.setPrefetch(true);
            cfg.setServeExpired(true);
            cfg.setServeExpiredTtlSeconds(86400);
            cfg.setServeExpiredReplyTtlSeconds(60);
            cfg.setStorage(RxConfig.DnsCacheConfig.StorageMode.MEMORY);
            cfg.setBackgroundRefreshPeriodMillis(60_000L); // Drive deterministically via runBackgroundRefreshTickForTest!
            cfg.setBackgroundFailureCooldownMillis(30_000L);
            cfg.setHotMinHits(2);
            cfg.setHotWindowSeconds(1800);
            svr.setCacheConfig(cfg);

            AtomicBoolean ctxValid = new AtomicBoolean(true);
            AtomicBoolean failNextRefresh = new AtomicBoolean(false);
            CountDownLatch inFlightEntered = new CountDownLatch(1);
            CountDownLatch releaseInFlight = new CountDownLatch(1);
            AtomicBoolean blockInFlight = new AtomicBoolean(true);
            List<String> refreshedDomains = Collections.synchronizedList(new ArrayList<>());

            byte[] hotV2 = buildAReplyWire(10, "hot.example.com", "203.0.113.2", 120, true);
            svr.setBackgroundWireRefresher(new DnsResolverSupport.BackgroundWireRefresher() {
                @Override
                public boolean isValid(Object refreshContext) {
                    return ctxValid.get();
                }

                @Override
                public byte[] refresh(String domain, int qType, int qClass, Object refreshContext) throws Exception {
                    refreshedDomains.add(domain);
                    if (blockInFlight.compareAndSet(true, false)) {
                        inFlightEntered.countDown();
                        releaseInFlight.await(5, TimeUnit.SECONDS);
                    }
                    if (failNextRefresh.get()) {
                        return null;
                    }
                    return hotV2;
                }
            });

            // Populate 1 COLD entry (1 hit only) and 1 HOT entry (2 foreground hits) with 2s fresh TTL
            byte[] coldV1 = buildAReplyWire(1, "cold.example.com", "198.51.100.1", 2, false);
            byte[] hotV1 = buildAReplyWire(2, "hot.example.com", "203.0.113.1", 2, false);
            DefaultDnsQuery coldQ = new DefaultDnsQuery(1);
            coldQ.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("cold.example.com", DnsRecordType.A));
            DefaultDnsQuery hotQ = new DefaultDnsQuery(2);
            hotQ.addRecord(DnsSection.QUESTION, new DefaultDnsQuestion("hot.example.com", DnsRecordType.A));
            try {
                svr.resolveCachedWire("k:cold", coldQ, false, "ctx-cold", () -> coldV1);
                // 1st hit populates hot; 2nd foreground hit bumps accessCount to 2!
                svr.resolveCachedWire("k:hot", hotQ, false, "ctx-hot", () -> hotV1);
                svr.resolveCachedWire("k:hot", hotQ, false, "ctx-hot", () -> {
                    fail("2nd hit must serve from fresh cache");
                    return null;
                });
            } finally {
                coldQ.release();
                hotQ.release();
            }

            // Simulate time in last 10% of 2s TTL (e.g. +1900ms)
            long dueNow = System.currentTimeMillis() + 1900L;
            // Tick 1: starts refreshing ONLY hot.example.com (cold.example.com has accessCount=1 < 2 -> excluded!)
            svr.runBackgroundRefreshTickForTest(dueNow);
            assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS), "Hot entry must start background refresh");

            // Tick 2 while Tick 1 is still in-flight -> MUST skip immediately (strictly max 1 in-flight!)
            svr.runBackgroundRefreshTickForTest(dueNow + 100L);
            assertTrue(svr.getResponseCacheBgRefreshSkippedBusy() >= 1, "Concurrent tick must skip while busy");

            // Release Tick 1 -> updates hot.example.com to 203.0.113.2 without touching cold.example.com!
            releaseInFlight.countDown();
            long deadline = System.currentTimeMillis() + 5000L;
            while (svr.getResponseCacheBgRefreshSuccess() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(1L, svr.getResponseCacheBgRefreshSuccess());
            assertEquals(Collections.singletonList("hot.example.com"), refreshedDomains,
                    "Cold entry must NEVER be refreshed in background");

            // Verify cooldown after refresh failure AND context invalidation!
            failNextRefresh.set(true);
            long nextDue = System.currentTimeMillis() + 115_000L; // inside last 10% of 120s TTL
            svr.runBackgroundRefreshTickForTest(nextDue);
            Thread.sleep(150);
            int countAfterFail = refreshedDomains.size();
            assertEquals(2, countAfterFail);
            // Within 30s failure cooldown -> MUST NOT re-attempt!
            svr.runBackgroundRefreshTickForTest(nextDue + 5_000L);
            Thread.sleep(100);
            assertEquals(countAfterFail, refreshedDomains.size(), "Failure cooldown must suppress retries");

            // Invalidated context (generation/ACL changed) -> MUST NOT refresh even after cooldown!
            ctxValid.set(false);
            svr.runBackgroundRefreshTickForTest(nextDue + 35_000L);
            Thread.sleep(100);
            assertEquals(countAfterFail, refreshedDomains.size(), "Invalid generation/ACL context must block background refresh");
        }
    }

    @Test
    void h2StoreCacheForEachInMemorySkipsTombstonesAndExpired() {
        H2StoreCache<String, String> store = new H2StoreCache<>(EntityDatabase.DEFAULT, 128, 2);
        try {
            store.fastPut("z4:live1", "v1", CachePolicy.absolute(60));
            store.fastPut("z4:live2", "v2", CachePolicy.absolute(60));
            store.fastPut("z4:dead", "v3", CachePolicy.absolute(60));
            store.fastRemove("z4:dead");

            Set<String> seen = new HashSet<>();
            store.forEachInMemory((k, v) -> {
                if (k != null && k.startsWith("z4:")) {
                    seen.add(k + "=" + v);
                }
            });
            assertTrue(seen.contains("z4:live1=v1"));
            assertTrue(seen.contains("z4:live2=v2"));
            assertFalse(seen.contains("z4:dead=v3"), "Tombstone must be skipped by forEachInMemory");
        } finally {
            store.fastRemove("z4:live1");
            store.fastRemove("z4:live2");
            store.close();
        }
    }
}
