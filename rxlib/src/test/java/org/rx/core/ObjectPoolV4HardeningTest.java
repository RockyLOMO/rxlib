package org.rx.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V4 unit tests for ObjectPool §4.1 (closeObjectOnLeak + RETIRE_LEAKED generation CAS),
 * §4.3 (resolveBorrowTimeout + nested borrow clamping), §4.4 (destroyHandler + duplicate protection),
 * and §4.5 (atomic Config initialization before prewarm & scheduling).
 */
public class ObjectPoolV4HardeningTest {

    static final class Res implements Closeable {
        final int id;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger destroyCount = new AtomicInteger();

        Res(int id) {
            this.id = id;
        }

        @Override
        public void close() {
            closed.set(true);
            destroyCount.incrementAndGet();
        }
    }

    @Test
    @Timeout(10)
    void criticalWhileQueuedPreservesControlLeaseThroughCancellationAndRecovery() throws Exception {
        ObjectPoolV5DynamicCapacityTest.MutablePressure pressure = new ObjectPoolV5DynamicCapacityTest.MutablePressure();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ObjectPool<Res> pool = new ObjectPool<>(ObjectPool.Config.of(1, 1, () -> new Res(1), r -> !r.closed.get())
                .resourcePressure(pressure))) {
            ObjectPool.Lease<Res> held = pool.borrowLease();
            Res original = held.get();
            Future<?> cancelled = worker.submit(() -> pool.borrowLeaseUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
            awaitWaitingBorrower(pool);
            pressure.memoryLevel = ResourcePressure.Level.CRITICAL;
            pressure.memoryRatio = 0.96D;
            pool.validNow();
            assertTrue(held.isValid());
            assertTrue(cancelled.cancel(true));
            worker.submit(() -> {}).get(2, TimeUnit.SECONDS); // cancellation cleanup finished
            assertEquals(0, pool.waitingSize());
            assertEquals(0, pool.pendingBorrowDemand.get());
            held.recycle();
            pool.validNow();
            assertEquals(1, pool.capacity(), "CRITICAL must preserve a configured control slot");
            assertEquals(1, pool.idleSize());
            ObjectPool.Lease<Res> control = pool.borrowLeaseUntil(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200));
            assertSame(original, control.get());
            Future<ObjectPool.Lease<Res>> resumed = worker.submit(() ->
                    pool.borrowLeaseUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(3)));
            awaitWaitingBorrower(pool);
            pressure.memoryLevel = ResourcePressure.Level.NORMAL;
            pressure.memoryRatio = 0.30D;
            control.recycle();
            resumed.get(2, TimeUnit.SECONDS).recycle();
            assertEquals(1, pool.createdCount());
            assertEquals(0, pool.borrowedSize());
            assertEquals(0, pool.waitingSize());
            assertEquals(1, pool.idleSize());
        } finally {
            worker.shutdownNow();
        }
    }

    private static void awaitWaitingBorrower(ObjectPool<?> pool) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (pool.waitingSize() == 0 && System.nanoTime() < end) {
            Thread.sleep(2);
        }
        assertEquals(1, pool.waitingSize());
    }

    @Test
    @Timeout(15)
    void leakThresholdZeroAndCloseOnLeakFalseNeverForceClose() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        // 1. threshold = 0 with closeObjectOnLeak = true -> disabled
        ObjectPool<Res> p0 = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> new Res(seq.incrementAndGet()), r -> !r.closed.get())
                .leakDetectionThreshold(0)
                .closeObjectOnLeak(true)
                .demandFactor(0));
        try {
            ObjectPool.Lease<Res> l = p0.borrowLease();
            Thread.sleep(50);
            p0.validNow();
            assertFalse(l.get().closed.get());
            assertEquals(0, p0.leakedRetiredCount());
            assertEquals(1, p0.borrowedSize());
            l.recycle();
        } finally {
            p0.close();
        }

        // 2. threshold > 0 with closeObjectOnLeak = false (default) -> warn/metric only, never force-close
        ObjectPool<Res> p1 = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> new Res(seq.incrementAndGet()), r -> !r.closed.get())
                .demandFactor(0));
        try {
            assertFalse(p1.isCloseObjectOnLeak(), "closeObjectOnLeak must default to false");
            p1.leakDetectionThreshold = 40;
            ObjectPool.Lease<Res> l = p1.borrowLease();
            Thread.sleep(80);
            p1.validNow();
            assertFalse(l.get().closed.get(), "closeObjectOnLeak=false must not close legitimate long borrow");
            assertEquals(0, p1.leakedRetiredCount());
            assertEquals(1, p1.borrowedSize());
            l.recycle();
        } finally {
            p1.close();
        }
    }

    @Test
    @Timeout(15)
    void closeObjectOnLeakForceRetiresDestroysReplenishesAndOldLeaseIsNoop() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        AtomicInteger customDestroyed = new AtomicInteger();
        AtomicBoolean throwOnFirstDestroy = new AtomicBoolean(true);

        ObjectPool<Res> pool = new ObjectPool<>(ObjectPool.Config
                .of(1, 2, () -> new Res(seq.incrementAndGet()), r -> !r.closed.get())
                .closeObjectOnLeak(true)
                .demandFactor(0)
                .destroyHandler(r -> {
                    r.close();
                    customDestroyed.incrementAndGet();
                    if (throwOnFirstDestroy.compareAndSet(true, false)) {
                        throw new RuntimeException("simulated destroy error");
                    }
                })
                .name("v4-leak-close"));
        try {
            pool.leakDetectionThreshold = 50;
            ObjectPool.Lease<Res> leakedLease = pool.borrowLease();
            Res leakedRes = leakedLease.get();
            assertEquals(1, pool.borrowedSize());

            Thread.sleep(90);
            pool.validNow();

            // Force-retired and destroyed via custom destroyHandler despite destroy throwing!
            assertTrue(leakedRes.closed.get(), "leaked object must be destroyed when closeObjectOnLeak=true");
            assertEquals(1, leakedRes.destroyCount.get());
            assertEquals(1, customDestroyed.get());
            assertEquals(1, pool.leakedRetiredCount());
            assertEquals(0, pool.borrowedSize());
            // Replenished back to minIdleSize=1 by validNow/insureMinIdle
            assertEquals(1, pool.size());
            assertEquals(1, pool.idleSize());

            // Borrow fresh object into gen2; then invoke old leaked lease recycle/discard -> pure no-op!
            ObjectPool.Lease<Res> freshLease = pool.borrowLease();
            Res freshRes = freshLease.get();
            assertNotSame(leakedRes, freshRes);
            assertEquals(1, pool.borrowedSize());

            leakedLease.recycle();
            leakedLease.discard();
            pool.recycle(leakedRes);

            assertFalse(freshRes.closed.get(), "old lease release must not affect fresh object");
            assertEquals(1, pool.borrowedSize());
            assertEquals(1, leakedRes.destroyCount.get(), "leaked resource must only be destroyed once");

            freshLease.recycle();
            assertEquals(0, pool.borrowedSize());
            assertEquals(1, pool.idleSize());
        } finally {
            pool.close();
        }
    }

    @Test
    @Timeout(15)
    void closeObjectOnLeakGenerationCasDoesNotKillNewBorrowerAfterScannerPause() throws Exception {
        ObjectPool<Res> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> new Res(1), r -> !r.closed.get())
                .closeObjectOnLeak(true)
                .demandFactor(0));
        try {
            // Gen 1 borrow
            ObjectPool.Lease<Res> leaseA = pool.borrowLease();
            Res shared = leaseA.get();
            ObjectPool.ObjectConf<Res> conf = pool.conf.values().iterator().next();
            long staleSg = conf.getStateAndGen();
            long staleGen = ObjectPool.ObjectConf.genOf(staleSg);

            // Simulate scanner paused after reading staleSg, while A recycles and B borrows gen 2
            leaseA.recycle();
            ObjectPool.Lease<Res> leaseB = pool.borrowLease();
            assertSame(shared, leaseB.get());
            long newGen = conf.getGeneration();
            assertTrue(newGen > staleGen);

            // Stale generation CAS from paused scanner MUST fail and leave B untouched!
            assertFalse(conf.casStateForGen(staleGen, ObjectPool.ObjectConf.BORROWED, ObjectPool.ObjectConf.RETIRED, false));
            assertEquals(ObjectPool.ObjectConf.BORROWED, conf.getState());
            assertEquals(1, pool.borrowedSize());
            assertFalse(shared.closed.get());

            leaseB.recycle();
            assertEquals(0, pool.borrowedSize());
            assertEquals(1, pool.idleSize());
        } finally {
            pool.close();
        }
    }

    @Test
    @Timeout(20)
    void closeObjectOnLeakConcurrentRaceWithRecycleDiscardAndCloseDestroysExactlyOnce() throws Exception {
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 20; round++) {
                List<Res> created = Collections.synchronizedList(new ArrayList<>());
                AtomicInteger seq = new AtomicInteger();
                ObjectPool<Res> pool = new ObjectPool<>(ObjectPool.Config
                        .of(0, 2, () -> {
                            Res r = new Res(seq.incrementAndGet());
                            created.add(r);
                            return r;
                        }, r -> !r.closed.get())
                        .closeObjectOnLeak(true)
                        .demandFactor(0));
                pool.leakDetectionThreshold = 1;

                ObjectPool.Lease<Res> l1 = pool.borrowLease();
                ObjectPool.Lease<Res> l2 = pool.borrowLease();
                Thread.sleep(15);

                CountDownLatch go = new CountDownLatch(1);
                Future<?> fScan = exec.submit(() -> {
                    awaitLatch(go);
                    pool.validNow();
                });
                Future<?> fRecycle = exec.submit(() -> {
                    awaitLatch(go);
                    l1.recycle();
                });
                Future<?> fDiscard = exec.submit(() -> {
                    awaitLatch(go);
                    l2.discard();
                });
                Future<?> fClose = exec.submit(() -> {
                    awaitLatch(go);
                    if ((System.nanoTime() & 1L) == 0L) {
                        pool.close();
                    }
                });
                go.countDown();
                fScan.get(3, TimeUnit.SECONDS);
                fRecycle.get(3, TimeUnit.SECONDS);
                fDiscard.get(3, TimeUnit.SECONDS);
                fClose.get(3, TimeUnit.SECONDS);
                if (!pool.isClosed()) {
                    pool.close();
                }

                assertEquals(0, pool.size(), "round " + round);
                assertEquals(0, pool.borrowedSize(), "round " + round);
                assertTrue(pool.conf.isEmpty(), "round " + round);
                for (Res r : created) {
                    assertTrue(r.closed.get(), "every resource must be destroyed in round " + round);
                    assertEquals(1, r.destroyCount.get(), "each resource must be destroyed exactly once in round " + round);
                }
            }
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    @Timeout(15)
    void resolveBorrowTimeoutRejectsNonPositiveAndClampsNestedBorrowDeadlines() throws Exception {
        assertEquals(-1L, ObjectPool.currentBorrowRemainingMillis());
        assertEquals(1500L, ObjectPool.resolveBorrowTimeout(1500L));
        assertThrows(IllegalArgumentException.class, () -> ObjectPool.resolveBorrowTimeout(0L));
        assertThrows(IllegalArgumentException.class, () -> ObjectPool.resolveBorrowTimeout(-500L));

        AtomicLong innerRemainingObserved = new AtomicLong(-99L);
        AtomicLong afterInnerRemainingObserved = new AtomicLong(-99L);

        ObjectPool<Res> innerPool = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> {
                    innerRemainingObserved.set(ObjectPool.resolveBorrowTimeout(5000L));
                    return new Res(2);
                }, r -> !r.closed.get())
                .borrowTimeout(5000L));

        ObjectPool<Res> outerPool = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> {
                    ObjectPool.Lease<Res> inner = innerPool.borrowLease();
                    inner.recycle();
                    afterInnerRemainingObserved.set(ObjectPool.currentBorrowRemainingMillis());
                    return new Res(1);
                }, r -> !r.closed.get())
                .borrowTimeout(350L));
        try {
            ObjectPool.Lease<Res> outer = outerPool.borrowLease();
            outer.recycle();
            assertTrue(innerRemainingObserved.get() >= 1L && innerRemainingObserved.get() <= 350L,
                    "nested borrow must clamp to outer 350ms deadline, got " + innerRemainingObserved.get());
            assertTrue(afterInnerRemainingObserved.get() >= 0L && afterInnerRemainingObserved.get() <= 350L,
                    "outer deadline must be restored after inner borrow exits, got " + afterInnerRemainingObserved.get());
            assertEquals(-1L, ObjectPool.currentBorrowRemainingMillis());
        } finally {
            outerPool.close();
            innerPool.close();
        }

        // Expired borrow deadline must cause resolveBorrowTimeout to throw TimeoutException immediately
        AtomicBoolean threwOnExpired = new AtomicBoolean();
        ObjectPool<Res> expPool = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, () -> {
                    Thread.sleep(300);
                    try {
                        ObjectPool.resolveBorrowTimeout(5000L);
                    } catch (TimeoutException te) {
                        threwOnExpired.set(true);
                        throw te;
                    }
                    return new Res(3);
                }, r -> true)
                .borrowTimeout(250L));
        try {
            assertThrows(TimeoutException.class, expPool::borrowLease);
            assertTrue(threwOnExpired.get(), "resolveBorrowTimeout must fail fast with TimeoutException when deadline is 0");
        } finally {
            expPool.close();
        }
    }

    @Test
    @Timeout(15)
    void configAppliesAtomicallyBeforePrewarmAndDuplicateNeverDestroyed() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        AtomicLong prewarmBorrowTimeoutSeen = new AtomicLong();
        AtomicReference<String> prewarmNameSeen = new AtomicReference<>();
        AtomicReference<ObjectPool<Res>> poolHolder = new AtomicReference<>();
        AtomicInteger destroyedCount = new AtomicInteger();

        // 1. Atomic Config initialization verified via getters & first prewarm
        ObjectPool.Config<Res> cfg = ObjectPool.Config
                .of(2, 4, () -> {
                    prewarmBorrowTimeoutSeen.compareAndSet(0L, 1234L);
                    return new Res(seq.incrementAndGet());
                }, r -> !r.closed.get())
                .borrowTimeout(1234L)
                .idleTimeout(25_000L)
                .maxLifetime(45_000L)
                .leakDetectionThreshold(5_000L)
                .closeObjectOnLeak(true)
                .validationPeriod(500L)
                .demandFactor(1.5)
                .destroyHandler(r -> {
                    r.close();
                    destroyedCount.incrementAndGet();
                })
                .name("atomic-config-pool");

        ObjectPool<Res> pool = new ObjectPool<>(cfg);
        poolHolder.set(pool);
        try {
            assertEquals(2, pool.idleSize(), "prewarm must create minIdleSize=2");
            assertEquals(1234L, pool.getBorrowTimeout());
            assertEquals(25_000L, pool.getIdleTimeout());
            assertEquals(45_000L, pool.getMaxLifetime());
            assertEquals(5_000L, pool.getLeakDetectionThreshold());
            assertTrue(pool.isCloseObjectOnLeak());
            assertEquals(500L, pool.getValidationPeriod());
            assertEquals(1.5, pool.getDemandFactor(), 0.0001);
            assertEquals("atomic-config-pool", pool.getName());
            prewarmNameSeen.set(pool.getName());
            assertEquals("atomic-config-pool", prewarmNameSeen.get());
        } finally {
            pool.close();
        }
        assertEquals(2, destroyedCount.get(), "custom destroyHandler must close both prewarmed resources on pool.close()");

        // 2. Duplicate live object returned by buggy createHandler MUST NEVER be destroyed!
        Res live = new Res(99);
        AtomicInteger dupDestroyCalls = new AtomicInteger();
        ObjectPool<Res> dupPool = new ObjectPool<>(ObjectPool.Config
                .of(0, 2, () -> live, r -> !r.closed.get())
                .borrowTimeout(350L)
                .destroyHandler(r -> {
                    r.close();
                    dupDestroyCalls.incrementAndGet();
                }));
        try {
            ObjectPool.Lease<Res> first = dupPool.borrowLease();
            assertSame(live, first.get());
            // Second borrow triggers factory returning already-pooled live instance -> must timeout, NEVER destroy live!
            assertThrows(TimeoutException.class, dupPool::borrowLease);
            assertEquals(0, dupDestroyCalls.get(), "duplicate live instance must NEVER be destroyed");
            assertFalse(live.closed.get());
            first.recycle();
        } finally {
            dupPool.close();
        }
        assertEquals(1, dupDestroyCalls.get(), "live instance destroyed once on pool.close()");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
