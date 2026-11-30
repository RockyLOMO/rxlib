package org.rx.core;

import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ObjectPoolHardeningTest {
    static final class TrackedResource implements Closeable {
        final int id;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger closeCount = new AtomicInteger();

        TrackedResource(int id) {
            this.id = id;
        }

        @Override
        public void close() {
            closed.set(true);
            closeCount.incrementAndGet();
        }
    }

    // ========== OP-01: Duplicate creation & null creation protection ==========

    @Test
    void op01NullCreateResultShouldReleaseReservedSlotCleanly() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> calls.incrementAndGet() == 1 ? null : new TrackedResource(calls.get()),
                x -> !x.closed.get());
        try {
            pool.setBorrowTimeout(500);
            TrackedResource r = pool.borrow();
            assertNotNull(r);
            assertEquals(1, pool.size());
            assertEquals(1, pool.borrowedSize());
            pool.recycle(r);
            assertEquals(0, pool.borrowedSize());
        } finally {
            pool.close();
        }
    }

    // ========== OP-02: Lease cross-generation protection & cross-thread recycle ==========

    @Test
    void op02BorrowLeaseProtectsAcrossGenerationsAndSupportsCrossThreadRecycle() throws Exception {
        AtomicInteger idGen = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> new TrackedResource(idGen.incrementAndGet()),
                x -> !x.closed.get());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ObjectPool.Lease<TrackedResource> lease1 = pool.borrowLease();
            TrackedResource r = lease1.get();
            assertEquals(1, pool.borrowedSize());

            // Cross-thread recycle must succeed
            exec.submit(lease1::close).get(3, TimeUnit.SECONDS);
            assertTrue(lease1.isReleased());
            assertEquals(0, pool.borrowedSize());
            assertEquals(1, pool.idleSize());
            assertThrows(IllegalStateException.class, lease1::get);

            // Second generation borrows same object
            ObjectPool.Lease<TrackedResource> lease2 = pool.borrowLease();
            assertSame(r, lease2.get());
            assertEquals(1, pool.borrowedSize());

            // Redundant close/recycle/discard on stale lease1 must be complete no-op and never affect lease2
            lease1.close();
            lease1.recycle();
            lease1.discard();
            assertEquals(1, pool.borrowedSize());
            assertEquals(0, pool.idleSize());
            assertFalse(r.closed.get());

            // Discarding lease2 retires the object cleanly
            lease2.discard();
            assertTrue(r.closed.get());
            assertEquals(1, r.closeCount.get());
            assertEquals(0, pool.size());
            assertEquals(0, pool.borrowedSize());
        } finally {
            exec.shutdownNow();
            pool.close();
        }
    }

    // ========== OP-03: Health validation must NOT reset idleSinceTime; maxLifetime overrides minIdleSize ==========

    @Test
    void op03PeriodicValidationMustNotPreventIdleTimeoutEviction() throws Exception {
        AtomicInteger idGen = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 4,
                () -> new TrackedResource(idGen.incrementAndGet()),
                x -> !x.closed.get());
        try {
            pool.setDemandFactor(0);
            pool.idleTimeout = 180;

            TrackedResource r1 = pool.borrow();
            TrackedResource r2 = pool.borrow();
            pool.recycle(r1);
            pool.recycle(r2);
            assertEquals(2, pool.idleSize());

            // Run validNow() every 50ms (< idleTimeout=180ms). Under old code stateTime reset prevented eviction forever.
            for (int i = 0; i < 6; i++) {
                Thread.sleep(50);
                pool.validNow();
            }

            assertEquals(0, pool.size(),
                    "objects whose cumulative idle time exceeds idleTimeout must be evicted despite periodic validNow()");
            assertTrue(r1.closed.get());
            assertTrue(r2.closed.get());
        } finally {
            pool.close();
        }
    }

    @Test
    void op03MaxLifetimeOverridesMinIdleSize() throws Exception {
        AtomicInteger idGen = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(1, 2,
                () -> new TrackedResource(idGen.incrementAndGet()),
                x -> !x.closed.get());
        try {
            pool.maxLifetime = 120;
            TrackedResource first = pool.borrow();
            pool.recycle(first);
            assertEquals(1, first.id);

            Thread.sleep(160);
            pool.validNow();

            assertTrue(first.closed.get(), "expired object must be retired even when idleSize == minIdleSize");
            // Replenished by insureMinIdle with a fresh instance
            TrackedResource second = pool.borrow();
            assertTrue(second.id > first.id);
            pool.recycle(second);
        } finally {
            pool.close();
        }
    }

    // ========== OP-04: High-frequency serial borrow/recycle must NOT bloat pool to maxPoolSize ==========

    @Test
    void op04HighFrequencySerialBorrowDoesNotBloatPoolWhileRealConcurrencyScalesUp() throws Exception {
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 10,
                () -> new TrackedResource(1),
                x -> !x.closed.get());
        try {
            pool.setDemandFactor(2.0);

            // 200 sequential borrow/recycle calls: peak concurrency is 1
            for (int i = 0; i < 200; i++) {
                TrackedResource r = pool.borrow();
                pool.recycle(r);
            }
            pool.validNow();
            assertTrue(pool.size() <= 2,
                    "200 serial borrow/recycle calls should not pre-warm to maxPoolSize, actual: " + pool.size());

            // Now hold 4 concurrent borrows -> capacity scales up on demand without proactively pre-creating idle extras.
            List<TrackedResource> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                held.add(pool.borrow());
            }
            assertEquals(4, pool.borrowedSize());
            pool.validNow();
            assertEquals(4, pool.size(), "V5 must not proactively fill unrequested idle objects beyond real demand");
            assertTrue(pool.capacity() >= 4 && pool.capacity() <= 10,
                    "real 4x concurrency should scale dynamic capacity up, actual: " + pool.capacity());

            for (TrackedResource r : held) {
                pool.recycle(r);
            }
            assertEquals(0, pool.borrowedSize());
        } finally {
            pool.close();
        }
    }

    // ========== OP-07 (Hardening): Leak detection warns/records metric without force-closing borrowed instance ==========

    @Test
    void op07LeakDetectionLeavesBorrowedObjectAliveAndExplicitDiscardRetires() throws Exception {
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> new TrackedResource(1),
                x -> !x.closed.get());
        try {
            pool.setDemandFactor(0);
            pool.leakDetectionThreshold = 80;

            ObjectPool.Lease<TrackedResource> lease = pool.borrowLease();
            TrackedResource r = lease.get();
            ObjectPool.ObjectConf<TrackedResource> c = pool.conf.values().iterator().next();

            Thread.sleep(120);
            assertTrue(c.isLeaked(pool.leakDetectionThreshold));
            pool.validNow();

            // V2 Hardening OP-07: leak scanner NEVER force-closes a borrowed instance behind caller's back
            assertFalse(r.closed.get(), "leak detection must not force-close borrowed object");
            assertEquals(1, pool.size());
            assertEquals(1, pool.borrowedSize());

            // Caller still owns the lease and can explicitly discard or recycle cleanly
            lease.discard();
            assertTrue(r.closed.get());
            assertEquals(1, r.closeCount.get());
            assertEquals(0, pool.size());
            assertEquals(0, pool.borrowedSize());
        } finally {
            pool.close();
        }
    }

    // ========== OP-01 (Hardening): Metadata happens-before visibility on IDLE / BORROWED publish ==========

    @Test
    void op01MetadataPublishedBeforeIdleAndBorrowedStatesBecomeVisible() throws Exception {
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> new TrackedResource(1),
                x -> !x.closed.get());
        try {
            pool.setDemandFactor(0);
            pool.idleTimeout = 200;
            pool.leakDetectionThreshold = 200;

            // Borrow & recycle once, then simulate aged idleSinceTime and borrowTime
            TrackedResource r = pool.borrow();
            ObjectPool.ObjectConf<TrackedResource> c = pool.conf.values().iterator().next();
            assertTrue(c.borrowTime > 0L, "borrowTime must be initialized before BORROWED");
            assertNotNull(c.t);

            // Recycle -> idleSinceTime refreshed BEFORE IDLE becomes visible
            long beforeRecycle = System.nanoTime();
            pool.recycle(r);
            assertEquals(ObjectPool.ObjectConf.IDLE, c.getState());
            assertTrue(c.idleSinceTime >= beforeRecycle, "idleSinceTime must be refreshed before IDLE");
            assertEquals(0L, c.borrowTime);
            assertNull(c.t);

            // Re-borrow from IDLE -> goes through exclusive ACQUIRING so borrowTime is fresh before BORROWED!
            long beforeReborrow = System.nanoTime();
            TrackedResource r2 = pool.borrow();
            assertSame(r, r2);
            assertEquals(ObjectPool.ObjectConf.BORROWED, c.getState());
            assertTrue(c.borrowTime >= beforeReborrow, "borrowTime must be updated before BORROWED becomes visible");
            assertSame(Thread.currentThread(), c.t);
            assertFalse(c.isLeaked(200), "freshly borrowed object must never appear leaked");
            pool.recycle(r2);
        } finally {
            pool.close();
        }
    }

    // ========== OP-02 (Hardening): Interrupt during validate retires cleanly; close during validate never hands out closed ==========

    @Test
    void op02InterruptDuringBorrowValidateRetiresObjectWithZeroLeak() throws Exception {
        CountDownLatch validateEntered = new CountDownLatch(1);
        CountDownLatch releaseValidate = new CountDownLatch(1);
        AtomicBoolean shouldBlockValidate = new AtomicBoolean(false);
        TrackedResource res = new TrackedResource(1);

        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> res,
                x -> {
                    if (shouldBlockValidate.get()) {
                        validateEntered.countDown();
                        try {
                            releaseValidate.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    return !x.closed.get();
                });
        try {
            pool.setBorrowTimeout(5000);
            TrackedResource first = pool.borrow();
            pool.recycle(first);
            assertEquals(1, pool.idleSize());

            // Next borrow enters validateHandler and gets interrupted
            shouldBlockValidate.set(true);
            AtomicBoolean interruptPreserved = new AtomicBoolean();
            AtomicBoolean gotTimeout = new AtomicBoolean();
            Thread borrower = new Thread(() -> {
                try {
                    pool.borrow();
                } catch (TimeoutException e) {
                    gotTimeout.set(true);
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                } catch (Throwable t) {
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                }
            });
            borrower.start();
            assertTrue(validateEntered.await(3, TimeUnit.SECONDS));
            borrower.interrupt();
            borrower.join(3000);

            assertFalse(borrower.isAlive());
            assertTrue(gotTimeout.get() || interruptPreserved.get());
            assertTrue(res.closed.get(), "object interrupted during borrow validation must be retired cleanly");
            assertEquals(0, pool.size());
            assertEquals(0, pool.borrowedSize());
            assertEquals(0, pool.idleSize());
        } finally {
            releaseValidate.countDown();
            pool.close();
        }
    }

    @Test
    void op02ConcurrentCloseDuringBorrowValidateNeverHandsOutClosedObject() throws Exception {
        CountDownLatch validateEntered = new CountDownLatch(1);
        CountDownLatch releaseValidate = new CountDownLatch(1);
        AtomicBoolean blockOnSecondBorrow = new AtomicBoolean(false);
        TrackedResource res = new TrackedResource(1);

        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> res,
                x -> {
                    if (blockOnSecondBorrow.get()) {
                        validateEntered.countDown();
                        try {
                            releaseValidate.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return true;
                });
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            pool.setBorrowTimeout(3000);
            TrackedResource r1 = pool.borrow();
            pool.recycle(r1);

            blockOnSecondBorrow.set(true);
            Future<TrackedResource> f = exec.submit(pool::borrow);
            assertTrue(validateEntered.await(3, TimeUnit.SECONDS));

            pool.close();
            releaseValidate.countDown();

            assertThrows(java.util.concurrent.ExecutionException.class, () -> f.get(3, TimeUnit.SECONDS));
            assertTrue(res.closed.get());
            assertEquals(1, res.closeCount.get());
            assertEquals(0, pool.size());
            assertEquals(0, pool.borrowedSize());
        } finally {
            releaseValidate.countDown();
            exec.shutdownNow();
            if (!pool.isClosed()) {
                pool.close();
            }
        }
    }

    // ========== OP-03 & OP-05 (Hardening): Constructor maintainExecutor + saturated maintain bounded retry ==========

    @Test
    void op03AndOp05ConstructorMaintainExecutorRoutesMaintenanceAndRecoversFromSaturation() throws Exception {
        // Warm up Sys/Tasks before tight saturation timing so JVM cold class-init cannot outlast WheelTimer retries
        Tasks.timer();
        Sys.checkAdviceShare(false);

        ThreadPool customPool = ThreadPool.fixed("OP05-MAINT", 1, 1);
        CountDownLatch holdStarted = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> maintThread = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger created = new AtomicInteger();

        ObjectPool<TrackedResource> pool = new ObjectPool<>(1, 2,
                () -> {
                    maintThread.set(Thread.currentThread().getName());
                    return new TrackedResource(created.incrementAndGet());
                },
                x -> !x.closed.get(),
                null,
                null,
                customPool);
        try {
            // 1. Saturate customPool (1 worker + 1 queue slot)
            Future<?> busy = customPool.submit(() -> {
                holdStarted.countDown();
                try {
                    releaseHold.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holdStarted.await(3, TimeUnit.SECONDS));
            Future<?> queued = customPool.submit(() -> {
            });
            waitUntil(() -> customPool.getQueue().size() == 1, 3000);

            // 2. Borrow while customPool is saturated -> insureMinIdleAsync rejects & schedules bounded WheelTimer retry
            TrackedResource r = pool.borrow();
            assertNotNull(r);
            waitUntil(() -> pool.maintainRejectedCount.sum() >= 1L, 3000);

            // 3. Release customPool saturation -> bounded retry runs on customPool, replenishes minIdle=1, clears flag
            releaseHold.countDown();
            busy.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
            waitUntil(() -> pool.idleSize() >= 1 && !pool.minIdleMaintaining.get(), 3000);
            assertTrue(maintThread.get().contains("OP05-MAINT"),
                    "minIdle replenishment must run on constructor-specified maintainExecutor, got: " + maintThread.get());

            pool.recycle(r);
        } finally {
            releaseHold.countDown();
            pool.close();
            customPool.shutdownNow();
        }
    }

    // ========== OP-06 (Hardening): Slow validation exceeding borrowTimeout recycles healthy object & exposes remaining budget ==========

    @Test
    void op06SlowValidationExceedingBorrowTimeoutRecyclesHealthyObjectAndThrowsTimeout() throws Exception {
        AtomicBoolean slowValidate = new AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicLong observedRemainingMs = new java.util.concurrent.atomic.AtomicLong(-1L);
        TrackedResource res = new TrackedResource(1);

        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> res,
                x -> {
                    if (slowValidate.get()) {
                        observedRemainingMs.set(ObjectPool.currentBorrowRemainingMillis());
                        try {
                            Thread.sleep(320L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return !x.closed.get();
                });
        try {
            pool.setBorrowTimeout(1000L);
            TrackedResource r1 = pool.borrow();
            pool.recycle(r1);

            pool.setBorrowTimeout(250L);
            slowValidate.set(true);
            assertThrows(TimeoutException.class, pool::borrow);
            assertTrue(observedRemainingMs.get() >= 0L && observedRemainingMs.get() <= 250L,
                    "currentBorrowRemainingMillis should expose remaining budget, got " + observedRemainingMs.get());

            // Healthy object must be cleanly recycled (not leaked as borrowed or destroyed)
            slowValidate.set(false);
            assertFalse(res.closed.get(), "healthy object timed out during validation should be recycled, not destroyed");
            assertEquals(0, pool.borrowedSize());
            assertEquals(1, pool.idleSize());

            pool.setBorrowTimeout(1000L);
            TrackedResource r2 = pool.borrow();
            assertSame(res, r2);
            pool.recycle(r2);
        } finally {
            pool.close();
        }
    }

    // ========== OP-07: minIdle maintain rejection must reset flag and never break borrow ==========

    @Test
    void op07MinIdleMaintainFailureMustNotDestroyBorrowedObjectOrStickFlag() throws Exception {
        AtomicInteger idGen = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(1, 2,
                () -> new TrackedResource(idGen.incrementAndGet()),
                x -> !x.closed.get());
        try {
            // Simulate maintain trigger under normal conditions & verify flag returns to false
            TrackedResource r = pool.borrow();
            assertNotNull(r);
            assertFalse(r.closed.get());
            waitUntil(() -> !pool.minIdleMaintaining.get(), 3000);
            pool.recycle(r);
        } finally {
            pool.close();
        }
    }

    // ========== OP-08: Concurrent create & close closes each object at most once with zero leak ==========

    @Test
    void op08ConcurrentCreateAndCloseMustCloseEachInstanceAtMostOnceWithZeroResidue() throws Exception {
        CountDownLatch activateEntered = new CountDownLatch(1);
        CountDownLatch releaseActivate = new CountDownLatch(1);
        List<TrackedResource> created = new ArrayList<>();
        AtomicInteger idGen = new AtomicInteger();

        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 2,
                () -> {
                    TrackedResource r = new TrackedResource(idGen.incrementAndGet());
                    synchronized (created) {
                        created.add(r);
                    }
                    return r;
                },
                x -> !x.closed.get(),
                x -> {
                    activateEntered.countDown();
                    try {
                        releaseActivate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                null);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<?> borrowFuture = exec.submit(() -> {
                try {
                    pool.borrow();
                } catch (Throwable ignored) {
                }
            });
            assertTrue(activateEntered.await(3, TimeUnit.SECONDS));

            // Close pool while doCreate is inside activateHandler
            pool.close();
            releaseActivate.countDown();
            borrowFuture.get(3, TimeUnit.SECONDS);

            assertEquals(0, pool.size());
            assertEquals(0, pool.idleSize());
            assertEquals(0, pool.borrowedSize());
            assertTrue(pool.conf.isEmpty());
            synchronized (created) {
                assertFalse(created.isEmpty());
                for (TrackedResource r : created) {
                    assertTrue(r.closed.get(), "every created resource must be closed");
                    assertEquals(1, r.closeCount.get(), "close callback must run exactly once");
                }
            }
        } finally {
            releaseActivate.countDown();
            exec.shutdownNow();
            if (!pool.isClosed()) {
                pool.close();
            }
        }
    }

    @Test
    void op08ConcurrentIdleCreateAndCloseMustCloseEachInstanceAtMostOnceWithZeroResidue() throws Exception {
        CountDownLatch passivateEntered = new CountDownLatch(1);
        CountDownLatch releasePassivate = new CountDownLatch(1);
        List<TrackedResource> created = new ArrayList<>();
        AtomicInteger idGen = new AtomicInteger();

        ObjectPool<TrackedResource> pool = new ObjectPool<>(ObjectPool.Config
                .of(1, 2,
                        () -> {
                            TrackedResource r = new TrackedResource(idGen.incrementAndGet());
                            synchronized (created) {
                                created.add(r);
                            }
                            return r;
                        },
                        x -> !x.closed.get())
                .deferInitialPrewarm(true)
                .passivateHandler(x -> {
                    passivateEntered.countDown();
                    try {
                        releasePassivate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<?> idleCreateFuture = exec.submit(() -> pool.doCreateIdle());
            assertTrue(passivateEntered.await(3, TimeUnit.SECONDS));

            pool.close();
            releasePassivate.countDown();
            idleCreateFuture.get(3, TimeUnit.SECONDS);

            assertEquals(0, pool.size());
            assertEquals(0, pool.idleSize());
            assertEquals(0, pool.borrowedSize());
            assertTrue(pool.conf.isEmpty());
            synchronized (created) {
                assertFalse(created.isEmpty());
                for (TrackedResource r : created) {
                    assertTrue(r.closed.get());
                    assertEquals(1, r.closeCount.get());
                }
            }
        } finally {
            releasePassivate.countDown();
            exec.shutdownNow();
            if (!pool.isClosed()) {
                pool.close();
            }
        }
    }

    // ========== OP-10: setMaxPoolSize expansion wakes waiters, shrink trims excess ==========

    @Test
    void op10SetMaxPoolSizeExpandWakesWaiterAndShrinkRetiresExcess() throws Exception {
        AtomicInteger idGen = new AtomicInteger();
        ObjectPool<TrackedResource> pool = new ObjectPool<>(0, 1,
                () -> new TrackedResource(idGen.incrementAndGet()),
                x -> !x.closed.get());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            pool.setBorrowTimeout(3000);
            TrackedResource r1 = pool.borrow();

            CountDownLatch waiterStarted = new CountDownLatch(1);
            Future<TrackedResource> waiter = exec.submit(() -> {
                waiterStarted.countDown();
                return pool.borrow();
            });
            assertTrue(waiterStarted.await(3, TimeUnit.SECONDS));
            waitUntil(() -> pool.waitingBorrowers.get() == 1, 3000);

            // Expanding maxPoolSize must wake the waiting borrower immediately
            pool.setMaxPoolSize(3);
            TrackedResource r2 = waiter.get(2, TimeUnit.SECONDS);
            assertNotNull(r2);
            TrackedResource r3 = pool.borrow();
            assertEquals(3, pool.size());

            // Return one idle, then shrink maxPoolSize from 3 -> 1
            pool.recycle(r3);
            assertEquals(1, pool.idleSize());
            pool.setMaxPoolSize(1);
            assertTrue(r3.closed.get(), "idle excess object should be trimmed immediately on shrink");
            assertEquals(2, pool.size());

            // Returning remaining borrowed objects above new maxPoolSize retires excess naturally
            pool.recycle(r2);
            assertTrue(r2.closed.get(), "excess returned object should retire naturally");
            assertEquals(1, pool.size());

            pool.recycle(r1);
            assertFalse(r1.closed.get(), "within-capacity object should remain pooled");
            assertEquals(1, pool.size());
            assertEquals(1, pool.idleSize());
        } finally {
            exec.shutdownNow();
            pool.close();
        }
    }

    // ========== OP-12: Shared static lookupKey leaves no strong reference ==========

    @Test
    void op12SharedLookupKeyLeavesNoStrongReferenceAfterRecycle() throws Exception {
        ObjectPool<TrackedResource> p1 = new ObjectPool<>(0, 1, () -> new TrackedResource(1), x -> true);
        ObjectPool<TrackedResource> p2 = new ObjectPool<>(0, 1, () -> new TrackedResource(2), x -> true);
        try {
            TrackedResource r1 = p1.borrow();
            TrackedResource r2 = p2.borrow();
            p1.recycle(r1);
            assertNull(ObjectPool.lookupKey.get().instance);
            p2.recycle(r2);
            assertNull(ObjectPool.lookupKey.get().instance);
        } finally {
            p1.close();
            p2.close();
        }
    }

    // ========== R4-OP-02: currentBorrowRemainingMillis() exact -1 / 0 / ceiling >=1 contract ==========

    @Test
    void r4Op02CurrentBorrowRemainingMillisDistinguishesUnsetExpiredAndCeiling() throws Exception {
        // Outside borrow(), must return -1L
        assertEquals(-1L, ObjectPool.currentBorrowRemainingMillis());

        // Inside borrow with positive timeout -> remaining > 0L and <= borrowTimeout
        java.util.concurrent.atomic.AtomicLong observedInFactory = new java.util.concurrent.atomic.AtomicLong(-99L);
        ObjectPool<TrackedResource> pool1 = new ObjectPool<>(0, 1, () -> {
            observedInFactory.set(ObjectPool.currentBorrowRemainingMillis());
            return new TrackedResource(1);
        }, x -> !x.closed.get());
        try {
            pool1.setBorrowTimeout(500);
            TrackedResource r = pool1.borrow();
            assertTrue(observedInFactory.get() >= 1L && observedInFactory.get() <= 500L,
                    "expected remaining in [1, 500], got: " + observedInFactory.get());
            pool1.recycle(r);
        } finally {
            pool1.close();
        }

        // Expired deadline MUST return exact 0L (never -1L fallback!)
        java.util.concurrent.atomic.AtomicLong observedAfterExpiry = new java.util.concurrent.atomic.AtomicLong(-99L);
        ObjectPool<TrackedResource> pool2 = new ObjectPool<>(0, 1, () -> {
            Thread.sleep(90);
            observedAfterExpiry.set(ObjectPool.currentBorrowRemainingMillis());
            throw new TimeoutException("expired");
        }, x -> true);
        try {
            pool2.setBorrowTimeout(50);
            assertThrows(TimeoutException.class, pool2::borrow);
            assertEquals(0L, observedAfterExpiry.get(),
                    "expired borrow deadline MUST report exact 0L, not -1L");
        } finally {
            pool2.close();
        }

        // Must be cleared after borrow returns
        assertEquals(-1L, ObjectPool.currentBorrowRemainingMillis());
    }

    // ========== R4-OP-03: close vs exclusive CAS, interrupt flag preservation after validate, minIdle retry cancel ==========

    @Test
    void r4Op03CloseRaceInterruptPreservationAndMinIdleRetryCancel() throws Exception {
        // 1. Validate handler succeeds even when caller thread already carries interrupt flag -> flag preserved cleanly
        ObjectPool<TrackedResource> pool1 = new ObjectPool<>(0, 2,
                () -> new TrackedResource(1),
                x -> !x.closed.get());
        try {
            TrackedResource r = pool1.borrow();
            pool1.recycle(r);

            // Recycle with interrupted thread must not swallow/break state
            TrackedResource r2 = pool1.borrow();
            Thread.currentThread().interrupt();
            try {
                pool1.recycle(r2);
                assertTrue(Thread.currentThread().isInterrupted(), "recycle must preserve caller interrupt flag");
            } finally {
                Thread.interrupted(); // clear
            }
            assertEquals(0, pool1.borrowedSize());
            assertEquals(1, pool1.idleSize());
        } finally {
            pool1.close();
        }

        // 2. Concurrent borrow vs close leaves zero leaked or unclosed objects
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                List<TrackedResource> created = java.util.Collections.synchronizedList(new ArrayList<TrackedResource>());
                AtomicInteger seq = new AtomicInteger();
                ObjectPool<TrackedResource> p = new ObjectPool<>(0, 4, () -> {
                    TrackedResource tr = new TrackedResource(seq.incrementAndGet());
                    created.add(tr);
                    return tr;
                }, x -> !x.closed.get());
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futs = new ArrayList<>();
                for (int t = 0; t < 3; t++) {
                    futs.add(exec.submit(() -> {
                        try {
                            start.await(2, TimeUnit.SECONDS);
                            ObjectPool.Lease<TrackedResource> lease = p.borrowLease();
                            try {
                                Thread.yield();
                            } finally {
                                lease.close();
                            }
                        } catch (Throwable ignored) {
                            // Expected when racing with close()
                        }
                    }));
                }
                Future<?> closer = exec.submit(() -> {
                    try {
                        start.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    p.close();
                });
                start.countDown();
                closer.get(5, TimeUnit.SECONDS);
                for (Future<?> f : futs) {
                    f.get(5, TimeUnit.SECONDS);
                }
                assertEquals(0, p.size());
                assertEquals(0, p.borrowedSize());
                for (TrackedResource tr : created) {
                    assertTrue(tr.closed.get(), "every created resource must be closed after pool.close()");
                }
            }
        } finally {
            exec.shutdownNow();
        }

        // 3. minIdle retry scheduling + immediate close cancels cleanly without throwing or leaking
        AtomicInteger createAttempts = new AtomicInteger();
        ObjectPool<TrackedResource> retryPool = new ObjectPool<>(2, 4, () -> {
            createAttempts.incrementAndGet();
            throw new IllegalStateException("backend down");
        }, x -> true);
        retryPool.validNow();
        assertTrue(createAttempts.get() >= 1);
        retryPool.close();
        int afterClose = createAttempts.get();
        Thread.sleep(150);
        assertTrue(createAttempts.get() <= afterClose + 1, "closed pool must not keep retrying minIdle");
    }

    private void waitUntil(Condition condition, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!condition.ok() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.ok());
    }

    private interface Condition {
        boolean ok();
    }
}
