package org.rx.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.exception.InvalidException;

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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V5 dynamic admission capacity, resource pressure response, optional byte estimation,
 * non-blocking tryBorrowLease, and R6-08 Lease visibility tests.
 */
public class ObjectPoolV5DynamicCapacityTest {
    static final class Item implements AutoCloseable {
        final int id;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger closeCount = new AtomicInteger();

        Item(int id) {
            this.id = id;
        }

        @Override
        public void close() {
            closed.set(true);
            closeCount.incrementAndGet();
        }
    }

    static final class MutablePressure implements ResourcePressure {
        volatile Level memoryLevel = Level.NORMAL;
        volatile double memoryRatio = 0.30D;
        volatile long budgetBytes = 64L * 1024L * 1024L;
        volatile Level cpuLevel = Level.NORMAL;
        volatile double cpuUtil = 0.20D;
        volatile long ageOffsetNanos = 0L;

        @Override
        public Snapshot snapshot() {
            long ts = System.nanoTime() - ageOffsetNanos;
            return Snapshot.forTest(memoryLevel, memoryRatio, budgetBytes, cpuLevel, cpuUtil, ts);
        }
    }

    @Test
    void configBoundsRejectInvalidAndNeverRaiseExplicitMax() {
        assertThrows(InvalidException.class, () -> new ObjectPool<>(3, 2, Object::new, x -> true),
                "minIdleSize > maxPoolSize must be rejected instead of raising maxPoolSize");
        assertThrows(InvalidException.class, () -> new ObjectPool<>(0, 0, Object::new, x -> true));
        assertThrows(InvalidException.class, () -> new ObjectPool<>(-1, 5, Object::new, x -> true));
        assertThrows(InvalidException.class, () -> new ObjectPool<>(ObjectPool.Config
                .of(0, 5, Object::new, x -> true).idleTimeout(-1L)));
        assertThrows(InvalidException.class, () -> new ObjectPool<>(ObjectPool.Config
                .of(0, 5, Object::new, x -> true).estimatedObjectBytes(-1L)));
        assertThrows(InvalidException.class, () -> new ObjectPool<>(ObjectPool.Config
                .of(0, 5, Object::new, x -> true).demandFactor(Double.NaN)));
        assertThrows(InvalidException.class, () -> new ObjectPool<>(ObjectPool.Config
                .of(0, 5, Object::new, x -> true).demandFactor(Double.POSITIVE_INFINITY)));

        // Sub-10s idleTimeout and 0 idleTimeout are now respected without 10s clamp.
        ObjectPool<Object> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 1, Object::new, x -> true)
                .idleTimeout(1500L));
        try {
            assertEquals(1500L, pool.getIdleTimeout());
            pool.setIdleTimeout(0L);
            assertEquals(0L, pool.getIdleTimeout());
            assertThrows(InvalidException.class, () -> pool.setIdleTimeout(-10L));
            assertThrows(InvalidException.class, () -> pool.setMinIdleSize(2),
                    "setMinIdleSize > maxPoolSize must be rejected");
            assertEquals(1, pool.getMaxPoolSize());
        } finally {
            pool.close();
        }
    }

    @Test
    void hugeMaxPoolSizeWithZeroDemandStaysAtZeroCapacityAndFirstBorrowGrowsImmediately() throws Exception {
        MutablePressure pressure = new MutablePressure();
        AtomicInteger created = new AtomicInteger();
        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 10_000, () -> new Item(created.incrementAndGet()), x -> !x.closed.get())
                .validationPeriod(60_000L)
                .resourcePressure(pressure)
                .name("v5-huge-max"));
        try {
            assertEquals(0, pool.capacity());
            assertEquals(0, pool.size());

            // Even after multiple maintenance ticks with zero demand, capacity stays 0.
            pool.validNow();
            pool.validNow();
            assertEquals(0, pool.capacity());
            assertEquals(0, pool.size());
            assertEquals(0, created.get());

            // First borrow MUST grow capacity immediately without waiting for 60s validationPeriod.
            long start = System.nanoTime();
            ObjectPool.Lease<Item> lease = pool.borrowLease();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 2000L, "first borrow must not wait for validation tick, took " + elapsedMs + "ms");
            assertTrue(pool.capacity() >= 1 && pool.capacity() <= 4, "capacity should grow conservatively, got " + pool.capacity());
            assertEquals(1, pool.size());
            assertEquals(1, created.get());
            lease.recycle();
        } finally {
            pool.close();
        }
    }

    @Test
    @Timeout(15)
    void concurrentBurstCoalescesGrowthWithoutExplodingToMaxPoolSize() throws Exception {
        MutablePressure pressure = new MutablePressure();
        AtomicInteger created = new AtomicInteger();
        AtomicInteger maxObservedInFlight = new AtomicInteger();
        AtomicInteger activeCreates = new AtomicInteger();

        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 128, () -> {
                    int now = activeCreates.incrementAndGet();
                    maxObservedInFlight.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(60);
                    } finally {
                        activeCreates.decrementAndGet();
                    }
                    return new Item(created.incrementAndGet());
                }, x -> !x.closed.get())
                .borrowTimeout(5000L)
                .resourcePressure(pressure)
                .name("v5-burst"));

        ExecutorService exec = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ObjectPool.Lease<Item>>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(exec.submit(() -> {
                    go.await();
                    return pool.borrowLease();
                }));
            }
            go.countDown();
            List<ObjectPool.Lease<Item>> leases = new ArrayList<>();
            for (Future<ObjectPool.Lease<Item>> f : futures) {
                leases.add(f.get(5, TimeUnit.SECONDS));
            }
            assertEquals(16, leases.size());
            assertTrue(pool.capacity() < 64,
                    "16-thread burst must not jump straight to maxPoolSize=128, cap=" + pool.capacity());
            assertTrue(maxObservedInFlight.get() <= 8,
                    "per-pool in-flight creates must stay bounded <= 8, max=" + maxObservedInFlight.get());
            for (ObjectPool.Lease<Item> lease : leases) {
                lease.recycle();
            }
        } finally {
            exec.shutdownNow();
            pool.close();
        }
    }

    @Test
    void criticalMemoryDeniesNewCreatesAllowsIdleReuseAndProtectsBorrowedObjects() throws Exception {
        MutablePressure pressure = new MutablePressure();
        AtomicInteger created = new AtomicInteger();
        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(1, 8, () -> new Item(created.incrementAndGet()), x -> !x.closed.get())
                .demandFactor(0)
                .borrowTimeout(350L)
                .resourcePressure(pressure)
                .name("v5-critical"));
        try {
            // Borrow two objects under NORMAL pressure.
            ObjectPool.Lease<Item> l1 = pool.borrowLease();
            ObjectPool.Lease<Item> l2 = pool.borrowLease();
            assertEquals(2, pool.borrowedSize());
            l2.recycle();
            assertEquals(1, pool.idleSize());

            // Flip to CRITICAL memory pressure.
            pressure.memoryLevel = ResourcePressure.Level.CRITICAL;
            pressure.memoryRatio = 0.94D;

            // Existing idle object MUST still be borrowable (both tryBorrowLease & borrowLease)!
            ObjectPool.Lease<Item> reused = pool.tryBorrowLease();
            assertNotNull(reused, "existing idle object must remain borrowable under CRITICAL pressure");
            assertEquals(2, pool.borrowedSize());
            assertEquals(0, pool.idleSize());

            // Third borrow needs new creation -> MUST be denied under CRITICAL pressure (times out without creating).
            int createdBefore = created.get();
            assertThrows(TimeoutException.class, pool::borrowLease);
            assertEquals(createdBefore, created.get(), "CRITICAL memory must deny new object creation");
            assertTrue(pool.pressureSuppressedCount() > 0L);

            // Running validNow under CRITICAL shrinks capacity without killing already-borrowed objects!
            pool.validNow();
            assertFalse(l1.get().closed.get(), "CRITICAL shrink must NEVER kill borrowed objects");
            assertFalse(reused.get().closed.get(), "CRITICAL shrink must NEVER kill borrowed objects");
            assertTrue(l1.isValid());
            assertTrue(reused.isValid());

            // Recover to NORMAL pressure -> new borrows succeed again.
            pressure.memoryLevel = ResourcePressure.Level.NORMAL;
            pressure.memoryRatio = 0.35D;
            ObjectPool.Lease<Item> l3 = pool.borrowLease();
            assertNotNull(l3);

            l1.recycle();
            reused.recycle();
            l3.recycle();
        } finally {
            pool.close();
        }
    }

    @Test
    void highMemoryAndHighCpuAwareSuppressProactiveWarmupWhileServingRealBorrow() throws Exception {
        MutablePressure pressure = new MutablePressure();
        pressure.memoryLevel = ResourcePressure.Level.HIGH;
        pressure.memoryRatio = 0.84D;

        AtomicInteger created = new AtomicInteger();
        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(3, 8, () -> new Item(created.incrementAndGet()), x -> !x.closed.get())
                .resourcePressure(pressure)
                .cpuAwareWarmup(true)
                .name("v5-high"));
        try {
            // HIGH memory suppresses constructor minIdle=3 proactive warmup!
            assertEquals(0, pool.size(), "HIGH memory must suppress proactive minIdle warmup");
            assertEquals(0, created.get());

            // Real on-demand borrow MUST still succeed under HIGH memory.
            ObjectPool.Lease<Item> lease = pool.borrowLease();
            assertNotNull(lease);
            assertEquals(1, pool.size());
            lease.recycle();

            // Now memory returns to NORMAL, but CPU is HIGH -> cpuAwareWarmup still suppresses proactive warmup.
            pressure.memoryLevel = ResourcePressure.Level.NORMAL;
            pressure.memoryRatio = 0.30D;
            pressure.cpuLevel = ResourcePressure.Level.HIGH;
            pressure.cpuUtil = 0.85D;
            pool.validNow();
            assertEquals(1, pool.size(), "cpuAwareWarmup must suppress proactive warmup when CPU is HIGH");

            // CPU returns to NORMAL -> minIdle warmup resumes cleanly.
            pressure.cpuLevel = ResourcePressure.Level.NORMAL;
            pressure.cpuUtil = 0.20D;
            pool.validNow();
            assertEquals(3, pool.idleSize());
        } finally {
            pool.close();
        }
    }

    @Test
    void staleOrUnknownPressureFallsBackConservativelyAndEstimatedBytesBoundsGrowth() throws Exception {
        MutablePressure pressure = new MutablePressure();
        // Stale snapshot (20s old > 15s MEMORY_STALE_NANOS) -> effective level is UNKNOWN!
        pressure.ageOffsetNanos = TimeUnit.SECONDS.toNanos(20L);
        ObjectPool<Item> stalePool = new ObjectPool<>(ObjectPool.Config
                .of(4, 32, () -> new Item(1), x -> true)
                .resourcePressure(pressure)
                .name("v5-stale"));
        try {
            // Under UNKNOWN fallback, effectiveMinIdle halves minIdle=4 -> 2 (conservative).
            assertEquals(2, stalePool.idleSize(),
                    "stale/UNKNOWN pressure should conservatively halve large minIdle warmup");
        } finally {
            stalePool.close();
        }

        // estimatedObjectBytes=10MB against availablePoolBudgetBytes=25MB -> allows at most 2 new objects (never raises maxPoolSize).
        MutablePressure budgeted = new MutablePressure();
        budgeted.budgetBytes = 25L * 1024L * 1024L;
        AtomicInteger seq = new AtomicInteger();
        ObjectPool<Item> bytePool = new ObjectPool<>(ObjectPool.Config
                .of(0, 10, () -> new Item(seq.incrementAndGet()), x -> true)
                .estimatedObjectBytes(10L * 1024L * 1024L)
                .borrowTimeout(350L)
                .resourcePressure(budgeted)
                .name("v5-bytes"));
        try {
            ObjectPool.Lease<Item> a = bytePool.borrowLease();
            budgeted.budgetBytes = 15L * 1024L * 1024L;
            ObjectPool.Lease<Item> b = bytePool.borrowLease();
            budgeted.budgetBytes = 5L * 1024L * 1024L; // < 10MB remaining
            assertThrows(TimeoutException.class, bytePool::borrowLease,
                    "estimatedObjectBytes exceeding remaining pool budget must gate new creations");
            assertEquals(2, bytePool.size());
            a.recycle();
            b.recycle();
        } finally {
            bytePool.close();
        }
    }

    @Test
    void tryBorrowLeaseIsNonBlockingAndLeaseVisibilityReflectsForceRetire() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 2, () -> new Item(seq.incrementAndGet()), x -> !x.closed.get())
                .closeObjectOnLeak(true)
                .demandFactor(0)
                .name("v5-lease-vis"));
        try {
            // Empty pool -> tryBorrowLease returns null immediately without creating.
            assertNull(pool.tryBorrowLease());
            assertEquals(0, pool.size());

            // Create and recycle -> tryBorrowLease returns idle object immediately.
            ObjectPool.Lease<Item> created = pool.borrowLease();
            assertTrue(created.isValid());
            assertFalse(created.isRetired());
            assertFalse(created.isReleased());
            created.recycle();
            assertFalse(created.isValid());
            assertFalse(created.isRetired());
            assertTrue(created.isReleased());

            // Hold idleLock on another thread -> tryBorrowLease returns null without blocking!
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread holder = new Thread(() -> {
                pool.idleLock.lock();
                try {
                    locked.countDown();
                    releaseLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                } finally {
                    pool.idleLock.unlock();
                }
            });
            holder.start();
            assertTrue(locked.await(2, TimeUnit.SECONDS));
            long t0 = System.nanoTime();
            assertNull(pool.tryBorrowLease(), "contended idleLock must return null immediately");
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 200L);
            releaseLock.countDown();
            holder.join(2000L);

            // R6-08: force-retire via closeObjectOnLeak makes isValid()=false & isRetired()=true BEFORE caller releases!
            pool.leakDetectionThreshold = 40L;
            ObjectPool.Lease<Item> lease = pool.tryBorrowLease();
            assertNotNull(lease);
            assertTrue(lease.isValid());
            assertFalse(lease.isRetired());

            Thread.sleep(80L);
            pool.validNow();

            assertFalse(lease.isReleased(), "caller has not called recycle/discard yet");
            assertFalse(lease.isValid(), "R6-08: force-retired lease must immediately report isValid()=false");
            assertTrue(lease.isRetired(), "R6-08: force-retired lease must immediately report isRetired()=true");
            lease.recycle();
            assertTrue(lease.isReleased());
            assertTrue(lease.isRetired());
        } finally {
            pool.close();
        }
    }

    @Test
    void admissionBudgetAccountingIsExactAcrossSuccessFailureDuplicateAndClose() throws Exception {
        AtomicInteger activeRes = new AtomicInteger();
        AtomicInteger activeInFlight = new AtomicInteger();
        AtomicInteger maxInFlightSeen = new AtomicInteger();
        ObjectPool.AdmissionBudget budget = new ObjectPool.AdmissionBudget() {
            @Override
            public boolean tryAcquireCreate() {
                if (activeRes.get() >= 2) {
                    return false;
                }
                activeRes.incrementAndGet();
                int f = activeInFlight.incrementAndGet();
                maxInFlightSeen.accumulateAndGet(f, Math::max);
                return true;
            }

            @Override
            public void releaseInFlight() {
                activeInFlight.decrementAndGet();
            }

            @Override
            public void releaseResource() {
                activeRes.decrementAndGet();
            }

            @Override
            public int remainingAllowance() {
                return Math.max(0, 2 - activeRes.get());
            }
        };

        AtomicInteger step = new AtomicInteger();
        AtomicReference<Item> firstRef = new AtomicReference<>();
        ObjectPool<Item> pool = new ObjectPool<>(ObjectPool.Config
                .of(0, 5, () -> {
                    int n = step.incrementAndGet();
                    if (n == 1) {
                        throw new RuntimeException("boom");
                    }
                    if (n == 2) {
                        return null;
                    }
                    if (n == 3) {
                        Item it = new Item(3);
                        firstRef.set(it);
                        return it;
                    }
                    if (n == 4) {
                        return firstRef.get(); // duplicate!
                    }
                    return new Item(n);
                }, x -> !x.closed.get())
                .borrowTimeout(1000L)
                .admissionBudget(budget)
                .name("v5-budget"));
        try {
            ObjectPool.Lease<Item> l1 = pool.borrowLease(); // skips #1 exception & #2 null, succeeds on #3
            assertEquals(1, activeRes.get());
            assertEquals(0, activeInFlight.get());

            ObjectPool.Lease<Item> l2 = pool.borrowLease(); // skips #4 duplicate, succeeds on #5
            assertEquals(2, activeRes.get());
            assertEquals(0, activeInFlight.get());

            // Budget cap = 2 reached -> 3rd borrow rejected by budget & times out.
            pool.setBorrowTimeout(300L);
            assertThrows(TimeoutException.class, pool::borrowLease);
            assertEquals(2, activeRes.get());
            assertEquals(0, activeInFlight.get());

            l1.discard();
            assertEquals(1, activeRes.get());
            l2.recycle();
        } finally {
            pool.close();
        }
        assertEquals(0, activeRes.get(), "all budget resource slots must be released on close");
        assertEquals(0, activeInFlight.get(), "all budget in-flight slots must be released");
    }
}
