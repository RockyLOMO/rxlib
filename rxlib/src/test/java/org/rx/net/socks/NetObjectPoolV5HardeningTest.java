package org.rx.net.socks;

import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.core.ObjectPool;
import org.rx.core.ResourcePressure;
import org.rx.core.Tasks;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.NetObjectPool;
import org.rx.net.Sockets;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V5 network pool hardening tests covering:
 * R6-02 (single-owner cleanup & strict monotonic deadline),
 * R6-03/04/07 (UDP/TCP registry hard cap, lock-free creation, generation invalidation, closeAll vs dispose),
 * R6-05 (EventLoop/external-EventLoop/WheelTimer borrow guard & non-blocking tryBorrowLease),
 * R6-06 (remote short UDP idle hint expiry),
 * Phase 5 (shared NetObjectPool.ResourceBudget, latency/failure feedback, TcpWarmPool pressure suppression).
 */
public class NetObjectPoolV5HardeningTest {
    static final class NonIdempotentRes implements AutoCloseable {
        final int id;
        final AtomicInteger destroyCount = new AtomicInteger();

        NonIdempotentRes(int id) {
            this.id = id;
        }

        @Override
        public void close() {
            destroyCount.incrementAndGet();
        }
    }

    static final class MutablePressure implements ResourcePressure {
        volatile Level mem = Level.NORMAL;
        volatile Level cpu = Level.NORMAL;

        @Override
        public Snapshot snapshot() {
            return Snapshot.forTest(mem, mem == Level.CRITICAL ? 0.95D : (mem == Level.HIGH ? 0.85D : 0.30D),
                    64L * 1024L * 1024L, cpu, cpu == Level.HIGH ? 0.85D : 0.20D, System.nanoTime());
        }
    }

    @Test
    @Timeout(15)
    void r602StrictDeadlineRejectsLateReadyFutureAndDestroysExactlyOnceWithoutDoubleAbort() {
        NonIdempotentRes res = new NonIdempotentRes(1);
        AtomicInteger abortCount = new AtomicInteger();

        assertThrows(TimeoutException.class, () -> NetObjectPool.awaitAsync(40L,
                new NetObjectPool.AsyncResourceOp<NonIdempotentRes>() {
                    @Override
                    public CompletableFuture<NonIdempotentRes> start(long timeoutMillis) throws Exception {
                        // Simulate slow synchronous start exceeding monotonic deadline, then returning a completed future.
                        Thread.sleep(70L);
                        return CompletableFuture.completedFuture(res);
                    }

                    @Override
                    public void abort() {
                        abortCount.incrementAndGet();
                        res.close();
                    }
                }, NonIdempotentRes::close));

        assertEquals(1, res.destroyCount.get(),
                "late delivered resource after deadline must be destroyed EXACTLY once");
        assertEquals(0, abortCount.get(),
                "when future already completed normally, single-owner cleanup must destroy via destroyer without also calling abort()");
    }

    @Test
    @Timeout(15)
    void r605BorrowBlockedOnInternalExternalEventLoopAndTimerWhileTryBorrowLeaseIsNonBlocking() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        NetObjectPool<NonIdempotentRes> pool = new NetObjectPool<>(ObjectPool.Config
                .of(1, 2, () -> new NonIdempotentRes(seq.incrementAndGet()), r -> r.destroyCount.get() == 0)
                .name("v5-el-guard"));
        DefaultEventLoopGroup externalLoop = new DefaultEventLoopGroup(1);
        try {
            // 1. Sockets-managed EventLoop forbids blocking borrowLease/borrow
            AtomicReference<Throwable> socketsErr = new AtomicReference<>();
            CountDownLatch socketsDone = new CountDownLatch(1);
            Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, false).next().execute(() -> {
                try {
                    pool.borrowLease();
                } catch (Throwable t) {
                    socketsErr.set(t);
                } finally {
                    socketsDone.countDown();
                }
            });
            assertTrue(socketsDone.await(3, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, socketsErr.get());

            // 2. External Netty EventLoop (NOT owned by Sockets) ALSO forbids blocking borrowLease/borrow!
            AtomicReference<Throwable> extErr = new AtomicReference<>();
            AtomicReference<ObjectPool.Lease<NonIdempotentRes>> nonBlockingLease = new AtomicReference<>();
            CountDownLatch extDone = new CountDownLatch(1);
            externalLoop.next().execute(() -> {
                try {
                    pool.borrowLease();
                } catch (Throwable t) {
                    extErr.set(t);
                }
                // Non-blocking tryBorrowLease succeeds on idle resource even from EventLoop!
                nonBlockingLease.set(pool.tryBorrowLease());
                extDone.countDown();
            });
            assertTrue(extDone.await(3, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, extErr.get(),
                    "external Netty EventLoop must be blocked from synchronous borrowLease");
            assertNotNull(nonBlockingLease.get(), "tryBorrowLease must succeed non-blockingly on idle resource");
            nonBlockingLease.get().recycle();

            // 3. WheelTimer thread itself forbids blocking borrow (trigger onFinalFailure directly on TimerWorkerThread)
            AtomicReference<Throwable> timerErr = new AtomicReference<>();
            CountDownLatch timerDone = new CountDownLatch(1);
            ExecutorService closedExec = Executors.newSingleThreadExecutor();
            closedExec.shutdownNow();
            Tasks.timer().setTimeout(() -> {
            }, 10L, null, null, closedExec, err -> {
                try {
                    pool.borrow();
                } catch (Throwable t) {
                    timerErr.set(t);
                } finally {
                    timerDone.countDown();
                }
            });
            assertTrue(timerDone.await(3, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, timerErr.get());
        } finally {
            externalLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            pool.close();
        }
    }

    @Test
    @Timeout(15)
    void r606ShortRemoteUdpIdleHintExpiresIdleLeaseOnBorrow() throws Exception {
        SocksConfig cfg = new SocksConfig(0);
        cfg.setConnectTimeoutMillis(2000);
        cfg.setUdpLeasePoolMinSize(1);
        cfg.setUdpLeasePoolMaxSize(2);
        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080), null, null);
        UdpLeasePoolKey key = UdpLeasePoolKey.from(ep, cfg, "idle-test");

        AtomicInteger created = new AtomicInteger();
        Socks5UpstreamPoolManager.UdpLeasePool udpPool = new Socks5UpstreamPoolManager.UdpLeasePool(
                key, cfg, ep, 120L,
                () -> {
                    created.incrementAndGet();
                    return new Socks5Client.Socks5UdpLease(new EmbeddedChannel(), new InetSocketAddress("127.0.0.1", 1081));
                });
        try {
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> l1 = udpPool.borrowLease();
            assertNotNull(l1);
            Socks5Client.Socks5UdpLease first = l1.get();
            l1.recycle();

            // Exceed short 120ms remote idle hint -> next borrow must expire stale lease & create a fresh one!
            Thread.sleep(180L);
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> l2 = udpPool.borrowLease();
            assertNotNull(l2);
            assertNotSame(first, l2.get(), "stale UDP lease exceeding remote idle hint must not be reused");
            assertTrue(first.isClosed(), "expired UDP lease must be closed on retirement");
            l2.recycle();
        } finally {
            udpPool.close();
        }
    }

    @Test
    @Timeout(20)
    void r6030407UdpRegistryHardCapLockFreeCreationGenerationInvalidationAndPermanentDispose() throws Exception {
        Socks5UpstreamPoolManager mgr = Socks5UpstreamPoolManager.newIsolatedForTest();
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            mgr.setMaxUdpPools(2);
            SocksConfig cfg = new SocksConfig(0);
            cfg.setConnectTimeoutMillis(2000);
            cfg.setUdpLeasePoolMinSize(0);
            cfg.setUdpLeasePoolMaxSize(2);

            AuthenticEndpoint ep1 = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 11001), null, null);
            AuthenticEndpoint ep2 = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 11002), null, null);
            AuthenticEndpoint ep3 = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 11003), null, null);
            UdpLeasePoolKey k1 = UdpLeasePoolKey.from(ep1, cfg, "k1");
            UdpLeasePoolKey k2 = UdpLeasePoolKey.from(ep2, cfg, "k2");
            UdpLeasePoolKey k3 = UdpLeasePoolKey.from(ep3, cfg, "k3");

            // 1. Lock-free creation: slow k1 factory must NOT block k2 creation on another thread!
            CountDownLatch k1Entered = new CountDownLatch(1);
            CountDownLatch releaseK1 = new CountDownLatch(1);
            Future<Socks5UpstreamPoolManager.UdpLeasePool> f1 = exec.submit(() ->
                    mgr.getOrCreateUdpPool(k1, cfg, ep1, 60_000L, 3000L, () -> {
                        k1Entered.countDown();
                        try {
                            releaseK1.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        return newUdpPool(k1, cfg, ep1);
                    }));
            assertTrue(k1Entered.await(3, TimeUnit.SECONDS));

            // Same-key EventLoop request must return null without blocking!
            AtomicReference<Socks5UpstreamPoolManager.UdpLeasePool> elSameKey = new AtomicReference<>();
            CountDownLatch elDone = new CountDownLatch(1);
            Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, false).next().execute(() -> {
                elSameKey.set(mgr.getOrCreateUdpPool(k1, cfg, ep1, 60_000L, 3000L, () -> newUdpPool(k1, cfg, ep1)));
                elDone.countDown();
            });
            assertTrue(elDone.await(2, TimeUnit.SECONDS));
            assertNull(elSameKey.get(), "EventLoop must not block waiting on same-key in-flight UDP pool creation");

            // Different key k2 completes immediately while k1 is still creating!
            Socks5UpstreamPoolManager.UdpLeasePool p2 = mgr.getOrCreateUdpPool(k2, cfg, ep2, 60_000L, 3000L,
                    () -> newUdpPool(k2, cfg, ep2));
            assertNotNull(p2);
            assertEquals(2, mgr.udpTotalKeySlots(), "published k2 + in-flight k1 = 2 slots");

            // While k1 in-flight + k2 published (total = cap = 2), hold an active borrow on k2 -> k3 MUST return null!
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> l2 = p2.borrowLease();
            assertNotNull(l2);
            Socks5UpstreamPoolManager.UdpLeasePool p3Blocked = mgr.getOrCreateUdpPool(k3, cfg, ep3, 60_000L, 3000L,
                    () -> newUdpPool(k3, cfg, ep3));
            assertNull(p3Blocked, "hard cap=2 with active/in-flight pools must return null (non-pooled fallback)");
            assertTrue(mgr.udpTotalKeySlots() <= 2);

            releaseK1.countDown();
            Socks5UpstreamPoolManager.UdpLeasePool p1 = f1.get(3, TimeUnit.SECONDS);
            assertNotNull(p1);

            // Both p1 (borrowed) and p2 (borrowed) active -> k3 STILL returns null (never kills active sessions!)
            ObjectPool.Lease<Socks5Client.Socks5UdpLease> l1 = p1.borrowLease();
            assertNotNull(l1);
            assertNull(mgr.getOrCreateUdpPool(k3, cfg, ep3, 60_000L, 3000L, () -> newUdpPool(k3, cfg, ep3)));
            assertFalse(p1.isClosed());
            assertFalse(p2.isClosed());

            // Release l1 so p1 becomes idle -> k3 evicts idle p1 and succeeds!
            l1.recycle();
            Socks5UpstreamPoolManager.UdpLeasePool p3 = mgr.getOrCreateUdpPool(k3, cfg, ep3, 60_000L, 3000L,
                    () -> newUdpPool(k3, cfg, ep3));
            assertNotNull(p3);
            assertTrue(p1.isClosed(), "idle evicted UDP pool must be closed");
            assertFalse(p2.isClosed(), "active UDP pool must stay alive");
            assertEquals(2, mgr.udpPoolCount());

            // Dynamic cap lowering to 1 -> maintainUdpPools evicts idle p3 while keeping active p2!
            mgr.setMaxUdpPools(1);
            mgr.maintainUdpPools();
            assertTrue(p3.isClosed(), "dynamic cap lowering must evict idle excess pools");
            assertFalse(p2.isClosed(), "dynamic cap lowering must not kill active borrowed pool");
            assertEquals(1, mgr.udpPoolCount());
            l2.recycle();

            // closeAll() invalidates in-flight create from previous gen, AND allows fresh reuse in next gen!
            mgr.setMaxUdpPools(2);
            CountDownLatch staleEntered = new CountDownLatch(1);
            CountDownLatch releaseStale = new CountDownLatch(1);
            AtomicReference<Socks5UpstreamPoolManager.UdpLeasePool> staleCreatedRef = new AtomicReference<>();
            Future<Socks5UpstreamPoolManager.UdpLeasePool> staleFuture = exec.submit(() ->
                    mgr.getOrCreateUdpPool(k1, cfg, ep1, 60_000L, 3000L, () -> {
                        staleEntered.countDown();
                        try {
                            releaseStale.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        Socks5UpstreamPoolManager.UdpLeasePool created = newUdpPool(k1, cfg, ep1);
                        staleCreatedRef.set(created);
                        return created;
                    }));
            assertTrue(staleEntered.await(3, TimeUnit.SECONDS));
            mgr.closeAll();
            releaseStale.countDown();
            assertNull(staleFuture.get(3, TimeUnit.SECONDS), "in-flight pool from pre-closeAll gen must not be published");
            assertTrue(staleCreatedRef.get().isClosed(), "stale pre-closeAll created pool must be closed immediately");

            // Reuse after closeAll() succeeds cleanly.
            Socks5UpstreamPoolManager.UdpLeasePool reused = mgr.getOrCreateUdpPool(k1, cfg, ep1, 60_000L, 3000L,
                    () -> newUdpPool(k1, cfg, ep1));
            assertNotNull(reused);

            // Permanent dispose() rejects all future creations.
            mgr.close();
            assertTrue(reused.isClosed());
            assertNull(mgr.getOrCreateUdpPool(k2, cfg, ep2, 60_000L, 3000L, () -> newUdpPool(k2, cfg, ep2)));
        } finally {
            exec.shutdownNow();
            if (!mgr.isClosed()) {
                mgr.close();
            }
        }
    }

    @Test
    @Timeout(15)
    void sharedNetResourceBudgetLatencyFeedbackAndTcpWarmPoolPressureSuppression() throws Exception {
        NetObjectPool.ResourceBudget budget = new NetObjectPool.ResourceBudget("v5-shared-net", 3, 2);
        AtomicInteger seq = new AtomicInteger();
        AtomicBoolean failNext = new AtomicBoolean(true);

        NetObjectPool<NonIdempotentRes> pA = new NetObjectPool<>(ObjectPool.Config
                .of(0, 5, () -> {
                    if (failNext.compareAndSet(true, false)) {
                        throw new RuntimeException("transient dial fail");
                    }
                    return new NonIdempotentRes(seq.incrementAndGet());
                }, r -> r.destroyCount.get() == 0)
                .borrowTimeout(1000L)
                .admissionBudget(budget)
                .name("net-A"));
        NetObjectPool<NonIdempotentRes> pB = new NetObjectPool<>(ObjectPool.Config
                .of(0, 5, () -> new NonIdempotentRes(seq.incrementAndGet()), r -> r.destroyCount.get() == 0)
                .borrowTimeout(350L)
                .admissionBudget(budget)
                .name("net-B"));
        try {
            ObjectPool.Lease<NonIdempotentRes> a1 = pA.borrowLease();
            ObjectPool.Lease<NonIdempotentRes> a2 = pA.borrowLease();
            ObjectPool.Lease<NonIdempotentRes> b1 = pB.borrowLease();
            assertEquals(3, budget.activeResources());
            assertEquals(0, budget.inFlightCreates());
            assertTrue(pA.createFailureCount() >= 1L);
            assertTrue(pA.createLatencyEwmaMillis() >= 0D);

            // Group cap = 3 reached across pA + pB -> next borrow on pB is rejected by shared budget!
            assertThrows(TimeoutException.class, pB::borrowLease);
            assertTrue(budget.rejectedCount() > 0L);
            assertTrue(pB.budgetRejectedCount() > 0L);

            // Dynamic cap lowering to 1 does NOT kill live resources, only gates new creates.
            budget.setMaxTotal(1);
            a1.discard();
            assertEquals(2, budget.activeResources());
            assertThrows(TimeoutException.class, pB::borrowLease);

            a2.recycle();
            b1.recycle();
        } finally {
            pA.close();
            pB.close();
        }
        assertEquals(0, budget.activeResources(), "shared budget must return to 0 after pool close");
        assertEquals(0, budget.inFlightCreates());

        // TcpWarmPool pressure suppression
        Socks5UpstreamPoolManager mgr = Socks5UpstreamPoolManager.newIsolatedForTest();
        try {
            MutablePressure pressure = new MutablePressure();
            mgr.setResourcePressureForTest(pressure);
            SocksConfig cfg = new SocksConfig(0);
            cfg.setTcpWarmPoolEnabled(true);
            cfg.setTcpWarmPoolMinSize(3);
            cfg.setTcpWarmPoolMaxIdleMillis(30_000);
            AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 1080), null, null);
            TcpWarmPoolKey wKey = TcpWarmPoolKey.from(ep, cfg, "warm-p");
            Socks5UpstreamPoolManager.TcpWarmPool warm = new Socks5UpstreamPoolManager.TcpWarmPool(
                    mgr, wKey, cfg, ep, null, null);
            try {
                long now = System.currentTimeMillis();
                assertEquals(3, warm.targetSize(now));

                pressure.mem = ResourcePressure.Level.HIGH;
                assertEquals(0, warm.targetSize(now), "HIGH memory must suppress TCP warm dialing");

                pressure.mem = ResourcePressure.Level.NORMAL;
                pressure.cpu = ResourcePressure.Level.HIGH;
                assertEquals(0, warm.targetSize(now), "HIGH CPU must suppress TCP warm dialing");

                pressure.cpu = ResourcePressure.Level.NORMAL;
                assertEquals(3, warm.targetSize(now), "NORMAL pressure resumes TCP warm target");
            } finally {
                warm.close();
            }
        } finally {
            mgr.close();
        }
    }

    private static Socks5UpstreamPoolManager.UdpLeasePool newUdpPool(UdpLeasePoolKey key, SocksConfig cfg, AuthenticEndpoint ep) {
        return new Socks5UpstreamPoolManager.UdpLeasePool(
                key, cfg, ep, 60_000L,
                () -> new Socks5Client.Socks5UdpLease(new EmbeddedChannel(), new InetSocketAddress("127.0.0.1", 1081)));
    }
}
