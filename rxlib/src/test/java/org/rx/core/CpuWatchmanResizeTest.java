package org.rx.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.bean.Decimal;
import org.rx.bean.IntWaterMark;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CpuWatchmanResizeTest {
    private ThreadPool pool;
    private ThreadPool pool2;

    @AfterEach
    void tearDown() {
        CpuWatchman.INSTANCE.resetMetricsProviderForTest(null);
        if (pool != null && !pool.isShutdown()) {
            pool.shutdownNow();
        }
        if (pool2 != null && !pool2.isShutdown()) {
            pool2.shutdownNow();
        }
    }

    @Test
    void normalizeCpuLoadShouldSkipInvalidAndClampToPercent() {
        assertNull(CpuWatchman.INSTANCE.normalizeCpuLoad(Double.NaN));
        assertNull(CpuWatchman.INSTANCE.normalizeCpuLoad(-1D));

        Decimal load = CpuWatchman.INSTANCE.normalizeCpuLoad(1.50D);
        assertEquals(100D, load.doubleValue(), 0.001D);
    }

    @Test
    void computeDynamicStepMatchesPlanExamples() {
        assertEquals(1, CpuWatchman.computeDynamicStep(1, 0.5D, 8));
        assertEquals(1, CpuWatchman.computeDynamicStep(2, 0.5D, 8));
        assertEquals(2, CpuWatchman.computeDynamicStep(4, 0.5D, 8));
        assertEquals(4, CpuWatchman.computeDynamicStep(8, 0.5D, 8));
        assertEquals(8, CpuWatchman.computeDynamicStep(16, 0.5D, 8));
        assertEquals(8, CpuWatchman.computeDynamicStep(32, 0.5D, 8));
    }

    @Test
    void registeredPoolShouldHaveEntryAndFixedPoolShouldNotScale() {
        pool = ThreadPool.fixed("CPU-FIXED", 1, 4);
        CpuWatchman.PoolEntry entry = CpuWatchman.INSTANCE.entryOf(pool);
        assertNotNull(entry);
        CpuWatchman.INSTANCE.runControlCycle();
        assertEquals(1, pool.getCorePoolSize());
    }

    @Test
    void cpuSaturationShouldThrottleNormalGrowthAndHysteresisShouldResume() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubMetrics metrics = new StubMetrics();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setEffectiveCpuCores(1);
            conf.setTargetCpu(70);
            conf.setActiveSamplingMillis(20L);
            conf.setIdleSamplingMillis(100L);
            metrics.processCpu = 0.85D;
            metrics.systemCpu = 0.85D;
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

            pool = ThreadPool.adaptive("CPU-THROTTLE", 1, 1, 6, 0, 6, 16, 0, null);
            Future<?> running = pool.submit(() -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            Future<?> queued = pool.submit(() -> {
            });

            // High CPU (85% >= 70%) must throttle normal scaling
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertTrue(CpuWatchman.INSTANCE.cpuThrottled);
            assertEquals(1, pool.normalTarget());

            // Still inside hysteresis band (65% > 60%) -> stays throttled
            metrics.processCpu = 0.65D;
            metrics.systemCpu = 0.65D;
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertTrue(CpuWatchman.INSTANCE.cpuThrottled);
            assertEquals(1, pool.normalTarget());

            // Drops below resume threshold (50% <= 60%) -> resumes and scales
            metrics.processCpu = 0.50D;
            metrics.systemCpu = 0.50D;
            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            assertFalse(CpuWatchman.INSTANCE.cpuThrottled);
            assertTrue(pool.normalTarget() >= 2, "expected scale up after CPU drops below hysteresis band");

            release.countDown();
            running.get(3, TimeUnit.SECONDS);
            queued.get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void sharedBudgetShouldPreventTwoPoolsFromExceedingTotalCapOrDoubleSpendingCpu() throws Exception {
        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        CountDownLatch p1Started = new CountDownLatch(1);
        CountDownLatch p2Started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubMetrics metrics = new StubMetrics();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setEffectiveCpuCores(1);
            conf.setTargetCpu(70);
            conf.setGrowthFactor(0.5D);
            conf.setMaxGrowthStep(8);
            conf.setActiveSamplingMillis(20L);
            conf.setIdleSamplingMillis(100L);
            metrics.processCpu = 0.30D;
            metrics.systemCpu = 0.30D;
            CpuWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            CpuWatchman.INSTANCE.setAutoControlPausedForTest(true);

            CpuWatchman.BudgetGroup group = new CpuWatchman.BudgetGroup("dual-cap", 4);
            pool = ThreadPool.adaptive("DUAL-A", 1, 1, 4, 0, 4, 32, 0, group);
            pool2 = ThreadPool.adaptive("DUAL-B", 1, 1, 4, 0, 4, 32, 4, group);

            // Inject confident worker CPU ratio of 0.20 (on 1 core, H_cpu = 0.40 => max 2 new threads total!)
            CpuWatchman.PoolEntry e1 = CpuWatchman.INSTANCE.entryOf(pool);
            CpuWatchman.PoolEntry e2 = CpuWatchman.INSTANCE.entryOf(pool2);
            e1.workerCpuRatioEwma = 0.20D;
            e1.ratioConfident = true;
            e2.workerCpuRatioEwma = 0.20D;
            e2.ratioConfident = true;

            pool.submit(() -> {
                p1Started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pool2.submit(() -> {
                p2Started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(p1Started.await(3, TimeUnit.SECONDS));
            assertTrue(p2Started.await(3, TimeUnit.SECONDS));

            for (int i = 0; i < 6; i++) {
                pool.submit(() -> {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                pool2.submit(() -> {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            metrics.advanceMillis(100);
            CpuWatchman.INSTANCE.runControlCycle();
            int totalTarget = pool.normalTarget() + pool2.normalTarget();
            assertTrue(totalTarget <= 4, "total threads across both pools must never exceed budget group cap=4, got " + totalTarget);
            // Total growth in one CPU sample epoch must not double-spend H_cpu=0.40 (at most 2 new threads across both pools)
            assertTrue(totalTarget <= 4 && (totalTarget - 2) <= 2,
                    "both pools must share single CPU headroom budget without double-spending, totalTarget=" + totalTarget);

            release.countDown();
        } finally {
            release.countDown();
        }
    }

    static final class StubMetrics implements CpuWatchman.CpuMetricsProvider {
        volatile double systemCpu = 0.20D;
        volatile double processCpu = 0.20D;
        volatile boolean threadCpuSupported = true;
        volatile long threadCpuValue = -1L;
        private long nowNanos = System.nanoTime();
        private long nowMillis = System.currentTimeMillis();

        void advanceMillis(long deltaMillis) {
            nowMillis += deltaMillis;
            nowNanos += TimeUnit.MILLISECONDS.toNanos(deltaMillis);
        }

        @Override
        public double systemCpuLoad() {
            return systemCpu;
        }

        @Override
        public double processCpuLoad() {
            return processCpu;
        }

        @Override
        public boolean isThreadCpuTimeAvailable() {
            return threadCpuSupported;
        }

        @Override
        public long threadCpuTimeNanos(long threadId) {
            return threadCpuValue;
        }

        @Override
        public long nanoTime() {
            return nowNanos;
        }

        @Override
        public long currentTimeMillis() {
            return nowMillis;
        }
    }
}
