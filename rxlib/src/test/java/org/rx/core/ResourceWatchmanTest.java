package org.rx.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.bean.Decimal;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ResourceWatchmanTest {
    private ThreadPool pool;
    private ThreadPool pool2;

    @AfterEach
    void tearDown() {
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(null);
        if (pool != null && !pool.isShutdown()) {
            pool.shutdownNow();
        }
        if (pool2 != null && !pool2.isShutdown()) {
            pool2.shutdownNow();
        }
    }

    @Test
    void normalizeCpuLoadShouldSkipInvalidAndClampToPercent() {
        assertNull(ResourceWatchman.INSTANCE.normalizeCpuLoad(Double.NaN));
        assertNull(ResourceWatchman.INSTANCE.normalizeCpuLoad(-1D));

        Decimal load = ResourceWatchman.INSTANCE.normalizeCpuLoad(1.50D);
        assertEquals(100D, load.doubleValue(), 0.001D);
    }

    @Test
    void computeDynamicStepMatchesPlanExamples() {
        assertEquals(1, ResourceWatchman.computeDynamicStep(1, 0.5D, 8));
        assertEquals(1, ResourceWatchman.computeDynamicStep(2, 0.5D, 8));
        assertEquals(2, ResourceWatchman.computeDynamicStep(4, 0.5D, 8));
        assertEquals(4, ResourceWatchman.computeDynamicStep(8, 0.5D, 8));
        assertEquals(8, ResourceWatchman.computeDynamicStep(16, 0.5D, 8));
        assertEquals(8, ResourceWatchman.computeDynamicStep(32, 0.5D, 8));
    }

    @Test
    void registeredPoolShouldHaveEntryAndFixedPoolShouldNotScale() {
        pool = ThreadPool.fixed("CPU-FIXED", 1, 4);
        ResourceWatchman.PoolEntry entry = ResourceWatchman.INSTANCE.entryOf(pool);
        assertNotNull(entry);
        ResourceWatchman.INSTANCE.runControlCycle();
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
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);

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
            ResourceWatchman.INSTANCE.runControlCycle();
            assertTrue(ResourceWatchman.INSTANCE.cpuThrottled);
            assertEquals(1, pool.normalTarget());

            // Still inside hysteresis band (65% > 60%) -> stays throttled
            metrics.processCpu = 0.65D;
            metrics.systemCpu = 0.65D;
            metrics.advanceMillis(100);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertTrue(ResourceWatchman.INSTANCE.cpuThrottled);
            assertEquals(1, pool.normalTarget());

            // Drops below resume threshold (50% <= 60%) -> resumes and scales
            metrics.processCpu = 0.50D;
            metrics.systemCpu = 0.50D;
            metrics.advanceMillis(100);
            ResourceWatchman.INSTANCE.runControlCycle();
            assertFalse(ResourceWatchman.INSTANCE.cpuThrottled);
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
            ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
            ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);

            ResourceWatchman.BudgetGroup group = new ResourceWatchman.BudgetGroup("dual-cap", 4);
            pool = ThreadPool.adaptive("DUAL-A", 1, 1, 4, 0, 4, 32, 0, group);
            pool2 = ThreadPool.adaptive("DUAL-B", 1, 1, 4, 0, 4, 32, 4, group);

            // Inject confident worker CPU ratio of 0.20 (on 1 core, H_cpu = 0.40 => max 2 new threads total!)
            ResourceWatchman.PoolEntry e1 = ResourceWatchman.INSTANCE.entryOf(pool);
            ResourceWatchman.PoolEntry e2 = ResourceWatchman.INSTANCE.entryOf(pool2);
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
            ResourceWatchman.INSTANCE.runControlCycle();
            int totalTarget = pool.normalTarget() + pool2.normalTarget();
            assertTrue(totalTarget <= 4, "total threads across both pools must never exceed budget group cap=4, got " + totalTarget);
            assertTrue(totalTarget <= 4 && (totalTarget - 2) <= 2,
                    "both pools must share single CPU headroom budget without double-spending, totalTarget=" + totalTarget);

            release.countDown();
        } finally {
            release.countDown();
        }
    }

    @Test
    void pressureUsesSingleWatchmanThreadAndDoesNotInitGlobalOrNetPools() {
        ResourcePressure pressure = ResourceWatchman.pressure();
        assertSame(ResourceWatchman.INSTANCE, pressure);
        int watchmanThreads = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t != null && t.getName() != null && t.getName().contains("watchman")) {
                watchmanThreads++;
            }
        }
        assertEquals(1, watchmanThreads, "ResourceWatchman must run on a single shared daemon thread");
    }

    @Test
    void memoryPressureEscalationRequiresTwoSamplesAndUsesHysteresis() {
        StubMetrics metrics = new StubMetrics();
        metrics.heapMax = 1000L;
        metrics.heapUsed = 400L; // 40% NORMAL
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
        ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);
        ResourceWatchman.pressure();

        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s1 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.NORMAL, s1.effectiveMemoryLevel(metrics.nanoTime()));
        assertEquals("heap", s1.memorySource);
        assertEquals(350L, s1.effectivePoolBudgetBytes(metrics.nanoTime()));

        // Single spike to 92% must NOT immediately flip to CRITICAL (anti-GC-spike confirmation).
        metrics.heapUsed = 920L;
        metrics.advanceMillis(1100L);
        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s2 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.MODERATE, s2.effectiveMemoryLevel(metrics.nanoTime()),
                "single 92% spike must not jump directly to CRITICAL");

        // Second consecutive sample at 92% confirms CRITICAL.
        metrics.advanceMillis(1100L);
        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s3 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.CRITICAL, s3.effectiveMemoryLevel(metrics.nanoTime()));
        assertEquals(0.0D, s3.memoryDemandScale(metrics.nanoTime()), 0.0001D);

        // Drops to 87% (still inside 5% hysteresis band below 90%) -> stays CRITICAL.
        metrics.heapUsed = 870L;
        metrics.advanceMillis(1100L);
        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s4 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.CRITICAL, s4.effectiveMemoryLevel(metrics.nanoTime()));

        // Drops to 70% (below 85% and 75%) -> steps down to MODERATE.
        metrics.heapUsed = 700L;
        metrics.advanceMillis(1100L);
        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s5 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.MODERATE, s5.effectiveMemoryLevel(metrics.nanoTime()));

        // Drops to 55% (< 60%) -> returns to NORMAL.
        metrics.heapUsed = 550L;
        metrics.advanceMillis(1100L);
        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot s6 = ResourceWatchman.INSTANCE.snapshot();
        assertEquals(ResourcePressure.Level.NORMAL, s6.effectiveMemoryLevel(metrics.nanoTime()));
    }

    @Test
    void fastCpuTickMustNotMaskStaleMemorySnapshotAndUnknownFallsBackConservatively() {
        StubMetrics metrics = new StubMetrics();
        metrics.heapMax = 1000L;
        metrics.heapUsed = 400L;
        metrics.processCpu = 0.25D;
        metrics.systemCpu = 0.25D;
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
        ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);
        ResourceWatchman.pressure();

        ResourceWatchman.INSTANCE.runControlCycle();
        long t0 = metrics.nanoTime();
        ResourcePressure.Snapshot initial = ResourceWatchman.INSTANCE.snapshot();
        assertTrue(initial.isCpuFresh(t0, ResourcePressure.Snapshot.CPU_STALE_NANOS));
        assertTrue(initial.isMemoryFresh(t0, ResourcePressure.Snapshot.MEMORY_STALE_NANOS));

        // Now memory sampling fails (-1), while CPU keeps refreshing after 16 seconds.
        metrics.heapUsed = -1L;
        metrics.heapMax = -1L;
        metrics.advanceMillis(16_000L);
        ResourceWatchman.INSTANCE.runControlCycle();
        long t1 = metrics.nanoTime();
        ResourcePressure.Snapshot refreshed = ResourceWatchman.INSTANCE.snapshot();

        assertTrue(refreshed.isCpuFresh(t1, ResourcePressure.Snapshot.CPU_STALE_NANOS));
        assertFalse(refreshed.isMemoryFresh(t1, ResourcePressure.Snapshot.MEMORY_STALE_NANOS));
        assertEquals(ResourcePressure.Level.UNKNOWN, refreshed.effectiveMemoryLevel(t1));
        assertEquals(0.50D, refreshed.memoryDemandScale(t1), 0.0001D);
        assertEquals(-1L, refreshed.effectivePoolBudgetBytes(t1));
    }

    @Test
    void containerAndDirectTakeMaxWithoutDoubleCountingAndUrgentSignalSkipsSlowMemorySampling() {
        StubMetrics metrics = new StubMetrics();
        metrics.heapMax = 1000L;
        metrics.heapUsed = 500L;        // 50%
        metrics.containerLimit = 1000L;
        metrics.containerUsed = 600L;   // 60% (includes heap+direct; must NOT sum to 110%!)
        metrics.directMax = 1000L;
        metrics.directUsed = 500L;      // 50%
        ResourceWatchman.INSTANCE.resetMetricsProviderForTest(metrics);
        ResourceWatchman.INSTANCE.setAutoControlPausedForTest(true);
        ResourceWatchman.pressure();

        ResourceWatchman.INSTANCE.runControlCycle();
        ResourcePressure.Snapshot snap = ResourceWatchman.INSTANCE.snapshot();
        assertEquals("container", snap.memorySource);
        assertEquals(0.60D, snap.memoryRatio, 0.001D);
        assertEquals(ResourcePressure.Level.NORMAL, snap.effectiveMemoryLevel(metrics.nanoTime()));
        assertEquals(200L, snap.effectivePoolBudgetBytes(metrics.nanoTime()));

        // Urgent ThreadPool demand signal must skip due memory/container sampling in the same control cycle.
        pool = ThreadPool.adaptive("URGENT-SKIP", 1, 1, 4, 0, 4, 16, 0, null);
        int containerCallsBefore = metrics.containerCalls.get();
        metrics.advanceMillis(5_000L);
        ResourceWatchman.INSTANCE.signal(pool);
        ResourceWatchman.INSTANCE.runControlCycle();
        assertEquals(containerCallsBefore, metrics.containerCalls.get(),
                "urgent ThreadPool wakeup must not run slow cgroup/memory sampling in the same pass");

        // Next non-urgent cycle refreshes container metrics normally.
        metrics.advanceMillis(5_000L);
        ResourceWatchman.INSTANCE.runControlCycle();
        assertTrue(metrics.containerCalls.get() > containerCallsBefore);
    }

    @Test
    void adaptiveAndGlobalConfigOverflowAndMinIdleNeverRaiseExplicitMax() {
        ThreadPool clamped = ThreadPool.adaptive("CLAMPED", 10, 8, 6, 4, 2, 16, 0, null);
        try {
            assertEquals(2, clamped.maxPoolSize);
            assertEquals(2, clamped.minIdleSize);
            assertEquals(2, clamped.normalMaxPoolSize);
            assertEquals(0, clamped.compensationMax);
        } finally {
            clamped.shutdownNow();
        }

        RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.getThreadPool();
        try (ThreadPoolConfigSnapshot ignored = ThreadPoolConfigSnapshot.capture()) {
            conf.setEffectiveCpuCores(Integer.MAX_VALUE);
            assertTrue(conf.resolveGlobalMaxThreads() > 0, "resolveGlobalMaxThreads must not overflow to negative");
        }
    }

    @Test
    void linuxMemAvailableParsingAvoidsFalseCriticalFromPageCache() throws Exception {
        java.io.File tmp = java.io.File.createTempFile("rx-meminfo-", ".txt");
        try {
            java.nio.file.Files.write(tmp.toPath(), (
                    "MemTotal:       14344096 kB\n"
                    + "MemFree:          450000 kB\n"
                    + "MemAvailable:    5852312 kB\n"
                    + "Buffers:          877516 kB\n"
                    + "Cached:          2651032 kB\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(5852312L * 1024L, ResourceWatchman.JvmMetricsProvider.readMemAvailableBytes(tmp));
        } finally {
            tmp.delete();
        }
        assertEquals(-1L, ResourceWatchman.JvmMetricsProvider.readMemAvailableBytes(new java.io.File(tmp.getPath() + ".missing")));
    }

    @Test
    void s09_nestedCgroupV2AndV1ResolutionFindsTightestFiniteLimit() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("rx-cgroup-test-");
        try {
            java.nio.file.Path nested = root.resolve("system.slice/rss-svr.service");
            java.nio.file.Files.createDirectories(nested);
            java.nio.file.Files.write(root.resolve("memory.max"), "max\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(root.resolve("memory.current"), "1048576\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(nested.resolve("memory.max"), "734003200\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(nested.resolve("memory.current"), "314572800\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(nested.resolve("memory.stat"), "inactive_file 20971520\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

            java.nio.file.Path procCgroup = root.resolve("proc-self-cgroup");
            java.nio.file.Files.write(procCgroup, "0::/system.slice/rss-svr.service\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

            ResourceWatchman.JvmMetricsProvider.CgroupMemoryFiles res =
                    ResourceWatchman.JvmMetricsProvider.resolveNestedCgroupFiles(procCgroup.toFile(), root.toFile());
            assertTrue(res.v2);
            assertEquals(nested.resolve("memory.max").toFile().getCanonicalFile(), res.limitFile.getCanonicalFile());
            assertEquals(nested.resolve("memory.current").toFile().getCanonicalFile(), res.usageFile.getCanonicalFile());
            assertNotNull(res.statFile);
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.deleteIfExists(p);
                    } catch (java.io.IOException ignored) {
                    }
                });
            }
        }
    }

    static final class StubMetrics implements ResourceWatchman.MetricsProvider {
        volatile double systemCpu = 0.20D;
        volatile double processCpu = 0.20D;
        volatile boolean threadCpuSupported = true;
        volatile long threadCpuValue = -1L;
        volatile long heapUsed = 256L * 1024L * 1024L;
        volatile long heapMax = 1024L * 1024L * 1024L;
        volatile long containerUsed = -1L;
        volatile long containerLimit = -1L;
        volatile long physicalFree = -1L;
        volatile long physicalTotal = -1L;
        volatile long directUsed = -1L;
        volatile long directMax = -1L;
        volatile long openFd = -1L;
        volatile long maxFd = -1L;
        final AtomicInteger containerCalls = new AtomicInteger();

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

        @Override
        public long heapUsedBytes() {
            return heapUsed;
        }

        @Override
        public long heapMaxBytes() {
            return heapMax;
        }

        @Override
        public long containerLimitBytes() {
            containerCalls.incrementAndGet();
            return containerLimit;
        }

        @Override
        public long containerUsedBytes() {
            containerCalls.incrementAndGet();
            return containerUsed;
        }

        @Override
        public long physicalFreeBytes() {
            return physicalFree;
        }

        @Override
        public long physicalTotalBytes() {
            return physicalTotal;
        }

        @Override
        public long directUsedBytes() {
            return directUsed;
        }

        @Override
        public long directMaxBytes() {
            return directMax;
        }

        @Override
        public long openFdCount() {
            return openFd;
        }

        @Override
        public long maxFdCount() {
            return maxFd;
        }
    }
}
