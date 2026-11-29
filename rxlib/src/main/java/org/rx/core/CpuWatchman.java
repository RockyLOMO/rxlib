package org.rx.core;

import com.sun.management.OperatingSystemMXBean;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.map.AbstractReferenceMap;
import org.apache.commons.collections4.map.ReferenceIdentityMap;
import org.rx.bean.Decimal;
import org.rx.bean.IntWaterMark;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

@Slf4j
public class CpuWatchman {
    public static final class BudgetGroup {
        final String name;
        volatile int maxThreads;
        final Set<ThreadPool> members = ConcurrentHashMap.newKeySet();
        /**
         * Real live/starting/allocated worker permits across ALL pools in this group,
         * including threads of pools that called shutdown() whose OS threads have not yet exited.
         */
        final AtomicInteger activePermits = new AtomicInteger();
        double pendingCpuReservation;
        long pendingCpuValidEpoch;
        long lastReservationNanos;
        long lastProbeNanos;
        ThreadPool lastProbedPool;

        public BudgetGroup(String name, int maxThreads) {
            this.name = name;
            this.maxThreads = maxThreads;
        }

        public String name() {
            return name;
        }

        public int effectiveMaxThreads() {
            int configured = maxThreads;
            return configured > 0 ? configured : RxConfig.INSTANCE.threadPool.resolveGlobalMaxThreads();
        }

        public void setMaxThreads(int maxThreads) {
            this.maxThreads = Math.max(0, maxThreads);
        }

        public int activePermitCount() {
            return activePermits.get();
        }

        /**
         * Acquires a strict worker lifecycle permit for {@code requester}.
         * On {@link #SHARED_BUDGET}, preserves at least 1 slot for non-control-reserved (Global) pools
         * when {@code cap >= 2} so sustained Net bursts cannot starve Global down to 0 workers.
         */
        boolean tryAcquirePermit(ThreadPool requester) {
            int cap = effectiveMaxThreads();
            if (cap <= 0) {
                return false;
            }
            for (;;) {
                int cur = activePermits.get();
                if (cur >= cap) {
                    return false;
                }
                if (this == SHARED_BUDGET && cap >= 2 && requester != null && requester.controlReserve() > 0 && cur >= cap - 1) {
                    if (reservesSlotForGlobal()) {
                        return false;
                    }
                }
                if (activePermits.compareAndSet(cur, cur + 1)) {
                    return true;
                }
            }
        }

        void releasePermit() {
            activePermits.updateAndGet(v -> Math.max(0, v - 1));
            for (ThreadPool member : members) {
                if (member != null && !member.isShutdown() && member.runnableQueuedCount() > 0) {
                    CpuWatchman.INSTANCE.signal(member);
                }
            }
        }

        boolean reservesSlotForGlobal() {
            if (this != SHARED_BUDGET) {
                return false;
            }
            if (!Tasks.isGlobalPoolInitialized()) {
                return true;
            }
            for (ThreadPool p : members) {
                if (p != null && !p.isShutdown() && p.controlReserve() == 0 && p.workerPermitCount() == 0) {
                    return true;
                }
            }
            return false;
        }

        int totalFootprint() {
            int planned = 0;
            for (ThreadPool pool : members) {
                if (pool != null && !pool.isShutdown()) {
                    planned += pool.footprint();
                }
            }
            // Closing pools with still-alive workers keep their activePermits until actual thread exit.
            return Math.max(planned, activePermits.get());
        }
    }

    interface CpuMetricsProvider {
        double systemCpuLoad();

        double processCpuLoad();

        boolean isThreadCpuTimeAvailable();

        long threadCpuTimeNanos(long threadId);

        long nanoTime();

        long currentTimeMillis();
    }

    static final class JvmCpuMetricsProvider implements CpuMetricsProvider {
        private final OperatingSystemMXBean osMx;
        private final ThreadMXBean threadMx;
        private volatile boolean cpuTimeSupported;

        JvmCpuMetricsProvider() {
            java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            this.osMx = bean instanceof OperatingSystemMXBean ? (OperatingSystemMXBean) bean : null;
            this.threadMx = ManagementFactory.getThreadMXBean();
            boolean supported = false;
            if (threadMx != null && threadMx.isThreadCpuTimeSupported()) {
                try {
                    if (!threadMx.isThreadCpuTimeEnabled()) {
                        threadMx.setThreadCpuTimeEnabled(true);
                    }
                    supported = threadMx.isThreadCpuTimeEnabled();
                } catch (Throwable ignored) {
                    supported = false;
                }
            }
            this.cpuTimeSupported = supported;
        }

        @Override
        public double systemCpuLoad() {
            return osMx == null ? -1D : osMx.getSystemCpuLoad();
        }

        @Override
        public double processCpuLoad() {
            return osMx == null ? -1D : osMx.getProcessCpuLoad();
        }

        @Override
        public boolean isThreadCpuTimeAvailable() {
            return cpuTimeSupported && threadMx != null && threadMx.isThreadCpuTimeEnabled();
        }

        @Override
        public long threadCpuTimeNanos(long threadId) {
            if (!cpuTimeSupported || threadMx == null) {
                return -1L;
            }
            try {
                return threadMx.getThreadCpuTime(threadId);
            } catch (Throwable e) {
                return -1L;
            }
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    }

    static final class PoolEntry {
        final IntWaterMark waterMark;
        volatile BudgetGroup budgetGroup;
        volatile double workerCpuRatioEwma = -1D;
        volatile boolean ratioConfident;
        volatile boolean lockContentionDetected;
        volatile long lastQueueAgeMillis;
        long lastWorkerSampleNanos;
        long lastValidRatioNanos;
        long lastProbeNanos;
        long lastShrinkNanos;
        long idleSinceNanos;
        long lastDiagnosticMillis;
        double localPendingCpuReservation;
        long localPendingCpuValidEpoch;
        long localLastReservationNanos;

        PoolEntry(IntWaterMark waterMark, BudgetGroup budgetGroup) {
            this.waterMark = waterMark;
            this.budgetGroup = budgetGroup;
        }

        void resetRatioState(ThreadPool pool) {
            workerCpuRatioEwma = -1D;
            ratioConfident = false;
            lastValidRatioNanos = 0L;
            if (pool != null) {
                for (ThreadPool.PoolWorkerThread w : pool.workers) {
                    w.sampleLastCpuNanos = -1L;
                    w.sampleLastEpoch = -1L;
                }
            }
        }
    }

    private static final class SnapshotItem {
        final ThreadPool pool;
        final PoolEntry entry;
        final int priorityRank;

        SnapshotItem(ThreadPool pool, PoolEntry entry, int priorityRank) {
            this.pool = pool;
            this.entry = entry;
            this.priorityRank = priorityRank;
        }
    }

    private static final Comparator<SnapshotItem> SNAPSHOT_COMPARATOR =
            new Comparator<SnapshotItem>() {
                @Override
                public int compare(SnapshotItem a, SnapshotItem b) {
                    return Integer.compare(b.priorityRank, a.priorityRank);
                }
            };

    private static final long MIN_WORKER_SAMPLE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);
    private static final long MAX_SAMPLE_OVERHEAD_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);
    private static final long RESERVATION_STALE_MIN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long RATIO_STALE_MIN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final double RATIO_SHIFT_THRESHOLD = 0.25D;
    private static final double EWMA_ALPHA_STEADY = 0.35D;
    private static final double EWMA_ALPHA_SHIFT = 0.60D;
    private static final double CPU_HYSTERESIS_BAND = 0.10D;
    private static final double WHOLE_HOST_PROTECT_THRESHOLD = 0.90D;

    static final BudgetGroup SHARED_BUDGET = new BudgetGroup("shared", 0);
    static final CpuWatchman INSTANCE = new CpuWatchman();

    final Map<ThreadPoolExecutor, PoolEntry> holder = Collections.synchronizedMap(
            new ReferenceIdentityMap<>(AbstractReferenceMap.ReferenceStrength.WEAK, AbstractReferenceMap.ReferenceStrength.HARD, 8, 0.75F));
    final Object budgetLock = new Object();
    private final Object controlCycleLock = new Object();
    final AtomicInteger unknownTargetDependencyWaiters = new AtomicInteger();
    final AtomicBoolean woken = new AtomicBoolean();
    final LongAdder invalidCpuSampleCount = new LongAdder();
    final LongAdder samplingOverBudgetCount = new LongAdder();

    volatile CpuMetricsProvider metricsProvider = new JvmCpuMetricsProvider();
    volatile boolean shutdown;
    volatile boolean autoControlPaused;
    volatile double cachedCpuUtil = -1D;
    volatile boolean cachedCpuValid;
    volatile boolean cpuThrottled;
    volatile long lastCpuSampleNanos;
    volatile long lastValidCpuSampleNanos;
    volatile long lastCpuSampleCostNanos;
    volatile long cpuSampleAttemptEpoch;
    volatile long validCpuSampleEpoch;

    private final Thread controlThread;

    private CpuWatchman() {
        int priority = Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1);
        Thread t = ThreadPool.newThreadFactory("watchman", priority).newThread(this::controlLoop);
        this.controlThread = t;
        t.start();
    }

    void signal(ThreadPool pool) {
        if (shutdown || pool == null || pool.isShutdown()) {
            return;
        }
        if (pool.signalPending.compareAndSet(false, true)) {
            wakeController();
        }
    }

    void wakeController() {
        if (shutdown) {
            return;
        }
        if (woken.compareAndSet(false, true)) {
            LockSupport.unpark(controlThread);
        }
    }

    void onUnknownTargetDependencyEnter() {
        unknownTargetDependencyWaiters.incrementAndGet();
        wakeController();
    }

    void onUnknownTargetDependencyExit() {
        unknownTargetDependencyWaiters.updateAndGet(v -> Math.max(0, v - 1));
        wakeController();
    }

    private void controlLoop() {
        while (!shutdown) {
            try {
                if (autoControlPaused) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5L));
                    continue;
                }
                long sleepNanos = runControlCycle();
                if (!shutdown && !woken.get()) {
                    LockSupport.parkNanos(Math.max(TimeUnit.MILLISECONDS.toNanos(1L), sleepNanos));
                }
            } catch (Throwable e) {
                if (!shutdown) {
                    log.warn("CpuWatchman control cycle error", e);
                }
            }
        }
    }

    long runControlCycle() {
        synchronized (controlCycleLock) {
            woken.set(false);
            if (shutdown) {
                return 0L;
            }
            RxConfig.ThreadPoolConfig conf = RxConfig.INSTANCE.threadPool;
            CpuMetricsProvider provider = this.metricsProvider;
            long nowNanos = provider.nanoTime();
            long nowMillis = provider.currentTimeMillis();
            long activeSamplingNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(20L, conf.activeSamplingMillis));
            long idleSamplingNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(conf.activeSamplingMillis, conf.idleSamplingMillis));

            List<SnapshotItem> snapshot = snapshotEntries();
            if (snapshot.size() > 1) {
                Collections.sort(snapshot, SNAPSHOT_COMPARATOR);
            }

            boolean anyActive = unknownTargetDependencyWaiters.get() > 0;
            boolean anyUrgentCompensation = false;
            boolean anyUrgentSignal = false;
            for (SnapshotItem item : snapshot) {
                ThreadPool tp = item.pool;
                if (tp.isShutdown()) {
                    continue;
                }
                tp.reclaimUnstartedWorkers(false);
                boolean sig = tp.signalPending.get();
                if (tp.isDemandActive() || sig) {
                    anyActive = true;
                }
                if (sig) {
                    anyUrgentSignal = true;
                }
                int depBlocked = tp.dependencyBlockedWorkers.get() + tp.incomingDependencyWaiters.get();
                if (tp.compensationMax > 0
                        && tp.runnableQueuedCount() > tp.idleWorkerCount() + tp.startingWorkerCount()
                        && (depBlocked > tp.compensationTarget
                        || (unknownTargetDependencyWaiters.get() > 0 && tp.effectiveWorkerCount() == 0))) {
                    anyUrgentCompensation = true;
                }
            }

            // Phase 0: Fast Managed Blocking compensation before any potentially slow OS CPU MXBean query.
            if (anyUrgentCompensation) {
                for (SnapshotItem item : snapshot) {
                    if (!item.pool.isShutdown()) {
                        applyImmediateCompensation(item.pool, item.entry);
                    }
                }
            }

            long baseCpuIntervalNanos = anyActive ? activeSamplingNanos : idleSamplingNanos;
            long costBackedIntervalNanos = lastCpuSampleCostNanos > MAX_SAMPLE_OVERHEAD_NANOS
                    ? Math.min(idleSamplingNanos, lastCpuSampleCostNanos * 4L)
                    : baseCpuIntervalNanos;
            long cpuIntervalNanos = Math.max(baseCpuIntervalNanos, costBackedIntervalNanos);
            boolean cpuSampleDue = lastCpuSampleNanos == 0L || nowNanos - lastCpuSampleNanos >= cpuIntervalNanos;
            boolean deferSlowCpuSample = cpuSampleDue
                    && lastCpuSampleNanos > 0L
                    && lastCpuSampleCostNanos > MAX_SAMPLE_OVERHEAD_NANOS
                    && anyUrgentSignal;

            if (cpuSampleDue && !deferSlowCpuSample) {
                sampleCpuUtilization(provider, conf, activeSamplingNanos);
                nowNanos = provider.nanoTime();
                nowMillis = provider.currentTimeMillis();
            }

            boolean stillActive = false;
            long samplingOverheadNanos = 0L;
            for (SnapshotItem item : snapshot) {
                ThreadPool tp = item.pool;
                PoolEntry entry = item.entry;
                if (tp == null || entry == null || tp.isShutdown()) {
                    continue;
                }
                long sampleStart = provider.nanoTime();
                boolean poolActive = evaluateThreadPool(tp, entry, provider, conf, nowNanos, nowMillis, activeSamplingNanos, idleSamplingNanos);
                samplingOverheadNanos += Math.max(0L, provider.nanoTime() - sampleStart);
                if (poolActive) {
                    stillActive = true;
                }
            }

            if (deferSlowCpuSample && !shutdown) {
                sampleCpuUtilization(provider, conf, activeSamplingNanos);
            }

            long nextSleepNanos = (stillActive || unknownTargetDependencyWaiters.get() > 0) ? activeSamplingNanos : idleSamplingNanos;
            if (samplingOverheadNanos > MAX_SAMPLE_OVERHEAD_NANOS) {
                samplingOverBudgetCount.increment();
                nextSleepNanos = Math.min(idleSamplingNanos, nextSleepNanos * 2L);
            }
            return nextSleepNanos;
        }
    }

    private void applyImmediateCompensation(ThreadPool pool, PoolEntry entry) {
        if (pool.compensationMax <= 0 || pool.isShutdown()) {
            return;
        }
        int queued = pool.runnableQueuedCount();
        int idle = pool.idleWorkerCount();
        int starting = pool.startingWorkerCount();
        int runnableNeed = Math.max(0, queued - idle - starting);
        if (runnableNeed <= 0) {
            return;
        }
        int depBlocked = pool.dependencyBlockedWorkers.get() + pool.incomingDependencyWaiters.get();
        int desiredComp = Math.min(pool.compensationMax, depBlocked);
        int oldNormalTarget;
        int oldCompTarget;
        int blockGrowth;
        int desiredCore;
        BudgetGroup group = entry != null && entry.budgetGroup != null ? entry.budgetGroup : pool.budgetGroup;
        synchronized (budgetLock) {
            if (pool.isShutdown()) {
                return;
            }
            oldNormalTarget = pool.normalTarget;
            oldCompTarget = pool.compensationTarget;
            int blockedNeed = Math.max(0, desiredComp - pool.compensationTarget);
            if (blockedNeed == 0 && unknownTargetDependencyWaiters.get() > 0 && pool.effectiveWorkerCount() == 0) {
                blockedNeed = 1;
            }
            if (blockedNeed <= 0) {
                return;
            }
            int compRemaining = Math.max(0, pool.compensationMax - pool.compensationTarget);
            int poolHardRemaining = Math.max(0, pool.maxPoolSize - pool.footprint());
            int globalRemaining = group != null ? Math.max(0, group.effectiveMaxThreads() - group.totalFootprint()) : Integer.MAX_VALUE;
            blockGrowth = Math.max(0, min4(blockedNeed, runnableNeed, compRemaining, Math.min(poolHardRemaining, globalRemaining)));
            if (blockGrowth <= 0) {
                return;
            }
            pool.compensationTarget += blockGrowth;
            pool.compensationGrowthCount.add(blockGrowth);
            desiredCore = Math.max(pool.minIdleSize, Math.min(pool.maxPoolSize, pool.normalTarget + pool.compensationTarget));
            pool.appliedCoreTarget = desiredCore;
        }
        boolean applied = pool.applyCoreTarget(desiredCore, true);
        if (!applied) {
            synchronized (budgetLock) {
                pool.compensationTarget = Math.min(pool.compensationTarget, oldCompTarget);
                pool.appliedCoreTarget = Math.max(pool.minIdleSize, Math.min(pool.maxPoolSize, pool.normalTarget + pool.compensationTarget));
            }
            return;
        }
        recordResizeMetric("grow", "compensation", oldNormalTarget + oldCompTarget, desiredCore, pool.poolName);
    }

    private static int computePriorityRank(ThreadPool tp) {
        if (tp.runnableQueuedCount() > 0 && tp.liveWorkerCount() + tp.startingWorkerCount() == 0) {
            return 3;
        }
        return tp.controlReserve() > 0 ? 2 : 1;
    }

    private List<SnapshotItem> snapshotEntries() {
        synchronized (holder) {
            if (holder.isEmpty()) {
                return Collections.emptyList();
            }
            List<SnapshotItem> list = new ArrayList<>(holder.size());
            for (Map.Entry<ThreadPoolExecutor, PoolEntry> e : holder.entrySet()) {
                ThreadPoolExecutor key = e.getKey();
                PoolEntry val = e.getValue();
                if (key instanceof ThreadPool && val != null && !key.isShutdown()) {
                    ThreadPool tp = (ThreadPool) key;
                    list.add(new SnapshotItem(tp, val, computePriorityRank(tp)));
                }
            }
            return list;
        }
    }

    private void sampleCpuUtilization(CpuMetricsProvider provider, RxConfig.ThreadPoolConfig conf,
            long activeSamplingNanos) {
        long startNanos = provider.nanoTime();
        double sysRaw = provider.systemCpuLoad();
        double procRaw = provider.processCpuLoad();
        long afterNanos = provider.nanoTime();
        long sampleCostNanos = Math.max(0L, afterNanos - startNanos);
        lastCpuSampleCostNanos = sampleCostNanos;
        if (sampleCostNanos > MAX_SAMPLE_OVERHEAD_NANOS) {
            samplingOverBudgetCount.increment();
        }
        double sys = normalizeUnitCpuLoad(sysRaw);
        double proc = normalizeUnitCpuLoad(procRaw);
        double combined = combineCpuLoad(sys, proc, conf.watchSystemCpu);
        cpuSampleAttemptEpoch++;
        lastCpuSampleNanos = afterNanos;
        if (combined < 0D) {
            // Invalid sample: do NOT increment validCpuSampleEpoch and do NOT release unverified reservations.
            cachedCpuValid = false;
            cachedCpuUtil = -1D;
            invalidCpuSampleCount.increment();
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("rx.thread_pool.cpu_load.invalid.count", 1D,
                        "sys=" + sysRaw + ",proc=" + procRaw);
            }
            return;
        }

        cachedCpuUtil = combined;
        cachedCpuValid = true;
        lastValidCpuSampleNanos = afterNanos;
        long nextValidEpoch = ++validCpuSampleEpoch;

        double highThreshold = Math.min(0.99D, Math.max(0.10D, conf.targetCpu / 100.0D));
        double resumeThreshold = Math.max(0.10D, highThreshold - CPU_HYSTERESIS_BAND);
        if (combined >= highThreshold) {
            cpuThrottled = true;
        } else if (cpuThrottled && combined <= resumeThreshold) {
            cpuThrottled = false;
        }

        // Only fresh VALID CPU feedback absorbs previously reserved CPU headroom.
        synchronized (budgetLock) {
            if (SHARED_BUDGET.pendingCpuReservation > 0D
                    && nextValidEpoch > SHARED_BUDGET.pendingCpuValidEpoch
                    && afterNanos - SHARED_BUDGET.lastReservationNanos >= activeSamplingNanos) {
                SHARED_BUDGET.pendingCpuReservation = 0D;
            }
        }
    }

    static double normalizeUnitCpuLoad(double rawLoad) {
        if (Double.isNaN(rawLoad) || Double.isInfinite(rawLoad) || rawLoad < 0D) {
            return -1D;
        }
        return Math.min(1D, rawLoad);
    }

    static double combineCpuLoad(double sysUnit, double procUnit, boolean watchSystemCpu) {
        if (sysUnit < 0D && procUnit < 0D) {
            return -1D;
        }
        if (sysUnit < 0D) {
            return procUnit;
        }
        if (procUnit < 0D) {
            return sysUnit;
        }
        if (watchSystemCpu || sysUnit >= WHOLE_HOST_PROTECT_THRESHOLD) {
            return Math.max(sysUnit, procUnit);
        }
        return procUnit;
    }

    Decimal normalizeCpuLoad(double rawLoad) {
        double unit = normalizeUnitCpuLoad(rawLoad);
        if (unit < 0D) {
            return null;
        }
        return Decimal.valueOf(unit * 100D);
    }

    private boolean evaluateThreadPool(ThreadPool pool, PoolEntry entry, CpuMetricsProvider provider,
            RxConfig.ThreadPoolConfig conf, long nowNanos, long nowMillis,
            long activeSamplingNanos, long idleSamplingNanos) {
        pool.signalPending.set(false);
        if (pool.isShutdown()) {
            return false;
        }

        if (nowMillis - entry.lastDiagnosticMillis >= Math.max(1000L, conf.idleSamplingMillis)) {
            entry.lastDiagnosticMillis = nowMillis;
            pool.recordDiagnosticMetrics(entry);
        }

        if (!pool.dynamic && pool.compensationMax <= 0) {
            return false;
        }

        int queued = pool.runnableQueuedCount();
        int live = pool.liveWorkerCount();
        int active = pool.activeWorkerCount();
        int idle = Math.max(0, live - active);
        int starting = pool.startingWorkerCount();
        int depBlocked = pool.dependencyBlockedWorkers.get() + pool.incomingDependencyWaiters.get();
        boolean demandActive = queued > 0 || depBlocked > 0;
        pool.samplingActive = demandActive;

        if (demandActive) {
            if (entry.lastWorkerSampleNanos == 0L || nowNanos - entry.lastWorkerSampleNanos >= activeSamplingNanos) {
                sampleWorkerCpuRatio(pool, entry, provider, nowNanos, activeSamplingNanos);
            }
        } else {
            entry.lockContentionDetected = false;
            entry.lastQueueAgeMillis = 0L;
            // Invalidate historical worker CPU ratio once pool becomes fully idle so next burst doesn't reuse stale profile.
            if (active == 0 && entry.ratioConfident && entry.lastValidRatioNanos > 0L) {
                entry.resetRatioState(pool);
            }
        }

        int desiredCore;
        int normalGrowth = 0;
        int blockGrowth = 0;
        int oldNormalTarget;
        int oldCompTarget;
        boolean shrank = false;
        BudgetGroup group = entry.budgetGroup != null ? entry.budgetGroup : pool.budgetGroup;
        double reservedCpuDelta = 0D;
        long reservationStaleNanos = Math.max(activeSamplingNanos * 5L, RESERVATION_STALE_MIN_NANOS);

        synchronized (budgetLock) {
            if (pool.isShutdown()) {
                return false;
            }
            maybeExpireReservationLocked(group, entry, nowNanos, activeSamplingNanos, reservationStaleNanos);

            oldNormalTarget = pool.normalTarget;
            oldCompTarget = pool.compensationTarget;

            // 1. Managed Blocking Compensation (independent of CPU watermark)
            int desiredComp = Math.min(pool.compensationMax, depBlocked);
            if (desiredComp < pool.compensationTarget) {
                pool.compensationTarget = desiredComp;
            }

            int runnableNeed = Math.max(0, queued - idle - starting);
            if (pool.compensationMax > 0 && runnableNeed > 0) {
                int blockedNeed = Math.max(0, desiredComp - pool.compensationTarget);
                if (blockedNeed == 0 && unknownTargetDependencyWaiters.get() > 0 && pool.effectiveWorkerCount() == 0) {
                    blockedNeed = 1;
                }
                if (blockedNeed > 0) {
                    int compRemaining = Math.max(0, pool.compensationMax - pool.compensationTarget);
                    int poolHardRemaining = Math.max(0, pool.maxPoolSize - pool.footprint());
                    int globalRemaining = group != null ? Math.max(0, group.effectiveMaxThreads() - group.totalFootprint()) : Integer.MAX_VALUE;
                    blockGrowth = Math.max(0, min4(blockedNeed, runnableNeed, compRemaining, Math.min(poolHardRemaining, globalRemaining)));
                    if (blockGrowth > 0) {
                        pool.compensationTarget += blockGrowth;
                        pool.compensationGrowthCount.add(blockGrowth);
                    }
                }
            }

            // 2. Normal Demand Scaling (bounded by CPU headroom, dynamic step, pool/global budgets)
            int remainingDemand = Math.max(0, queued - idle - starting - blockGrowth);
            if (pool.dynamic && remainingDemand > 0) {
                entry.idleSinceNanos = 0L;
                int normalRemaining = Math.max(0, pool.normalMaxPoolSize - pool.normalTarget);
                int poolHardRemaining = Math.max(0, pool.maxPoolSize - Math.max(pool.footprint(), pool.normalTarget + pool.compensationTarget));
                int globalRemaining = group != null
                        ? Math.max(0, group.effectiveMaxThreads() - group.totalFootprint() - blockGrowth)
                        : Integer.MAX_VALUE;
                // Keep at least 1 slot for Global when Net tries to consume the very last shared slot.
                if (group == SHARED_BUDGET && pool.controlReserve() > 0 && globalRemaining == 1 && group.reservesSlotForGlobal()) {
                    globalRemaining = 0;
                }
                int capacityCap = Math.min(normalRemaining, Math.min(poolHardRemaining, globalRemaining));
                if (capacityCap > 0) {
                    int effectiveWorkers = Math.max(1, pool.effectiveWorkerCount());
                    int step = computeDynamicStep(effectiveWorkers, conf.growthFactor, conf.maxGrowthStep);
                    int cores = conf.resolveEffectiveCpuCores();
                    double uTarget = resolveTargetCpu(conf, entry.waterMark);
                    boolean cpuFresh = cachedCpuValid
                            && lastValidCpuSampleNanos > 0L
                            && (nowNanos - lastValidCpuSampleNanos <= Math.max(idleSamplingNanos * 2L, TimeUnit.SECONDS.toNanos(10L)));
                    boolean throttled = cpuThrottled || (cpuFresh && cachedCpuUtil >= uTarget);
                    double pendingCpu = group != null ? group.pendingCpuReservation : entry.localPendingCpuReservation;

                    if (!throttled && !entry.lockContentionDetected) {
                        if (cpuFresh && entry.ratioConfident && entry.workerCpuRatioEwma >= 0D) {
                            double hCpu = cores * Math.max(0D, uTarget - cachedCpuUtil);
                            double hAvailable = Math.max(0D, hCpu - pendingCpu);
                            double denom = Math.max(entry.workerCpuRatioEwma, conf.minWorkerCpuRatio);
                            int cpuGrowth = (int) Math.floor((hAvailable / denom) + 1e-9D);
                            normalGrowth = Math.max(0, min4(remainingDemand, cpuGrowth, step, capacityCap));
                            if (normalGrowth > 0) {
                                reservedCpuDelta = normalGrowth * denom;
                                reserveCpuHeadroomLocked(group, entry, reservedCpuDelta, nowNanos);
                            }
                        } else if (!cpuFresh || cachedCpuUtil < uTarget) {
                            // CPU invalid/stale or R not yet confident: unified rate-limited +1 probe respecting pending reservations
                            double probeCost = Math.max(0.25D, entry.workerCpuRatioEwma > 0D ? entry.workerCpuRatioEwma : 0.25D);
                            boolean headroomAllowsProbe = !cpuFresh
                                    || (cores * Math.max(0D, uTarget - cachedCpuUtil) - pendingCpu) >= Math.min(probeCost, 0.10D);
                            long lastProbe = group != null ? group.lastProbeNanos : entry.lastProbeNanos;
                            boolean intervalOk = lastProbe == 0L || (nowNanos - lastProbe >= activeSamplingNanos);
                            if (headroomAllowsProbe && intervalOk) {
                                // When CPU is invalid/stale, also avoid probing if an unverified reservation is still active.
                                boolean canProbeInvalid = cpuFresh || pendingCpu <= 0D;
                                if (canProbeInvalid) {
                                    normalGrowth = Math.max(0, Math.min(remainingDemand, Math.min(1, capacityCap)));
                                    if (normalGrowth > 0) {
                                        entry.lastProbeNanos = nowNanos;
                                        if (group != null) {
                                            group.lastProbeNanos = nowNanos;
                                            group.lastProbedPool = pool;
                                        }
                                        reservedCpuDelta = probeCost;
                                        reserveCpuHeadroomLocked(group, entry, reservedCpuDelta, nowNanos);
                                    }
                                }
                            }
                        }
                    }

                    if (normalGrowth > 0) {
                        pool.normalTarget += normalGrowth;
                        pool.demandGrowthCount.add(normalGrowth);
                    }
                }
            } else if (pool.dynamic && queued == 0 && depBlocked == 0 && active < pool.normalTarget && pool.normalTarget > pool.minIdleSize) {
                // 3. Slow Shrink after sustained idle
                if (entry.idleSinceNanos == 0L) {
                    entry.idleSinceNanos = nowNanos;
                } else {
                    long shrinkIdleNanos = TimeUnit.SECONDS.toNanos(Math.max(1, conf.shrinkIdleSeconds));
                    long shrinkCooldownNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, conf.resizeCooldownMillis));
                    if (nowNanos - entry.idleSinceNanos >= shrinkIdleNanos
                            && (entry.lastShrinkNanos == 0L || nowNanos - entry.lastShrinkNanos >= shrinkCooldownNanos)) {
                        pool.normalTarget = Math.max(pool.minIdleSize, pool.normalTarget - 1);
                        entry.lastShrinkNanos = nowNanos;
                        shrank = true;
                        pool.shrinkCount.increment();
                    }
                }
            } else if (queued > 0 || active >= pool.normalTarget || depBlocked > 0) {
                entry.idleSinceNanos = 0L;
            }

            desiredCore = Math.max(pool.minIdleSize, Math.min(pool.maxPoolSize, pool.normalTarget + pool.compensationTarget));
            pool.appliedCoreTarget = desiredCore;
        }

        boolean applied = pool.applyCoreTarget(desiredCore, queued > 0);
        if (!applied && (normalGrowth > 0 || blockGrowth > 0)) {
            synchronized (budgetLock) {
                pool.normalTarget = Math.min(pool.normalTarget, oldNormalTarget);
                pool.compensationTarget = Math.min(pool.compensationTarget, oldCompTarget);
                pool.appliedCoreTarget = Math.max(pool.minIdleSize, Math.min(pool.maxPoolSize, pool.normalTarget + pool.compensationTarget));
                if (reservedCpuDelta > 0D) {
                    releaseCpuHeadroomLocked(group, entry, reservedCpuDelta);
                }
            }
            return true;
        }

        if (normalGrowth > 0 || blockGrowth > 0) {
            recordResizeMetric("grow", blockGrowth > 0 ? "compensation" : "demand",
                    oldNormalTarget + oldCompTarget, desiredCore, pool.poolName);
            if (log.isDebugEnabled()) {
                log.debug("{} scale up normal={} comp={} desired={} queued={} active={} idle={} depBlocked={} cpu={} R={}",
                        pool, pool.normalTarget, pool.compensationTarget, desiredCore, queued, active, idle,
                        depBlocked, cachedCpuValid ? String.format("%.2f", cachedCpuUtil) : "invalid",
                        entry.ratioConfident ? String.format("%.3f", entry.workerCpuRatioEwma) : "unknown");
            }
        } else if (shrank) {
            recordResizeMetric("shrink", "idle", oldNormalTarget + oldCompTarget, desiredCore, pool.poolName);
            if (log.isDebugEnabled()) {
                log.debug("{} scale down normal={} comp={} desired={}", pool, pool.normalTarget, pool.compensationTarget, desiredCore);
            }
        }

        return demandActive || (pool.normalTarget > pool.minIdleSize && entry.idleSinceNanos > 0L && queued == 0 && conf.shrinkIdleSeconds <= 2);
    }

    private void maybeExpireReservationLocked(BudgetGroup group, PoolEntry entry, long nowNanos,
            long activeSamplingNanos, long staleNanos) {
        if (group != null && group.pendingCpuReservation > 0D) {
            boolean absorbedByValid = cachedCpuValid
                    && validCpuSampleEpoch > group.pendingCpuValidEpoch
                    && nowNanos - group.lastReservationNanos >= activeSamplingNanos;
            boolean expiredStale = nowNanos - group.lastReservationNanos >= staleNanos;
            if (absorbedByValid || expiredStale) {
                group.pendingCpuReservation = 0D;
            }
        }
        if (entry.localPendingCpuReservation > 0D) {
            boolean absorbedByValid = cachedCpuValid
                    && validCpuSampleEpoch > entry.localPendingCpuValidEpoch
                    && nowNanos - entry.localLastReservationNanos >= activeSamplingNanos;
            boolean expiredStale = nowNanos - entry.localLastReservationNanos >= staleNanos;
            if (absorbedByValid || expiredStale) {
                entry.localPendingCpuReservation = 0D;
            }
        }
    }

    private void reserveCpuHeadroomLocked(BudgetGroup group, PoolEntry entry, double cpuDelta, long nowNanos) {
        if (group != null) {
            group.pendingCpuReservation += cpuDelta;
            group.pendingCpuValidEpoch = validCpuSampleEpoch;
            group.lastReservationNanos = nowNanos;
        } else {
            entry.localPendingCpuReservation += cpuDelta;
            entry.localPendingCpuValidEpoch = validCpuSampleEpoch;
            entry.localLastReservationNanos = nowNanos;
        }
    }

    private void releaseCpuHeadroomLocked(BudgetGroup group, PoolEntry entry, double cpuDelta) {
        if (group != null) {
            group.pendingCpuReservation = Math.max(0D, group.pendingCpuReservation - cpuDelta);
        } else {
            entry.localPendingCpuReservation = Math.max(0D, entry.localPendingCpuReservation - cpuDelta);
        }
    }

    private void sampleWorkerCpuRatio(ThreadPool pool, PoolEntry entry, CpuMetricsProvider provider,
            long nowNanos, long activeSamplingNanos) {
        entry.lastWorkerSampleNanos = nowNanos;

        long headEnqueueNanos = pool.peekHeadEnqueueNanos();
        entry.lastQueueAgeMillis = headEnqueueNanos > 0L ? TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNanos - headEnqueueNanos)) : 0L;

        if (!provider.isThreadCpuTimeAvailable()) {
            entry.resetRatioState(pool);
            entry.lockContentionDetected = detectLockContention(pool);
            return;
        }

        long sumCpuDelta = 0L;
        long sumWallDelta = 0L;
        int validSamples = 0;
        int activeObserved = 0;
        int blockedOnMonitor = 0;

        for (ThreadPool.PoolWorkerThread w : pool.workers) {
            if (!w.isAlive()) {
                w.sampleLastCpuNanos = -1L;
                w.sampleLastEpoch = -1L;
                continue;
            }
            long epoch1 = w.taskEpoch;
            boolean exec = w.executing;
            int blockDepth = w.managedBlockDepth;
            if (!exec || blockDepth > 0) {
                w.sampleLastCpuNanos = -1L;
                w.sampleLastEpoch = -1L;
                continue;
            }
            activeObserved++;
            if (w.getState() == Thread.State.BLOCKED) {
                blockedOnMonitor++;
            }

            long startNanos = w.taskStartNanos;
            long wallTotal = w.activeWallNanosTotal + (startNanos > 0L ? Math.max(0L, nowNanos - startNanos) : 0L);
            long blockedTotal = w.managedBlockedNanosTotal;
            long cpuNanos = provider.threadCpuTimeNanos(w.threadId);
            long epoch2 = w.taskEpoch;
            if (cpuNanos < 0L || !w.executing || w.managedBlockDepth > 0) {
                w.sampleLastCpuNanos = -1L;
                w.sampleLastEpoch = -1L;
                continue;
            }

            long prevCpu = w.sampleLastCpuNanos;
            long prevWall = w.sampleLastActiveWallNanos;
            long prevBlocked = w.sampleLastBlockedNanos;
            long prevEpoch = w.sampleLastEpoch;
            long prevSnapshotNanos = w.sampleLastSnapshotNanos;

            w.sampleLastCpuNanos = cpuNanos;
            w.sampleLastActiveWallNanos = wallTotal;
            w.sampleLastBlockedNanos = blockedTotal;
            w.sampleLastEpoch = epoch2;
            w.sampleLastSnapshotNanos = nowNanos;

            if (prevCpu >= 0L && cpuNanos >= prevCpu) {
                long deltaBlocked = Math.max(0L, blockedTotal - prevBlocked);
                long deltaWall;
                if (prevEpoch == epoch1 && epoch1 == epoch2 && prevSnapshotNanos > 0L && nowNanos > prevSnapshotNanos) {
                    deltaWall = (nowNanos - prevSnapshotNanos) - deltaBlocked;
                } else if (wallTotal > prevWall) {
                    deltaWall = (wallTotal - prevWall) - deltaBlocked;
                } else {
                    deltaWall = 0L;
                }
                long deltaCpu = cpuNanos - prevCpu;
                if (deltaWall >= MIN_WORKER_SAMPLE_WINDOW_NANOS) {
                    long clampedCpu = Math.min(deltaCpu, deltaWall);
                    sumCpuDelta += clampedCpu;
                    sumWallDelta += deltaWall;
                    validSamples++;
                }
            }
        }

        entry.lockContentionDetected = activeObserved > 0 && (blockedOnMonitor * 2 >= activeObserved);

        if (validSamples > 0 && sumWallDelta > 0L) {
            double rSample = Math.max(0D, Math.min(1D, (double) sumCpuDelta / (double) sumWallDelta));
            if (!entry.ratioConfident || entry.workerCpuRatioEwma < 0D) {
                entry.workerCpuRatioEwma = rSample;
                entry.ratioConfident = true;
            } else {
                double diff = Math.abs(rSample - entry.workerCpuRatioEwma);
                double alpha = diff > RATIO_SHIFT_THRESHOLD ? EWMA_ALPHA_SHIFT : EWMA_ALPHA_STEADY;
                entry.workerCpuRatioEwma = alpha * rSample + (1D - alpha) * entry.workerCpuRatioEwma;
                entry.ratioConfident = true;
            }
            entry.lastValidRatioNanos = nowNanos;
        } else if (entry.ratioConfident && entry.lastValidRatioNanos > 0L) {
            long staleWindow = Math.max(activeSamplingNanos * 5L, RATIO_STALE_MIN_NANOS);
            if (nowNanos - entry.lastValidRatioNanos >= staleWindow) {
                entry.ratioConfident = false;
                entry.workerCpuRatioEwma = -1D;
                entry.lastValidRatioNanos = 0L;
            }
        }
    }

    private static boolean detectLockContention(ThreadPool pool) {
        int activeObserved = 0;
        int blockedOnMonitor = 0;
        for (ThreadPool.PoolWorkerThread w : pool.workers) {
            if (w.executing && w.managedBlockDepth == 0) {
                activeObserved++;
                if (w.getState() == Thread.State.BLOCKED) {
                    blockedOnMonitor++;
                }
            }
        }
        return activeObserved > 0 && (blockedOnMonitor * 2 >= activeObserved);
    }

    static int computeDynamicStep(int effectiveWorkers, double growthFactor, int maxGrowthStep) {
        int safeWorkers = Math.max(1, effectiveWorkers);
        double safeFactor = growthFactor > 0D ? growthFactor : 0.5D;
        int safeMaxStep = Math.max(1, maxGrowthStep);
        int raw = (int) Math.ceil(safeWorkers * safeFactor);
        return Math.min(safeMaxStep, Math.max(1, raw));
    }

    private static double resolveTargetCpu(RxConfig.ThreadPoolConfig conf, IntWaterMark waterMark) {
        int target = conf.targetCpu > 0 ? conf.targetCpu : 70;
        if (waterMark != null && waterMark.getHigh() > 0 && waterMark.getHigh() < target) {
            target = waterMark.getHigh();
        }
        return Math.min(0.99D, Math.max(0.10D, target / 100.0D));
    }

    private static int min4(int a, int b, int c, int d) {
        return Math.min(Math.min(a, b), Math.min(c, d));
    }

    PoolEntry entryOf(ThreadPoolExecutor pool) {
        synchronized (holder) {
            return holder.get(pool);
        }
    }

    void setAutoControlPausedForTest(boolean paused) {
        this.autoControlPaused = paused;
        if (!paused) {
            wakeController();
        }
    }

    void resetMetricsProviderForTest(CpuMetricsProvider provider) {
        synchronized (controlCycleLock) {
            synchronized (budgetLock) {
                this.autoControlPaused = false;
                this.metricsProvider = provider != null ? provider : new JvmCpuMetricsProvider();
                this.cachedCpuUtil = -1D;
                this.cachedCpuValid = false;
                this.cpuThrottled = false;
                this.lastCpuSampleNanos = 0L;
                this.lastValidCpuSampleNanos = 0L;
                this.lastCpuSampleCostNanos = 0L;
                this.cpuSampleAttemptEpoch = 0L;
                this.validCpuSampleEpoch = 0L;
                SHARED_BUDGET.pendingCpuReservation = 0D;
                SHARED_BUDGET.pendingCpuValidEpoch = 0L;
                SHARED_BUDGET.lastReservationNanos = 0L;
                SHARED_BUDGET.lastProbeNanos = 0L;
            }
        }
    }

    private void recordResizeMetric(String action, String reason, int before, int after, String poolName) {
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.thread_pool.resize.count", 1D,
                    "pool=" + sanitizeTag(poolName) + ",action=" + action + ",reason=" + reason + ",before=" + before + ",after=" + after);
        }
    }

    private static String sanitizeTag(String value) {
        if (value == null || value.length() == 0) {
            return "unknown";
        }
        return value.replace(',', '_').replace('\r', ' ').replace('\n', ' ');
    }

    public void register(@NonNull ThreadPoolExecutor pool, @NonNull IntWaterMark waterMark) {
        register(pool, waterMark, pool instanceof ThreadPool ? ((ThreadPool) pool).budgetGroup : null);
    }

    public void register(@NonNull ThreadPoolExecutor pool, @NonNull IntWaterMark waterMark, BudgetGroup budgetGroup) {
        if (shutdown) {
            return;
        }
        if (waterMark.getLow() < 0) {
            waterMark.setLow(0);
        }
        if (waterMark.getHigh() > 100) {
            waterMark.setHigh(100);
        }
        if (waterMark.getLow() > waterMark.getHigh()) {
            throw new InvalidException("waterMark low > high");
        }

        PoolEntry entry = new PoolEntry(waterMark, budgetGroup);
        synchronized (holder) {
            PoolEntry prev = holder.put(pool, entry);
            if (prev != null && prev.budgetGroup != null && pool instanceof ThreadPool) {
                prev.budgetGroup.members.remove(pool);
            }
        }
        if (budgetGroup != null && pool instanceof ThreadPool) {
            ((ThreadPool) pool).budgetGroup = budgetGroup;
            budgetGroup.members.add((ThreadPool) pool);
        }
    }

    public void unregister(@NonNull ThreadPoolExecutor pool) {
        PoolEntry removed;
        synchronized (holder) {
            removed = holder.remove(pool);
        }
        if (removed != null && removed.budgetGroup != null && pool instanceof ThreadPool) {
            removed.budgetGroup.members.remove(pool);
        } else if (pool instanceof ThreadPool && ((ThreadPool) pool).budgetGroup != null) {
            ((ThreadPool) pool).budgetGroup.members.remove(pool);
        }
    }

    public synchronized void shutdown() {
        if (shutdown) {
            return;
        }
        shutdown = true;
        synchronized (holder) {
            holder.clear();
        }
        SHARED_BUDGET.members.clear();
        LockSupport.unpark(controlThread);
    }
}
