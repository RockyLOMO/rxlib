package org.rx.core;

import java.util.concurrent.TimeUnit;

/**
 * Unified read-only resource pressure access interface and immutable cached snapshot
 * shared by {@link ThreadPool}, {@link ObjectPool}, and network-layer pools.
 * <p>
 * Sampling is performed solely by {@link ResourceWatchman} on its single existing daemon thread
 * at independent per-metric cadences; consumers read volatile snapshots with zero hot-path allocation
 * and zero direct OS/cgroup I/O.
 * </p>
 */
public interface ResourcePressure {
    enum Level {
        UNKNOWN,
        NORMAL,
        MODERATE,
        HIGH,
        CRITICAL
    }

    /**
     * Optional low-cost hook allowing {@code org.rx.net} (without introducing Netty into {@code org.rx.core})
     * to contribute Netty direct buffer / allocator usage into direct-memory sampling.
     */
    interface DirectMemoryProvider {
        long usedBytes();

        long maxBytes();
    }

    /**
     * Immutable cached snapshot published by {@link ResourceWatchman} only when a metric refreshes.
     * Every metric family keeps its own sample timestamp and validity flag so fast CPU ticks never
     * mask stale memory data.
     */
    final class Snapshot {
        public static final long CPU_STALE_NANOS = TimeUnit.SECONDS.toNanos(10L);
        public static final long MEMORY_STALE_NANOS = TimeUnit.SECONDS.toNanos(15L);

        public static final Snapshot UNKNOWN_SNAPSHOT = new Snapshot(
                -1D, false, 0L, Level.UNKNOWN,
                -1L, -1L, -1D, false, 0L,
                -1L, -1L, -1D, false, 0L,
                -1L, -1L, -1D, false, 0L,
                -1L, -1L, -1D, false, 0L,
                -1L, -1L, -1D, false, 0L,
                Level.UNKNOWN, -1D, "unknown", -1L, 0L);

        public final double cpuUtil;
        public final boolean cpuValid;
        public final long cpuSampleNanos;
        public final Level cpuLevel;

        public final long heapUsedBytes;
        public final long heapMaxBytes;
        public final double heapRatio;
        public final boolean heapValid;
        public final long heapSampleNanos;

        public final long containerUsedBytes;
        public final long containerLimitBytes;
        public final double containerRatio;
        public final boolean containerValid;
        public final long containerSampleNanos;

        public final long physicalFreeBytes;
        public final long physicalTotalBytes;
        public final double physicalRatio;
        public final boolean physicalValid;
        public final long physicalSampleNanos;

        public final long directUsedBytes;
        public final long directMaxBytes;
        public final double directRatio;
        public final boolean directValid;
        public final long directSampleNanos;

        public final long openFdCount;
        public final long maxFdCount;
        public final double fdRatio;
        public final boolean fdValid;
        public final long fdSampleNanos;

        public final Level memoryLevel;
        public final double memoryRatio;
        public final String memorySource;
        public final long availablePoolBudgetBytes;
        public final long memorySampleNanos;

        public Snapshot(double cpuUtil, boolean cpuValid, long cpuSampleNanos, Level cpuLevel,
                        long heapUsedBytes, long heapMaxBytes, double heapRatio, boolean heapValid, long heapSampleNanos,
                        long containerUsedBytes, long containerLimitBytes, double containerRatio, boolean containerValid, long containerSampleNanos,
                        long physicalFreeBytes, long physicalTotalBytes, double physicalRatio, boolean physicalValid, long physicalSampleNanos,
                        long directUsedBytes, long directMaxBytes, double directRatio, boolean directValid, long directSampleNanos,
                        long openFdCount, long maxFdCount, double fdRatio, boolean fdValid, long fdSampleNanos,
                        Level memoryLevel, double memoryRatio, String memorySource, long availablePoolBudgetBytes, long memorySampleNanos) {
            this.cpuUtil = cpuUtil;
            this.cpuValid = cpuValid;
            this.cpuSampleNanos = cpuSampleNanos;
            this.cpuLevel = cpuLevel != null ? cpuLevel : Level.UNKNOWN;
            this.heapUsedBytes = heapUsedBytes;
            this.heapMaxBytes = heapMaxBytes;
            this.heapRatio = heapRatio;
            this.heapValid = heapValid;
            this.heapSampleNanos = heapSampleNanos;
            this.containerUsedBytes = containerUsedBytes;
            this.containerLimitBytes = containerLimitBytes;
            this.containerRatio = containerRatio;
            this.containerValid = containerValid;
            this.containerSampleNanos = containerSampleNanos;
            this.physicalFreeBytes = physicalFreeBytes;
            this.physicalTotalBytes = physicalTotalBytes;
            this.physicalRatio = physicalRatio;
            this.physicalValid = physicalValid;
            this.physicalSampleNanos = physicalSampleNanos;
            this.directUsedBytes = directUsedBytes;
            this.directMaxBytes = directMaxBytes;
            this.directRatio = directRatio;
            this.directValid = directValid;
            this.directSampleNanos = directSampleNanos;
            this.openFdCount = openFdCount;
            this.maxFdCount = maxFdCount;
            this.fdRatio = fdRatio;
            this.fdValid = fdValid;
            this.fdSampleNanos = fdSampleNanos;
            this.memoryLevel = memoryLevel != null ? memoryLevel : Level.UNKNOWN;
            this.memoryRatio = memoryRatio;
            this.memorySource = memorySource != null ? memorySource : "unknown";
            this.availablePoolBudgetBytes = availablePoolBudgetBytes;
            this.memorySampleNanos = memorySampleNanos;
        }

        public boolean isCpuFresh(long nowNanos, long maxAgeNanos) {
            return cpuValid && cpuSampleNanos > 0L && (nowNanos - cpuSampleNanos) <= maxAgeNanos;
        }

        public boolean isMemoryFresh(long nowNanos, long maxAgeNanos) {
            return memoryLevel != Level.UNKNOWN && memorySampleNanos > 0L
                    && (nowNanos - memorySampleNanos) <= maxAgeNanos;
        }

        public Level effectiveMemoryLevel(long nowNanos) {
            return isMemoryFresh(nowNanos, MEMORY_STALE_NANOS) ? memoryLevel : Level.UNKNOWN;
        }

        public Level effectiveCpuLevel(long nowNanos) {
            return isCpuFresh(nowNanos, CPU_STALE_NANOS) ? cpuLevel : Level.UNKNOWN;
        }

        /**
         * Conservative demand-scaling factor derived from effective memory pressure:
         * NORMAL=1.0, MODERATE=0.75, HIGH=0.50, CRITICAL=0.0, UNKNOWN=0.50 (conservative fallback).
         */
        public double memoryDemandScale(long nowNanos) {
            switch (effectiveMemoryLevel(nowNanos)) {
                case NORMAL:
                    return 1.0D;
                case MODERATE:
                    return 0.75D;
                case HIGH:
                    return 0.50D;
                case CRITICAL:
                    return 0.0D;
                case UNKNOWN:
                default:
                    return 0.50D;
            }
        }

        public long effectivePoolBudgetBytes(long nowNanos) {
            return isMemoryFresh(nowNanos, MEMORY_STALE_NANOS) ? availablePoolBudgetBytes : -1L;
        }

        /**
         * Helper factory for deterministic tests and lightweight synthetic snapshots.
         */
        public static Snapshot forTest(Level memoryLevel, double memoryRatio, long availablePoolBudgetBytes,
                                       Level cpuLevel, double cpuUtil, long sampleNanos) {
            boolean memOk = memoryLevel != null && memoryLevel != Level.UNKNOWN;
            boolean cpuOk = cpuLevel != null && cpuLevel != Level.UNKNOWN && cpuUtil >= 0D;
            return new Snapshot(
                    cpuOk ? cpuUtil : -1D, cpuOk, cpuOk ? sampleNanos : 0L, cpuLevel != null ? cpuLevel : Level.UNKNOWN,
                    -1L, -1L, memOk ? memoryRatio : -1D, memOk, memOk ? sampleNanos : 0L,
                    -1L, -1L, -1D, false, 0L,
                    -1L, -1L, -1D, false, 0L,
                    -1L, -1L, -1D, false, 0L,
                    -1L, -1L, -1D, false, 0L,
                    memoryLevel != null ? memoryLevel : Level.UNKNOWN,
                    memOk ? memoryRatio : -1D,
                    memOk ? "test" : "unknown",
                    memOk ? availablePoolBudgetBytes : -1L,
                    memOk ? sampleNanos : 0L);
        }
    }

    Snapshot snapshot();

    default Level memoryLevel() {
        return snapshot().effectiveMemoryLevel(System.nanoTime());
    }

    default Level cpuLevel() {
        return snapshot().effectiveCpuLevel(System.nanoTime());
    }

    default double memoryRatio() {
        Snapshot s = snapshot();
        return s.isMemoryFresh(System.nanoTime(), Snapshot.MEMORY_STALE_NANOS) ? s.memoryRatio : -1D;
    }

    default double cpuUtil() {
        Snapshot s = snapshot();
        return s.isCpuFresh(System.nanoTime(), Snapshot.CPU_STALE_NANOS) ? s.cpuUtil : -1D;
    }

    default long availablePoolBudgetBytes() {
        return snapshot().effectivePoolBudgetBytes(System.nanoTime());
    }
}
