package org.rx.core;

import io.netty.util.concurrent.FastThreadLocal;
import lombok.Getter;
import lombok.NonNull;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;
import org.rx.util.function.BiAction;
import org.rx.util.function.Func;
import org.rx.util.function.PredicateFunc;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.rx.core.Extends.tryClose;

@Slf4j
@ToString
public class ObjectPool<T> extends Disposable {
    static final int RETIRE_CLOSE = 0;
    static final int RETIRE_VALIDATE = 1;
    static final int RETIRE_IDLE_TIMEOUT = 3;
    static final int RETIRE_LEAKED = 4;
    static final int RETIRE_EXPIRED = 5;
    static final int RETIRE_OVER_CAPACITY = 6;

    public interface Lease<T> extends AutoCloseable {
        T get();

        boolean isReleased();

        /**
         * Returns {@code true} iff this lease has not been released and still owns its active borrowed generation
         * in an open pool (returns {@code false} if the pool force-retired the resource via {@code closeObjectOnLeak}
         * or closed).
         */
        default boolean isValid() {
            return !isReleased();
        }

        /**
         * Returns {@code true} iff the underlying pooled object or this borrow generation has been retired
         * (e.g. via {@link #discard()}, {@code closeObjectOnLeak}, or pool {@code close()}).
         */
        default boolean isRetired() {
            return false;
        }

        void recycle();

        void discard();

        @Override
        default void close() {
            recycle();
        }

        /**
         * Wraps a non-pooled / shared resource in an idempotent {@link Lease} handle
         * without adding a separate Lease type or forcing non-pooled ownership into pool state.
         */
        static <T> Lease<T> unpooled(T value, Runnable onRecycle, Runnable onDiscard) {
            return new UnpooledLease<>(value, onRecycle, onDiscard);
        }
    }

    /**
     * Optional shared admission/creation budget (e.g. group-level total resource and in-flight create cap).
     * Invoked strictly on slow create/destroy paths — never on hot idle borrow/recycle hits.
     */
    public interface AdmissionBudget {
        boolean tryAcquireCreate();

        default void releaseInFlight() {
        }

        void releaseResource();

        default int remainingAllowance() {
            return Integer.MAX_VALUE;
        }
    }

    static final class PoolLease<T> implements Lease<T> {
        private final ObjectPool<T> pool;
        private final ObjectConf<T> conf;
        private final long generation;
        private final T value;
        private final AtomicBoolean released = new AtomicBoolean();

        PoolLease(ObjectPool<T> pool, ObjectConf<T> conf, long generation, T value) {
            this.pool = pool;
            this.conf = conf;
            this.generation = generation;
            this.value = value;
        }

        @Override
        public T get() {
            if (released.get()) {
                throw new IllegalStateException("ObjectPool lease has already been released");
            }
            return value;
        }

        @Override
        public boolean isReleased() {
            return released.get();
        }

        @Override
        public boolean isValid() {
            if (released.get() || pool.disposing || pool.isClosed()) {
                return false;
            }
            return pool.conf.get(conf.wrapper) == conf
                    && conf.getStateAndGen() == ObjectConf.pack(ObjectConf.BORROWED, generation);
        }

        @Override
        public boolean isRetired() {
            if (conf.isRetired() || pool.conf.get(conf.wrapper) != conf) {
                return true;
            }
            return !released.get() && conf.getStateAndGen() != ObjectConf.pack(ObjectConf.BORROWED, generation);
        }

        @Override
        public void recycle() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            pool.recycleLease(conf, generation);
        }

        @Override
        public void discard() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            pool.discardLease(conf, generation);
        }
    }

    static final class UnpooledLease<T> implements Lease<T> {
        private final T value;
        private final Runnable onRecycle;
        private final Runnable onDiscard;
        private final AtomicBoolean released = new AtomicBoolean();
        private volatile boolean discarded;

        UnpooledLease(T value, Runnable onRecycle, Runnable onDiscard) {
            this.value = value;
            this.onRecycle = onRecycle;
            this.onDiscard = onDiscard;
        }

        @Override
        public T get() {
            if (released.get()) {
                throw new IllegalStateException("ObjectPool lease has already been released");
            }
            return value;
        }

        @Override
        public boolean isReleased() {
            return released.get();
        }

        @Override
        public boolean isRetired() {
            return discarded;
        }

        @Override
        public void recycle() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            if (onRecycle != null) {
                onRecycle.run();
            }
        }

        @Override
        public void discard() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            discarded = true;
            if (onDiscard != null) {
                onDiscard.run();
            } else if (onRecycle != null) {
                onRecycle.run();
            }
        }
    }

    /**
     * Lightweight one-shot configuration applied atomically BEFORE initial prewarm and periodic scheduling.
     */
    @Getter
    public static final class Config<T> {
        private int minIdleSize;
        private int maxPoolSize = 10;
        private long validationPeriod = 30000;
        private long borrowTimeout = 10000;
        private long idleTimeout = 600000;
        private long maxLifetime = 0;
        private long leakDetectionThreshold = 0;
        private boolean closeObjectOnLeak = false;
        private boolean deferInitialPrewarm = false;
        private boolean cpuAwareWarmup = false;
        private long estimatedObjectBytes = 0L;
        private double demandFactor = 2.0;
        private String name;
        private ThreadPool maintainExecutor;
        private ResourcePressure resourcePressure;
        private AdmissionBudget admissionBudget;
        private Func<T> createHandler;
        private PredicateFunc<T> validateHandler;
        private BiAction<T> activateHandler;
        private BiAction<T> passivateHandler;
        private Consumer<T> destroyHandler;
        private Consumer<Boolean> releaseObserver;

        public static <T> Config<T> of(int minIdleSize, int maxPoolSize,
                                       @NonNull Func<T> createHandler, @NonNull PredicateFunc<T> validateHandler) {
            return new Config<T>()
                    .minIdleSize(minIdleSize)
                    .maxPoolSize(maxPoolSize)
                    .createHandler(createHandler)
                    .validateHandler(validateHandler);
        }

        public Config<T> minIdleSize(int minIdleSize) {
            this.minIdleSize = minIdleSize;
            return this;
        }

        public Config<T> maxPoolSize(int maxPoolSize) {
            this.maxPoolSize = maxPoolSize;
            return this;
        }

        public Config<T> validationPeriod(long validationPeriod) {
            this.validationPeriod = validationPeriod;
            return this;
        }

        public Config<T> borrowTimeout(long borrowTimeout) {
            this.borrowTimeout = borrowTimeout;
            return this;
        }

        public Config<T> idleTimeout(long idleTimeout) {
            this.idleTimeout = idleTimeout;
            return this;
        }

        public Config<T> maxLifetime(long maxLifetime) {
            this.maxLifetime = maxLifetime;
            return this;
        }

        public Config<T> leakDetectionThreshold(long leakDetectionThreshold) {
            this.leakDetectionThreshold = leakDetectionThreshold;
            return this;
        }

        public Config<T> closeObjectOnLeak(boolean closeObjectOnLeak) {
            this.closeObjectOnLeak = closeObjectOnLeak;
            return this;
        }

        /**
         * When {@code true}, skips synchronous {@code insureMinIdle()} inside the constructor and
         * defers initial warmup asynchronously onto {@code maintainExecutor}.
         */
        public Config<T> deferInitialPrewarm(boolean deferInitialPrewarm) {
            this.deferInitialPrewarm = deferInitialPrewarm;
            return this;
        }

        /**
         * When {@code true} (enabled by {@code NetObjectPool}), suppresses proactive idle warmup
         * when CPU pressure is {@code HIGH} or {@code CRITICAL} without blocking on-demand borrows.
         */
        public Config<T> cpuAwareWarmup(boolean cpuAwareWarmup) {
            this.cpuAwareWarmup = cpuAwareWarmup;
            return this;
        }

        /**
         * Optional conservative per-object memory estimate in bytes ({@code 0} = unknown, default).
         * Negative values are rejected. Never raises {@code maxPoolSize}.
         */
        public Config<T> estimatedObjectBytes(long estimatedObjectBytes) {
            this.estimatedObjectBytes = estimatedObjectBytes;
            return this;
        }

        /**
         * Optional {@link ResourcePressure} source; defaults to {@link ResourceWatchman#pressure()}.
         */
        public Config<T> resourcePressure(ResourcePressure resourcePressure) {
            this.resourcePressure = resourcePressure;
            return this;
        }

        /**
         * Optional shared {@link AdmissionBudget} applied strictly on create/destroy slow paths.
         */
        public Config<T> admissionBudget(AdmissionBudget admissionBudget) {
            this.admissionBudget = admissionBudget;
            return this;
        }

        public Config<T> demandFactor(double demandFactor) {
            this.demandFactor = demandFactor;
            return this;
        }

        public Config<T> name(String name) {
            this.name = name;
            return this;
        }

        public Config<T> maintainExecutor(ThreadPool maintainExecutor) {
            this.maintainExecutor = maintainExecutor;
            return this;
        }

        public Config<T> createHandler(@NonNull Func<T> createHandler) {
            this.createHandler = createHandler;
            return this;
        }

        public Config<T> validateHandler(@NonNull PredicateFunc<T> validateHandler) {
            this.validateHandler = validateHandler;
            return this;
        }

        public Config<T> activateHandler(BiAction<T> activateHandler) {
            this.activateHandler = activateHandler;
            return this;
        }

        public Config<T> passivateHandler(BiAction<T> passivateHandler) {
            this.passivateHandler = passivateHandler;
            return this;
        }

        public Config<T> destroyHandler(Consumer<T> destroyHandler) {
            this.destroyHandler = destroyHandler;
            return this;
        }

        public Config<T> releaseObserver(Consumer<Boolean> releaseObserver) {
            this.releaseObserver = releaseObserver;
            return this;
        }
    }

    static class ObjectConf<T> {
        static final int IDLE = 0, BORROWED = 1, RETIRED = 2, VALIDATING = 3, CREATING = 4, ACQUIRING = 5;
        private static final int STATE_BITS = 3;
        private static final long STATE_MASK = (1L << STATE_BITS) - 1L;

        static long pack(int state, long generation) {
            return (generation << STATE_BITS) | (state & STATE_MASK);
        }

        static int stateOf(long stateAndGen) {
            return (int) (stateAndGen & STATE_MASK);
        }

        static long genOf(long stateAndGen) {
            return stateAndGen >>> STATE_BITS;
        }

        IdentityWrapper<T> wrapper;
        final AtomicLong stateAndGen = new AtomicLong(pack(IDLE, 0L));
        volatile long stateTime;
        volatile long createTime;
        volatile long idleSinceTime;
        volatile long borrowTime;
        volatile boolean sharedIdleQueued;
        ObjectConf<T> prevIdle;
        ObjectConf<T> nextIdle;
        volatile Thread t;

        int getState() {
            return stateOf(stateAndGen.get());
        }

        long getGeneration() {
            return genOf(stateAndGen.get());
        }

        long getStateAndGen() {
            return stateAndGen.get();
        }

        public boolean isBorrowed() {
            return getState() == BORROWED;
        }

        public boolean isRetired() {
            return getState() == RETIRED;
        }

        public void initState(int initialState) {
            long now = System.nanoTime();
            stateTime = now;
            if (createTime == 0L) {
                createTime = now;
            }
            long gen = initialState == BORROWED ? 1L : 0L;
            if (initialState == IDLE) {
                idleSinceTime = now;
                borrowTime = 0L;
                t = null;
            } else if (initialState == BORROWED) {
                borrowTime = now;
                t = Thread.currentThread();
            } else {
                borrowTime = 0L;
                t = null;
            }
            stateAndGen.set(pack(initialState, gen));
        }

        public boolean casState(int expect, int update) {
            return casState(expect, update, true);
        }

        /**
         * Publishes state transitions while guaranteeing happens-before metadata visibility:
         * - Exclusive -> IDLE / BORROWED writes metadata BEFORE the publishing CAS.
         * - IDLE -> BORROWED uses intermediate exclusive ACQUIRING state so borrowTime/t are
         *   always published before BORROWED becomes visible to scanners.
         */
        boolean casState(int expect, int update, boolean refreshIdleSince) {
            if (expect == IDLE && update == BORROWED) {
                return tryAcquireIdleForBorrow();
            }
            while (true) {
                long cur = stateAndGen.get();
                if (stateOf(cur) != expect) {
                    return false;
                }
                long curGen = genOf(cur);
                long nextGen = update == BORROWED ? curGen + 1L : curGen;
                if (isExclusiveState(expect)) {
                    prepareMetadataBeforePublish(expect, update, refreshIdleSince);
                    return stateAndGen.compareAndSet(cur, pack(update, nextGen));
                }
                if (stateAndGen.compareAndSet(cur, pack(update, nextGen))) {
                    onStateTransitionAfterCas(expect, update, refreshIdleSince);
                    return true;
                }
            }
        }

        private boolean tryAcquireIdleForBorrow() {
            long cur;
            while (true) {
                cur = stateAndGen.get();
                if (stateOf(cur) != IDLE) {
                    return false;
                }
                long curGen = genOf(cur);
                if (stateAndGen.compareAndSet(cur, pack(ACQUIRING, curGen))) {
                    long now = System.nanoTime();
                    stateTime = now;
                    if (createTime == 0L) {
                        createTime = now;
                    }
                    borrowTime = now;
                    t = Thread.currentThread();
                    return stateAndGen.compareAndSet(pack(ACQUIRING, curGen), pack(BORROWED, curGen + 1L));
                }
            }
        }

        private static boolean isExclusiveState(int state) {
            return state == CREATING || state == VALIDATING || state == ACQUIRING;
        }

        boolean casStateForGen(long expectedGen, int expectState, int updateState, boolean refreshIdleSince) {
            long expected = pack(expectState, expectedGen);
            long nextGen = updateState == BORROWED ? expectedGen + 1L : expectedGen;
            if (isExclusiveState(expectState)) {
                prepareMetadataBeforePublish(expectState, updateState, refreshIdleSince);
                return stateAndGen.compareAndSet(expected, pack(updateState, nextGen));
            }
            if (!stateAndGen.compareAndSet(expected, pack(updateState, nextGen))) {
                return false;
            }
            onStateTransitionAfterCas(expectState, updateState, refreshIdleSince);
            return true;
        }

        int markRetiredAndGetPrevState() {
            while (true) {
                long cur = stateAndGen.get();
                int prevState = stateOf(cur);
                if (prevState == RETIRED) {
                    return RETIRED;
                }
                long next = pack(RETIRED, genOf(cur));
                if (stateAndGen.compareAndSet(cur, next)) {
                    onStateTransitionAfterCas(prevState, RETIRED, false);
                    return prevState;
                }
            }
        }

        private void prepareMetadataBeforePublish(int expect, int update, boolean refreshIdleSince) {
            long now = System.nanoTime();
            stateTime = now;
            if (createTime == 0L) {
                createTime = now;
            }
            if (update == BORROWED) {
                borrowTime = now;
                t = Thread.currentThread();
            } else {
                borrowTime = 0L;
                t = null;
                if (update == IDLE && (refreshIdleSince || idleSinceTime == 0L)) {
                    idleSinceTime = now;
                }
            }
        }

        private void onStateTransitionAfterCas(int expect, int update, boolean refreshIdleSince) {
            long now = System.nanoTime();
            stateTime = now;
            if (createTime == 0L) {
                createTime = now;
            }
            if (expect == BORROWED || update == RETIRED) {
                borrowTime = 0L;
                t = null;
            } else if (update == VALIDATING) {
                t = null;
            }
        }

        public boolean isIdleTimeout(long idleTimeout) {
            if (idleTimeout == 0L) {
                return false;
            }
            int st = getState();
            if (st != IDLE && st != VALIDATING) {
                return false;
            }
            long since = idleSinceTime;
            return since != 0L && (System.nanoTime() - since) / Constants.NANO_TO_MILLIS > idleTimeout;
        }

        public boolean isLeaked(long threshold) {
            if (threshold == 0L) {
                return false;
            }
            long sg1 = stateAndGen.get();
            if (stateOf(sg1) != BORROWED) {
                return false;
            }
            long bt = borrowTime;
            long sg2 = stateAndGen.get();
            return sg1 == sg2 && bt != 0L && (System.nanoTime() - bt) / Constants.NANO_TO_MILLIS > threshold;
        }

        public boolean isExpired(long maxLifetime) {
            return maxLifetime != 0L && createTime != 0L
                    && (System.nanoTime() - createTime) / Constants.NANO_TO_MILLIS > maxLifetime;
        }
    }

    static final class DeadlineSlot {
        boolean active;
        long deadlineNanos;
    }

    static final FastThreadLocal<IdentityWrapper<Object>> lookupKey = new FastThreadLocal<IdentityWrapper<Object>>() {
        @Override
        protected IdentityWrapper<Object> initialValue() {
            return new IdentityWrapper<>();
        }
    };
    private static final FastThreadLocal<DeadlineSlot> CURRENT_BORROW_DEADLINE = new FastThreadLocal<DeadlineSlot>() {
        @Override
        protected DeadlineSlot initialValue() {
            return new DeadlineSlot();
        }
    };
    private static final long LEAK_WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final int MIN_IDLE_MAX_RETRY_ATTEMPTS = 4;
    private static final long GROWTH_COALESCE_NANOS = TimeUnit.MILLISECONDS.toNanos(20L);
    private static final long BLOCKED_RECHECK_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final int MAX_IN_FLIGHT_PER_POOL_MIN = 2;
    private static final int MAX_IN_FLIGHT_PER_POOL_MAX = 8;

    /**
     * Returns remaining milliseconds for the active {@link #borrow()} / {@link #borrowLease()} call on this thread:
     * <ul>
     *     <li>{@code -1L}: called outside an active borrow (e.g. background prewarm) — use default connect timeout.</li>
     *     <li>{@code 0L}: borrow deadline is already exhausted — callers must fail fast rather than falling back to default timeout.</li>
     *     <li>{@code > 0L}: ceiling of remaining milliseconds ({@code >= 1L}).</li>
     * </ul>
     */
    public static long currentBorrowRemainingMillis() {
        DeadlineSlot slot = CURRENT_BORROW_DEADLINE.getIfExists();
        if (slot == null || !slot.active) {
            return -1L;
        }
        long remainingNanos = slot.deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return (remainingNanos + 999_999L) / 1_000_000L;
    }

    /**
     * Resolves an effective positive timeout (in milliseconds) combining the caller's configured timeout
     * with any active thread-local borrow deadline.
     * <ul>
     *     <li>Non-positive {@code timeoutMillis} is rejected explicitly (never treated as infinite wait).</li>
     *     <li>If no borrow deadline is active ({@code -1}), returns {@code timeoutMillis}.</li>
     *     <li>If the borrow deadline is already exhausted ({@code 0}), immediately throws {@link TimeoutException}.</li>
     *     <li>Otherwise returns {@code min(timeoutMillis, remainingMillis)} with ceiling rounding ({@code >= 1L}).</li>
     * </ul>
     */
    public static long resolveBorrowTimeout(long timeoutMillis) throws TimeoutException {
        if (timeoutMillis <= 0L) {
            throw new IllegalArgumentException("timeoutMillis must be positive (infinite wait is not allowed): " + timeoutMillis);
        }
        long remaining = currentBorrowRemainingMillis();
        if (remaining == 0L) {
            throw new TimeoutException("ObjectPool borrow deadline exceeded");
        }
        if (remaining < 0L) {
            return timeoutMillis;
        }
        return Math.min(timeoutMillis, remaining);
    }

    /**
     * Computes remaining ceiling milliseconds against a monotonic {@code deadlineNanos},
     * throwing {@link TimeoutException} immediately once exhausted.
     */
    public static long remainingMillis(long deadlineNanos) throws TimeoutException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new TimeoutException("Operation deadline exceeded");
        }
        return (remainingNanos + 999_999L) / 1_000_000L;
    }

    final Func<T> createHandler;
    final PredicateFunc<T> validateHandler;
    final BiAction<T> activateHandler, passivateHandler;
    final Consumer<T> destroyHandler;
    final Consumer<Boolean> releaseObserver;
    final ResourcePressure resourcePressure;
    final AdmissionBudget admissionBudget;
    final long estimatedObjectBytes;
    final boolean cpuAwareWarmup;
    final ConcurrentHashMap<IdentityWrapper<T>, ObjectConf<T>> conf = new ConcurrentHashMap<>();
    final AtomicInteger totalCount = new AtomicInteger();
    final AtomicInteger sharedIdleCount = new AtomicInteger();
    final AtomicInteger borrowedCount = new AtomicInteger();
    final AtomicInteger waitingBorrowers = new AtomicInteger();
    final AtomicInteger pendingBorrowDemand = new AtomicInteger();
    final AtomicInteger inFlightCreates = new AtomicInteger();
    final LongAdder createdCount = new LongAdder();
    final LongAdder retiredCount = new LongAdder();
    final LongAdder leakedRetiredCount = new LongAdder();
    final LongAdder borrowTimeoutCount = new LongAdder();
    final LongAdder maintainRejectedCount = new LongAdder();
    final LongAdder budgetRejectedCount = new LongAdder();
    final LongAdder pressureSuppressedCount = new LongAdder();
    final Object capacityLock = new Object();
    final ReentrantLock idleLock = new ReentrantLock();
    final Condition idleAvailable = idleLock.newCondition();
    final ThreadPool maintainExecutor;
    final TimeoutFuture<?> future;
    volatile TimeoutFuture<?> minIdleRetryFuture;
    final AtomicInteger minIdleRetryAttempts = new AtomicInteger();
    final AtomicLong lastLeakWarnNanos = new AtomicLong();

    @Getter
    volatile int maxPoolSize = 10;
    @Getter
    volatile int minIdleSize;
    volatile int capacity;
    long lastCapacityGrowthNanos;
    int consecutiveLowDemandPeriods;
    @Getter
    volatile long validationPeriod = 30000;
    @Getter
    volatile long borrowTimeout = 10000;
    @Getter
    volatile long idleTimeout = 600000;
    @Getter
    volatile long maxLifetime = 0;
    @Getter
    volatile long leakDetectionThreshold;
    @Getter
    volatile boolean closeObjectOnLeak;
    ObjectConf<T> idleHead, idleTail;
    volatile boolean disposing;

    static final int SAMPLE_COUNT = 12;
    static final long IDLE_CREATE_FAILURE_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    final LongAdder borrowAccumulator = new LongAdder();
    final long[] borrowSamples = new long[SAMPLE_COUNT];
    final AtomicInteger periodPeakDemand = new AtomicInteger();
    final int[] peakDemandSamples = new int[SAMPLE_COUNT];
    int sampleIndex = 0;
    final AtomicBoolean minIdleMaintaining = new AtomicBoolean();
    final AtomicBoolean validating = new AtomicBoolean();
    volatile long idleCreateBackoffUntilNanos;
    @Getter
    volatile double demandFactor = 2.0;
    @Getter
    volatile String name;

    public void setDemandFactor(double demandFactor) {
        if (Double.isNaN(demandFactor) || Double.isInfinite(demandFactor) || demandFactor < 0D) {
            throw new InvalidException("DemandFactor '{}' must be finite and >= 0", demandFactor);
        }
        this.demandFactor = demandFactor;
    }

    public void setName(String name) {
        this.name = name;
    }

    public int size() {
        return totalCount.get();
    }

    /**
     * Current read-only dynamic admission window ({@code 0 <= capacity <= maxPoolSize}).
     * Controls maximum allowed created/in-flight objects; does NOT represent proactively pre-created count.
     */
    public int capacity() {
        return capacity;
    }

    public int idleSize() {
        return sharedIdleCount.get();
    }

    public int borrowedSize() {
        return borrowedCount.get();
    }

    public int waitingSize() {
        return waitingBorrowers.get();
    }

    public int inFlightCreateCount() {
        return inFlightCreates.get();
    }

    public long createdCount() {
        return createdCount.sum();
    }

    public long retiredCount() {
        return retiredCount.sum();
    }

    public long leakedRetiredCount() {
        return leakedRetiredCount.sum();
    }

    public long borrowTimeoutCount() {
        return borrowTimeoutCount.sum();
    }

    public long maintainRejectedCount() {
        return maintainRejectedCount.sum();
    }

    public long budgetRejectedCount() {
        return budgetRejectedCount.sum();
    }

    public long pressureSuppressedCount() {
        return pressureSuppressedCount.sum();
    }

    public boolean anyMatch(@NonNull PredicateFunc<T> predicate) {
        for (IdentityWrapper<T> wrapper : conf.keySet()) {
            T instance = wrapper.instance;
            if (instance != null && predicate.test(instance)) {
                return true;
            }
        }
        return false;
    }

    public void forEach(@NonNull Consumer<T> consumer) {
        for (IdentityWrapper<T> wrapper : conf.keySet()) {
            T instance = wrapper.instance;
            if (instance != null) {
                consumer.accept(instance);
            }
        }
    }

    public void setValidationPeriod(long validationPeriod) {
        this.validationPeriod = Math.max(250, validationPeriod);
    }

    public void setBorrowTimeout(long borrowTimeout) {
        this.borrowTimeout = Math.max(250, borrowTimeout);
    }

    public void setIdleTimeout(long idleTimeout) {
        if (idleTimeout < 0L) {
            throw new InvalidException("IdleTimeout '{}' must be greater than or equal to 0", idleTimeout);
        }
        this.idleTimeout = idleTimeout;
    }

    public void setMaxLifetime(long maxLifetime) {
        this.maxLifetime = maxLifetime == 0 ? 0 : Math.max(30000, maxLifetime);
    }

    public void setLeakDetectionThreshold(long leakDetectionThreshold) {
        this.leakDetectionThreshold = leakDetectionThreshold == 0 ? 0 : Math.max(2000, leakDetectionThreshold);
    }

    /**
     * Enables or disables force-closing borrowed objects when {@code leakDetectionThreshold} is exceeded.
     * Default is {@code false} (observe + rate-limited warn only).
     * <p>Warning: when enabled, legitimate long-running borrows exceeding {@code leakDetectionThreshold}
     * will be retired and destroyed by the background scanner (using exact generation CAS so newer borrows
     * are never affected). Long-lived sessions such as UDP leases should keep this {@code false}.</p>
     */
    public void setCloseObjectOnLeak(boolean closeObjectOnLeak) {
        this.closeObjectOnLeak = closeObjectOnLeak;
    }

    public void setMinIdleSize(int minIdleSize) {
        if (minIdleSize < 0) {
            throw new InvalidException("MinIdleSize '{}' must greater than or equal to 0", minIdleSize);
        }
        synchronized (capacityLock) {
            if (minIdleSize > this.maxPoolSize) {
                throw new InvalidException("MinIdleSize '{}' must not exceed MaxPoolSize '{}'", minIdleSize, this.maxPoolSize);
            }
            this.minIdleSize = minIdleSize;
            if (minIdleSize > this.capacity) {
                this.capacity = minIdleSize;
            }
        }
        if (needsMinIdleMaintain(idleSize(), size())) {
            insureMinIdle();
            triggerMinIdleMaintain();
        }
    }

    public void setMaxPoolSize(int maxPoolSize) {
        if (maxPoolSize < 1) {
            throw new InvalidException("MaxPoolSize '{}' must greater than or equal to 1", maxPoolSize);
        }
        int prev;
        synchronized (capacityLock) {
            prev = this.maxPoolSize;
            this.maxPoolSize = maxPoolSize;
            if (this.minIdleSize > maxPoolSize) {
                this.minIdleSize = maxPoolSize;
            }
            if (this.capacity > maxPoolSize) {
                this.capacity = maxPoolSize;
            }
        }
        if (maxPoolSize > prev) {
            signalBorrowers();
            if (needsMinIdleMaintain(idleSize(), size())) {
                triggerMinIdleMaintain();
            }
        } else if (maxPoolSize < prev) {
            trimExcessIdle();
        }
    }

    public ThreadPool getMaintainExecutor() {
        return maintainExecutor;
    }

    int effectiveMinIdle(ResourcePressure.Snapshot snap, long nowNanos) {
        int min = this.minIdleSize;
        int max = this.maxPoolSize;
        if (min <= 0 || max <= 0) {
            return 0;
        }
        ResourcePressure.Level mem = snap.effectiveMemoryLevel(nowNanos);
        if (mem == ResourcePressure.Level.CRITICAL || mem == ResourcePressure.Level.HIGH) {
            return 0;
        }
        if (cpuAwareWarmup) {
            ResourcePressure.Level cpu = snap.effectiveCpuLevel(nowNanos);
            if (cpu == ResourcePressure.Level.CRITICAL || cpu == ResourcePressure.Level.HIGH) {
                return 0;
            }
        }
        int effective = Math.min(min, max);
        if (mem == ResourcePressure.Level.UNKNOWN && effective > 1) {
            effective = Math.max(1, effective / 2);
        }
        if (estimatedObjectBytes > 0L) {
            long budgetBytes = snap.effectivePoolBudgetBytes(nowNanos);
            if (budgetBytes >= 0L) {
                long maxByBytes = budgetBytes / estimatedObjectBytes;
                effective = (int) Math.min(effective, maxByBytes);
            }
        }
        return Math.max(0, effective);
    }

    boolean needsMinIdleMaintain(int idleCount, int total) {
        if (isClosed() || disposing || minIdleSize <= 0 || total >= maxPoolSize) {
            return false;
        }
        long nowNanos = System.nanoTime();
        ResourcePressure.Snapshot snap = resourcePressure.snapshot();
        int effMin = effectiveMinIdle(snap, nowNanos);
        if (effMin <= 0 || idleCount >= effMin) {
            return false;
        }
        if (demandFactor == 0D && total >= effMin) {
            return false;
        }
        return true;
    }

    public ObjectPool(int minIdleSize, int maxPoolSize, Func<T> createHandler, PredicateFunc<T> validateHandler) {
        this(minIdleSize, maxPoolSize, createHandler, validateHandler, null, null, null);
    }

    public ObjectPool(int minIdleSize, int maxPoolSize, Func<T> createHandler, PredicateFunc<T> validateHandler,
                      ThreadPool maintainExecutor) {
        this(minIdleSize, maxPoolSize, createHandler, validateHandler, null, null, maintainExecutor);
    }

    public ObjectPool(int minIdleSize, int maxPoolSize,
                      @NonNull Func<T> createHandler, @NonNull PredicateFunc<T> validateHandler,
                      BiAction<T> activateHandler, BiAction<T> passivateHandler) {
        this(minIdleSize, maxPoolSize, createHandler, validateHandler, activateHandler, passivateHandler, null);
    }

    public ObjectPool(int minIdleSize, int maxPoolSize,
                      @NonNull Func<T> createHandler, @NonNull PredicateFunc<T> validateHandler,
                      BiAction<T> activateHandler, BiAction<T> passivateHandler,
                      ThreadPool maintainExecutor) {
        this(new Config<T>()
                .minIdleSize(minIdleSize)
                .maxPoolSize(maxPoolSize)
                .createHandler(createHandler)
                .validateHandler(validateHandler)
                .activateHandler(activateHandler)
                .passivateHandler(passivateHandler)
                .maintainExecutor(maintainExecutor));
    }

    public ObjectPool(@NonNull Config<T> config) {
        int minIdle = config.minIdleSize;
        int maxPool = config.maxPoolSize;
        if (minIdle < 0) {
            throw new InvalidException("MinIdleSize '{}' must greater than or equal to 0", minIdle);
        }
        if (maxPool < 1) {
            throw new InvalidException("MaxPoolSize '{}' must greater than or equal to 1", maxPool);
        }
        if (minIdle > maxPool) {
            throw new InvalidException("MinIdleSize '{}' must not exceed MaxPoolSize '{}'", minIdle, maxPool);
        }
        if (config.idleTimeout < 0L) {
            throw new InvalidException("IdleTimeout '{}' must be greater than or equal to 0", config.idleTimeout);
        }
        if (config.estimatedObjectBytes < 0L) {
            throw new InvalidException("EstimatedObjectBytes '{}' must be >= 0", config.estimatedObjectBytes);
        }
        if (Double.isNaN(config.demandFactor) || Double.isInfinite(config.demandFactor) || config.demandFactor < 0D) {
            throw new InvalidException("DemandFactor '{}' must be finite and >= 0", config.demandFactor);
        }
        if (config.createHandler == null) {
            throw new NullPointerException("createHandler is marked non-null but is null");
        }
        if (config.validateHandler == null) {
            throw new NullPointerException("validateHandler is marked non-null but is null");
        }

        // Apply ALL configuration atomically BEFORE initial prewarm or timer scheduling.
        this.maxPoolSize = maxPool;
        this.minIdleSize = minIdle;
        this.capacity = minIdle;
        this.createHandler = config.createHandler;
        this.validateHandler = config.validateHandler;
        this.activateHandler = config.activateHandler;
        this.passivateHandler = config.passivateHandler;
        this.destroyHandler = config.destroyHandler;
        this.releaseObserver = config.releaseObserver;
        this.resourcePressure = config.resourcePressure != null ? config.resourcePressure : ResourceWatchman.pressure();
        this.admissionBudget = config.admissionBudget;
        this.estimatedObjectBytes = config.estimatedObjectBytes;
        this.cpuAwareWarmup = config.cpuAwareWarmup;
        this.maintainExecutor = config.maintainExecutor != null ? config.maintainExecutor : Tasks.pool();
        this.validationPeriod = Math.max(250, config.validationPeriod);
        this.borrowTimeout = Math.max(250, config.borrowTimeout);
        this.idleTimeout = config.idleTimeout;
        this.maxLifetime = config.maxLifetime == 0 ? 0 : Math.max(30000, config.maxLifetime);
        this.leakDetectionThreshold = config.leakDetectionThreshold == 0 ? 0 : Math.max(2000, config.leakDetectionThreshold);
        this.closeObjectOnLeak = config.closeObjectOnLeak;
        this.demandFactor = config.demandFactor;
        this.name = config.name;

        TimeoutFuture<?> scheduled = null;
        try {
            if (!config.deferInitialPrewarm) {
                insureMinIdle();
            }
            scheduled = Tasks.timer.setTimeout(this::validNow, d -> validationPeriod, this, Constants.TIMER_PERIOD_FLAG, this.maintainExecutor);
            if (needsMinIdleMaintain(idleSize(), size())) {
                triggerMinIdleMaintain();
            }
        } catch (Throwable e) {
            rollbackFailedInit(scheduled);
            throw e;
        }
        this.future = scheduled;
    }

    private void rollbackFailedInit(TimeoutFuture<?> scheduled) {
        disposing = true;
        TimeoutFuture<?> retry = minIdleRetryFuture;
        if (retry != null) {
            minIdleRetryFuture = null;
            retry.cancel(false);
        }
        minIdleMaintaining.set(false);
        if (scheduled != null) {
            scheduled.cancel();
        }
        for (ObjectConf<T> c : new ArrayList<>(conf.values())) {
            doRetire(c, RETIRE_CLOSE);
        }
    }

    @Override
    protected void dispose() {
        disposing = true;
        signalBorrowers();
        TimeoutFuture<?> retry = minIdleRetryFuture;
        if (retry != null) {
            minIdleRetryFuture = null;
            retry.cancel(false);
        }
        minIdleMaintaining.set(false);
        if (future != null) {
            future.cancel();
        }
        for (ObjectConf<T> c : new ArrayList<>(conf.values())) {
            doRetire(c, RETIRE_CLOSE);
        }
        signalBorrowers();
    }

    void onEnterBorrowed() {
        int active = borrowedCount.incrementAndGet();
        recordConcurrentDemand(active + Math.max(waitingBorrowers.get(), pendingBorrowDemand.get()));
    }

    void onLeaveBorrowed() {
        borrowedCount.decrementAndGet();
    }

    int liveUnsatisfiedDemand() {
        return Math.max(waitingBorrowers.get(), pendingBorrowDemand.get());
    }

    void recordConcurrentDemand(int demand) {
        while (true) {
            int cur = periodPeakDemand.get();
            if (demand <= cur) {
                return;
            }
            if (periodPeakDemand.compareAndSet(cur, demand)) {
                return;
            }
        }
    }

    int effectiveCapacityLimit() {
        return Math.min(capacity, maxPoolSize);
    }

    void trimExcessIdle() {
        while (!disposing && !isClosed() && size() > effectiveCapacityLimit()) {
            ObjectConf<T> c = pollSharedIdle();
            if (c == null) {
                break;
            }
            if (c.casState(ObjectConf.IDLE, ObjectConf.RETIRED, false)) {
                doRetire(c, RETIRE_OVER_CAPACITY);
            }
        }
    }

    void insureMinIdle() {
        int idle = idleSize();
        int total = size();
        while (needsMinIdleMaintain(idle, total) && !isIdleCreateBackoffActive()) {
            ObjectConf<T> c = doCreateIdle();
            if (c != null) {
                idle = idleSize();
                total = size();
            } else {
                break;
            }
        }
    }

    static int computeGrowthStep(int currentCap, ResourcePressure.Level memLevel) {
        if (memLevel == ResourcePressure.Level.CRITICAL) {
            return 0;
        }
        int base = (int) Math.ceil(Math.max(1, currentCap) * 0.5D);
        int step = Math.max(1, Math.min(8, base));
        if (memLevel == ResourcePressure.Level.HIGH || memLevel == ResourcePressure.Level.UNKNOWN) {
            step = Math.max(1, step / 2);
        }
        return step;
    }

    /**
     * Checks whether an on-demand borrower can currently attempt {@link #reserveSlot(boolean)}
     * without spinning when blocked by {@code CRITICAL} memory, shared budget exhaustion,
     * per-pool in-flight cap, or burst coalescing.
     */
    boolean canAttemptCreateNow() {
        if (disposing || isClosed()) {
            return false;
        }
        int total = totalCount.get();
        int max = this.maxPoolSize;
        if (total >= max) {
            return false;
        }
        long nowNanos = System.nanoTime();
        ResourcePressure.Snapshot snap = resourcePressure.snapshot();
        ResourcePressure.Level mem = snap.effectiveMemoryLevel(nowNanos);
        if (mem == ResourcePressure.Level.CRITICAL) {
            return false;
        }
        int inFlight = inFlightCreates.get();
        int cap = this.capacity;
        int maxInFlight = Math.max(MAX_IN_FLIGHT_PER_POOL_MIN, Math.min(MAX_IN_FLIGHT_PER_POOL_MAX, Math.max(1, cap)));
        if (inFlight >= maxInFlight) {
            return false;
        }
        if (estimatedObjectBytes > 0L) {
            long budgetBytes = snap.effectivePoolBudgetBytes(nowNanos);
            if (budgetBytes >= 0L) {
                long remaining = budgetBytes - (long) inFlight * estimatedObjectBytes;
                if (remaining < estimatedObjectBytes) {
                    return false;
                }
            }
        }
        if (admissionBudget != null && admissionBudget.remainingAllowance() <= 0) {
            return false;
        }
        if (total >= cap) {
            int step = computeGrowthStep(cap, mem);
            if (step <= 0) {
                return false;
            }
            if (cap >= 1 && inFlight >= step) {
                long lastGrowth;
                synchronized (capacityLock) {
                    lastGrowth = this.lastCapacityGrowthNanos;
                }
                if (nowNanos - lastGrowth < GROWTH_COALESCE_NANOS) {
                    return false;
                }
            }
        }
        return true;
    }

    boolean isIdleCreateBackoffActive() {
        return idleCreateBackoffRemainingNanos() > 0;
    }

    long idleCreateBackoffRemainingNanos() {
        long until = idleCreateBackoffUntilNanos;
        if (until == 0) {
            return 0;
        }
        long remaining = until - System.nanoTime();
        return remaining > 0 ? remaining : 0;
    }

    void markIdleCreateFailure() {
        idleCreateBackoffUntilNanos = System.nanoTime() + IDLE_CREATE_FAILURE_BACKOFF_NANOS;
    }

    void clearIdleCreateFailure() {
        idleCreateBackoffUntilNanos = 0;
    }

    void linkIdleTail0(ObjectConf<T> c) {
        c.prevIdle = idleTail;
        c.nextIdle = null;
        if (idleTail == null) {
            idleHead = c;
        } else {
            idleTail.nextIdle = c;
        }
        idleTail = c;
        c.sharedIdleQueued = true;
        sharedIdleCount.incrementAndGet();
        idleAvailable.signal();
    }

    void unlinkIdle0(ObjectConf<T> c) {
        if (c == null || !c.sharedIdleQueued) {
            return;
        }
        ObjectConf<T> prev = c.prevIdle, next = c.nextIdle;
        if (prev == null) {
            idleHead = next;
        } else {
            prev.nextIdle = next;
        }
        if (next == null) {
            idleTail = prev;
        } else {
            next.prevIdle = prev;
        }
        c.prevIdle = null;
        c.nextIdle = null;
        c.sharedIdleQueued = false;
        sharedIdleCount.decrementAndGet();
    }

    ObjectConf<T> pollIdle0() {
        ObjectConf<T> c = idleTail;
        if (c != null) {
            unlinkIdle0(c);
        }
        return c;
    }

    void offerSharedIdle(ObjectConf<T> c) {
        idleLock.lock();
        try {
            if (c.sharedIdleQueued || c.isRetired() || disposing || isClosed() || conf.get(c.wrapper) != c) {
                return;
            }
            linkIdleTail0(c);
        } finally {
            idleLock.unlock();
        }
    }

    void removeSharedIdle(ObjectConf<T> c) {
        idleLock.lock();
        try {
            unlinkIdle0(c);
        } finally {
            idleLock.unlock();
        }
    }

    void signalBorrowers() {
        idleLock.lock();
        try {
            idleAvailable.signalAll();
        } finally {
            idleLock.unlock();
        }
    }

    ObjectConf<T> pollSharedIdle() {
        idleLock.lock();
        try {
            return pollIdle0();
        } finally {
            idleLock.unlock();
        }
    }

    /**
     * Non-blocking poll using {@link ReentrantLock#tryLock()}; returns {@code null} on empty idle stack or lock contention.
     */
    ObjectConf<T> tryPollSharedIdle() {
        if (!idleLock.tryLock()) {
            return null;
        }
        try {
            return pollIdle0();
        } finally {
            idleLock.unlock();
        }
    }

    ObjectConf<T> pollSharedIdle(long timeout) throws InterruptedException {
        return pollSharedIdleNanos(TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeout)));
    }

    ObjectConf<T> pollSharedIdleNanos(long nanos) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + Math.max(0L, nanos);
        idleLock.lockInterruptibly();
        try {
            int waiters = waitingBorrowers.incrementAndGet();
            recordConcurrentDemand(borrowedCount.get() + Math.max(waiters, pendingBorrowDemand.get()));
            int blockToken = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.RESOURCE, null);
            try {
                while (true) {
                    if (disposing || isClosed()) {
                        return null;
                    }
                    ObjectConf<T> c = pollIdle0();
                    if (c != null) {
                        return c;
                    }
                    if (canAttemptCreateNow()) {
                        return null;
                    }
                    long remaining = deadlineNanos - System.nanoTime();
                    if (remaining <= 0L) {
                        return null;
                    }
                    long waitNanos = remaining;
                    if (totalCount.get() < maxPoolSize) {
                        // Bounded wait when temporarily gated by burst coalescing, in-flight cap, pressure, or shared budget
                        // so waiters re-check once gate clears without busy-spinning and while honoring borrow deadline.
                        long capWait = inFlightCreates.get() > 0 ? GROWTH_COALESCE_NANOS : BLOCKED_RECHECK_WAIT_NANOS;
                        waitNanos = Math.min(waitNanos, capWait);
                    }
                    idleAvailable.awaitNanos(waitNanos);
                }
            } finally {
                ThreadPool.afterManagedBlock(blockToken);
                waitingBorrowers.decrementAndGet();
            }
        } finally {
            idleLock.unlock();
        }
    }

    void validNow() {
        if (!validating.compareAndSet(false, true)) {
            return;
        }
        try {
            if (disposing || isClosed()) {
                return;
            }
            long localIdleTimeout = idleTimeout;
            long localLeakThreshold = leakDetectionThreshold;
            boolean localCloseOnLeak = closeObjectOnLeak;
            long localMaxLifetime = maxLifetime;
            ResourcePressure.Snapshot preSnap = resourcePressure.snapshot();
            int preEffMin = Math.max(controlFloor(), effectiveMinIdle(preSnap, System.nanoTime()));
            List<ObjectConf<T>> snapshot = new ArrayList<>(conf.values());
            for (ObjectConf<T> c : snapshot) {
                if (c == null || c.isRetired() || conf.get(c.wrapper) != c) {
                    continue;
                }
                long sg1 = c.getStateAndGen();
                int state = ObjectConf.stateOf(sg1);
                if (state == ObjectConf.BORROWED) {
                    if (localLeakThreshold > 0L) {
                        long bt = c.borrowTime;
                        long sg2 = c.getStateAndGen();
                        if (sg1 == sg2 && bt != 0L) {
                            long borrowedMs = (System.nanoTime() - bt) / Constants.NANO_TO_MILLIS;
                            if (borrowedMs > localLeakThreshold) {
                                if (DiagnosticMetrics.isEnabled()) {
                                    DiagnosticMetrics.record(Constants.MetricName.OBJECT_POOL_LEAK.name(), 1D, diagnosticTags());
                                }
                                warnLeakRateLimited(c, borrowedMs, localLeakThreshold);
                                if (localCloseOnLeak && !disposing && !isClosed()
                                        && conf.get(c.wrapper) == c
                                        && c.getStateAndGen() == sg1) {
                                    long expectedGen = ObjectConf.genOf(sg1);
                                    if (c.casStateForGen(expectedGen, ObjectConf.BORROWED, ObjectConf.RETIRED, false)) {
                                        onLeaveBorrowed();
                                        doRetire(c, RETIRE_LEAKED);
                                    }
                                }
                            }
                        }
                    }
                    continue;
                }
                if (state != ObjectConf.IDLE) {
                    continue;
                }
                if (!c.casState(ObjectConf.IDLE, ObjectConf.VALIDATING, false)) {
                    continue;
                }
                removeSharedIdle(c);
                try {
                    boolean expired = c.isExpired(localMaxLifetime);
                    boolean idleTimedOut = !expired && idleSize() >= preEffMin && c.isIdleTimeout(localIdleTimeout);
                    boolean overCapacity = size() > effectiveCapacityLimit();
                    if (expired) {
                        if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                            doRetire(c, RETIRE_EXPIRED);
                        }
                    } else if (idleTimedOut) {
                        if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                            doRetire(c, RETIRE_IDLE_TIMEOUT);
                        }
                    } else if (overCapacity) {
                        if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                            doRetire(c, RETIRE_OVER_CAPACITY);
                        }
                    } else if (!validateHandler.test(c.wrapper.instance)) {
                        if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                            doRetire(c, RETIRE_VALIDATE);
                        }
                    } else if (c.casState(ObjectConf.VALIDATING, ObjectConf.IDLE, false)) {
                        if (!disposing && !isClosed()) {
                            offerSharedIdle(c);
                            if (disposing || isClosed()) {
                                doRetire(c, RETIRE_CLOSE);
                            }
                        } else {
                            doRetire(c, RETIRE_CLOSE);
                        }
                    }
                } catch (Throwable e) {
                    if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                        doRetire(c, RETIRE_CLOSE);
                    }
                }
            }

            if (disposing || isClosed()) {
                return;
            }

            borrowSamples[sampleIndex] = borrowAccumulator.sumThenReset();
            int currentDemand = borrowedCount.get() + liveUnsatisfiedDemand();
            int peakInPeriod = Math.max(periodPeakDemand.getAndSet(currentDemand), currentDemand);
            peakDemandSamples[sampleIndex] = peakInPeriod;
            sampleIndex = (sampleIndex + 1) % SAMPLE_COUNT;

            long totalBorrows = 0L;
            long totalPeakDemand = 0L;
            for (int i = 0; i < SAMPLE_COUNT; i++) {
                totalBorrows += borrowSamples[i];
                totalPeakDemand += peakDemandSamples[i];
            }
            double avgPeakDemand = (double) totalPeakDemand / SAMPLE_COUNT;

            long nowNanos = System.nanoTime();
            ResourcePressure.Snapshot snap = resourcePressure.snapshot();
            ResourcePressure.Level mem = snap.effectiveMemoryLevel(nowNanos);
            int effMin = effectiveMinIdle(snap, nowNanos);
            double scale = snap.memoryDemandScale(nowNanos);
            double factor = Math.max(0D, demandFactor) * scale;

            int updatedCapacity;
            synchronized (capacityLock) {
                int max = this.maxPoolSize;
                int curCap = Math.min(this.capacity, max);
                int desired;
                int criticalControlFloor = controlFloor();
                if (currentDemand == 0 && peakInPeriod == 0) {
                    int floor = Math.max(criticalControlFloor, effMin);
                    if (mem == ResourcePressure.Level.HIGH || mem == ResourcePressure.Level.CRITICAL) {
                        desired = floor;
                    } else {
                        desired = Math.min(max, Math.max(floor, (int) Math.floor(avgPeakDemand * factor)));
                    }
                } else {
                    double effDemand = Math.max(Math.max(currentDemand, peakInPeriod), avgPeakDemand);
                    double scaled = Math.min((double) max, Math.max(currentDemand, effDemand * factor));
                    desired = Math.min(max, Math.max(effMin, (int) Math.ceil(scaled)));
                }

                if (mem == ResourcePressure.Level.CRITICAL) {
                    // Under critical memory pressure, shrink admission window aggressively while never killing borrowed objects
                    // or shrinking a configured non-empty control pool to zero.
                    int floor = Math.min(curCap, Math.max(borrowedCount.get(), criticalControlFloor));
                    int targetCap = Math.min(curCap, floor);
                    if (curCap > targetCap) {
                        int shrink = Math.max(1, (curCap - targetCap + 1) / 2);
                        curCap = Math.max(targetCap, curCap - shrink);
                    }
                    consecutiveLowDemandPeriods = 0;
                } else if (desired < curCap) {
                    consecutiveLowDemandPeriods++;
                    int requiredLowPeriods = mem == ResourcePressure.Level.HIGH ? 1 : 2;
                    if (consecutiveLowDemandPeriods >= requiredLowPeriods) {
                        int gap = curCap - desired;
                        int shrink = mem == ResourcePressure.Level.HIGH
                                ? Math.max(1, (gap + 1) / 2)
                                : Math.max(1, (gap + 3) / 4);
                        curCap = Math.max(desired, curCap - shrink);
                    }
                } else {
                    consecutiveLowDemandPeriods = 0;
                    // Do not proactively inflate capacity here during zero-demand ticks; on-demand borrow grows capacity.
                    if (effMin > curCap) {
                        curCap = Math.min(max, effMin);
                    }
                }
                this.capacity = curCap;
                updatedCapacity = curCap;
            }

            if (log.isDebugEnabled()) {
                log.debug("ObjPool dynamic capacity: peakInPeriod={}, avgPeak={}, totalBorrows={}, mem={}, capacity={}, size={}",
                        peakInPeriod, avgPeakDemand, totalBorrows, mem, updatedCapacity, size());
            }
            trimExcessIdle();
            insureMinIdle();
            recordDiagnosticMetrics(totalBorrows, peakInPeriod, updatedCapacity);
        } finally {
            validating.set(false);
        }
    }

    // Pressure suppresses warmup, but must not evict the last healthy object from a non-empty minimum.
    private int controlFloor() {
        return minIdleSize > 0 ? 1 : 0;
    }

    private void warnLeakRateLimited(ObjectConf<T> c, long borrowedMs, long thresholdMs) {
        if (!log.isWarnEnabled()) {
            return;
        }
        long now = System.nanoTime();
        long prev = lastLeakWarnNanos.get();
        if (prev != 0L && now - prev < LEAK_WARN_INTERVAL_NANOS) {
            return;
        }
        if (lastLeakWarnNanos.compareAndSet(prev, now)) {
            log.warn("ObjectPool {} detected borrowed object leak (held {}ms > {}ms, borrower={}, obj={})",
                    name != null ? name : "unnamed", borrowedMs, thresholdMs, c.t, c.wrapper);
        }
    }

    void triggerMinIdleMaintain() {
        if (!needsMinIdleMaintain(idleSize(), size())) {
            return;
        }
        if (!minIdleMaintaining.compareAndSet(false, true)) {
            return;
        }
        long backoffNanos = idleCreateBackoffRemainingNanos();
        if (backoffNanos > 0L) {
            long delayMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(backoffNanos));
            scheduleMinIdleRetry(delayMillis);
            return;
        }
        boolean submitted = false;
        try {
            submitted = !maintainExecutor.isShutdown() && maintainExecutor.tryExecute(this::runMinIdleMaintain);
        } catch (Throwable e) {
            log.warn("Submit minIdle maintain task failed", e);
        }
        if (!submitted) {
            maintainRejectedCount.increment();
            int attempt = minIdleRetryAttempts.incrementAndGet();
            if (attempt <= MIN_IDLE_MAX_RETRY_ATTEMPTS && !disposing && !isClosed() && !maintainExecutor.isShutdown()) {
                long delayMs = Math.min(200L, 25L << Math.min(4, attempt - 1));
                scheduleMinIdleRetry(delayMs);
            } else {
                minIdleRetryAttempts.set(0);
                minIdleMaintaining.set(false);
                if (log.isDebugEnabled()) {
                    log.debug("Skip minIdle maintain after bounded retries because maintainExecutor rejected submit");
                }
            }
        } else {
            minIdleRetryAttempts.set(0);
        }
    }

    private void scheduleMinIdleRetry(long delayMillis) {
        if (disposing || isClosed() || maintainExecutor.isShutdown()) {
            minIdleRetryAttempts.set(0);
            minIdleMaintaining.set(false);
            return;
        }
        try {
            TimeoutFuture<?> scheduled = Tasks.timer.setTimeout(this::runMinIdleMaintainFromTimer, delayMillis,
                    null, null, maintainExecutor, err -> {
                        minIdleRetryFuture = null;
                        minIdleRetryAttempts.set(0);
                        minIdleMaintaining.set(false);
                        maintainRejectedCount.increment();
                        log.warn("minIdle maintain retry exhausted: {}", err.toString());
                    });
            minIdleRetryFuture = scheduled;
            if (disposing || isClosed()) {
                minIdleRetryFuture = null;
                scheduled.cancel(false);
                minIdleMaintaining.set(false);
            }
        } catch (Throwable e) {
            minIdleRetryFuture = null;
            minIdleRetryAttempts.set(0);
            minIdleMaintaining.set(false);
            maintainRejectedCount.increment();
            log.warn("Schedule minIdle maintain retry failed", e);
        }
    }

    private void runMinIdleMaintainFromTimer() {
        minIdleRetryFuture = null;
        if (disposing || isClosed()) {
            minIdleRetryAttempts.set(0);
            minIdleMaintaining.set(false);
            return;
        }
        runMinIdleMaintain();
    }

    private void runMinIdleMaintain() {
        boolean madeProgress = false;
        try {
            minIdleRetryAttempts.set(0);
            while (true) {
                int idle = idleSize();
                int total = size();
                if (!needsMinIdleMaintain(idle, total) || isIdleCreateBackoffActive()) {
                    return;
                }
                int created = 0;
                int effMin = effectiveMinIdle(resourcePressure.snapshot(), System.nanoTime());
                int deficit = Math.min(Math.max(0, effMin - idle), Math.max(0, maxPoolSize - total));
                while (deficit-- > 0) {
                    ObjectConf<T> c = doCreateIdle();
                    if (c == null) {
                        break;
                    }
                    created++;
                    madeProgress = true;
                }
                if (created == 0) {
                    return;
                }
            }
        } finally {
            minIdleMaintaining.set(false);
            if (needsMinIdleMaintain(idleSize(), size()) && (madeProgress || isIdleCreateBackoffActive())) {
                triggerMinIdleMaintain();
            }
        }
    }

    void destroyInstance(T instance) {
        if (instance == null) {
            return;
        }
        try {
            if (destroyHandler != null) {
                destroyHandler.accept(instance);
            } else {
                tryClose(instance);
            }
        } catch (Throwable e) {
            log.warn("ObjectPool {} destroy error", name != null ? name : "unnamed", e);
        }
    }

    boolean doRetire(IdentityWrapper<T> wrapper, int action) {
        ObjectConf<T> c = conf.get(wrapper);
        return c != null && doRetire(c, action);
    }

    boolean doRetire(ObjectConf<T> c, int action) {
        if (c == null || c.wrapper == null) {
            return false;
        }
        if (!conf.remove(c.wrapper, c)) {
            return false;
        }
        int prevState = c.markRetiredAndGetPrevState();
        if (prevState == ObjectConf.BORROWED) {
            onLeaveBorrowed();
        }
        removeSharedIdle(c);
        totalCount.decrementAndGet();
        if (admissionBudget != null) {
            admissionBudget.releaseResource();
        }
        signalBorrowers();

        try {
            destroyInstance(c.wrapper.instance);
        } finally {
            retiredCount.increment();
            if (action == RETIRE_LEAKED) {
                leakedRetiredCount.increment();
            }
            if (!disposing && !isClosed()) {
                triggerMinIdleMaintain();
            }
        }
        return true;
    }

    boolean reserveSlot() {
        return reserveSlot(false);
    }

    /**
     * Single linearized resource admission gate for ALL object creations (on-demand borrow and idle warmup).
     * Linearizes {@code totalCount}, dynamic {@code capacity}, {@code maxPoolSize}, {@link ResourcePressure},
     * optional {@code estimatedObjectBytes}, per-pool in-flight cap, and optional {@link AdmissionBudget}
     * strictly under {@code capacityLock}, while factory execution always runs outside the lock.
     */
    boolean reserveSlot(boolean forIdleWarmup) {
        if (disposing || isClosed()) {
            return false;
        }
        synchronized (capacityLock) {
            if (disposing || isClosed()) {
                return false;
            }
            int max = this.maxPoolSize;
            int total = totalCount.get();
            if (total >= max) {
                return false;
            }
            long nowNanos = System.nanoTime();
            ResourcePressure.Snapshot snap = resourcePressure.snapshot();
            ResourcePressure.Level mem = snap.effectiveMemoryLevel(nowNanos);
            if (mem == ResourcePressure.Level.CRITICAL) {
                pressureSuppressedCount.increment();
                return false;
            }

            int inFlight = inFlightCreates.get();
            int maxAddByBytes = Integer.MAX_VALUE;
            if (estimatedObjectBytes > 0L) {
                long budgetBytes = snap.effectivePoolBudgetBytes(nowNanos);
                if (budgetBytes >= 0L) {
                    long remaining = budgetBytes - (long) inFlight * estimatedObjectBytes;
                    if (remaining < estimatedObjectBytes) {
                        pressureSuppressedCount.increment();
                        return false;
                    }
                    maxAddByBytes = (int) Math.min(Integer.MAX_VALUE, remaining / estimatedObjectBytes);
                }
            }

            int curCap = Math.min(this.capacity, max);
            int nextCap = curCap;
            boolean grew = false;
            if (forIdleWarmup) {
                int effMin = effectiveMinIdle(snap, nowNanos);
                if (effMin <= 0 || sharedIdleCount.get() >= effMin) {
                    if (minIdleSize > 0 && effMin == 0) {
                        pressureSuppressedCount.increment();
                    }
                    return false;
                }
                int warmupTarget = demandFactor > 0D
                        ? Math.min(max, borrowedCount.get() + effMin)
                        : Math.min(max, effMin);
                if (total >= curCap && curCap < warmupTarget) {
                    int step = computeGrowthStep(curCap, mem);
                    int budgetAllowance = admissionBudget != null ? Math.max(1, admissionBudget.remainingAllowance()) : Integer.MAX_VALUE;
                    int growth = Math.min(warmupTarget - curCap, Math.min(step, Math.min(maxAddByBytes, budgetAllowance)));
                    if (growth > 0) {
                        nextCap = Math.min(max, curCap + growth);
                        grew = true;
                    }
                }
                if (total >= nextCap || total >= max) {
                    return false;
                }
            } else {
                if (total >= curCap && curCap < max) {
                    int step = computeGrowthStep(curCap, mem);
                    if (step <= 0) {
                        return false;
                    }
                    // Burst coalescing: once capacity >= 1 and a step of creates is already in-flight within
                    // the 20ms window, wait for in-flight creates / coalesce window instead of jumping to maxPoolSize.
                    if (curCap >= 1 && inFlight >= step && (nowNanos - lastCapacityGrowthNanos) < GROWTH_COALESCE_NANOS) {
                        return false;
                    }
                    int activeBorrowed = borrowedCount.get();
                    int unsatisfied = Math.max(1, liveUnsatisfiedDemand());
                    int liveDemand = activeBorrowed + unsatisfied;
                    int effMin = effectiveMinIdle(snap, nowNanos);
                    double scale = snap.memoryDemandScale(nowNanos);
                    double factor = Math.max(0D, demandFactor) * scale;
                    double scaled = Math.min((double) max, Math.max(liveDemand, (double) liveDemand * factor));
                    int desired = Math.min(max, Math.max(effMin, (int) Math.ceil(scaled)));
                    int budgetAllowance = admissionBudget != null ? Math.max(1, admissionBudget.remainingAllowance()) : Integer.MAX_VALUE;
                    int growth = Math.min(Math.max(0, desired - curCap), Math.min(step, Math.min(maxAddByBytes, budgetAllowance)));
                    if (growth > 0) {
                        nextCap = Math.min(max, curCap + growth);
                        grew = true;
                    }
                }
                if (total >= nextCap || total >= max) {
                    return false;
                }
            }

            int maxInFlight = Math.max(MAX_IN_FLIGHT_PER_POOL_MIN, Math.min(MAX_IN_FLIGHT_PER_POOL_MAX, Math.max(1, nextCap)));
            if (forIdleWarmup) {
                maxInFlight = Math.min(2, maxInFlight);
            }
            if (inFlight >= maxInFlight) {
                return false;
            }
            if (admissionBudget != null && !admissionBudget.tryAcquireCreate()) {
                budgetRejectedCount.increment();
                return false;
            }
            if (grew) {
                this.capacity = nextCap;
                this.lastCapacityGrowthNanos = nowNanos;
                this.consecutiveLowDemandPeriods = 0;
            }
            totalCount.incrementAndGet();
            inFlightCreates.incrementAndGet();
            return true;
        }
    }

    void finishInFlightCreate() {
        inFlightCreates.decrementAndGet();
        if (admissionBudget != null) {
            admissionBudget.releaseInFlight();
        }
        if (waitingBorrowers.get() > 0 && !disposing && !isClosed()) {
            signalBorrowers();
        }
    }

    void releaseReservedSlot() {
        totalCount.decrementAndGet();
        if (admissionBudget != null) {
            admissionBudget.releaseResource();
        }
        signalBorrowers();
    }

    ObjectConf<T> doCreate() {
        if (!reserveSlot(false)) {
            return null;
        }
        return createWithReservedSlot();
    }

    private ObjectConf<T> createWithReservedSlot() {
        IdentityWrapper<T> wrapper = null;
        T createdInstance = null;
        ObjectConf<T> c = null;
        boolean registered = false;
        boolean duplicate = false;
        try {
            T instance = createHandler.get();
            if (instance == null) {
                releaseReservedSlot();
                log.warn("doCreate returned null instance");
                return null;
            }
            createdInstance = instance;
            wrapper = new IdentityWrapper<>(instance);
            c = new ObjectConf<>();
            c.wrapper = wrapper;
            c.initState(ObjectConf.CREATING);
            ObjectConf<T> prev = conf.putIfAbsent(wrapper, c);
            if (prev != null) {
                duplicate = true;
                releaseReservedSlot();
                log.warn("Object '{}' has already in this pool", wrapper);
                return null;
            }
            registered = true;
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
                return null;
            }
            if (activateHandler != null) {
                activateHandler.accept(instance);
            }
            if (!c.casState(ObjectConf.CREATING, ObjectConf.BORROWED, false)) {
                return null;
            }
            onEnterBorrowed();
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
                return null;
            }
            createdCount.increment();
            return c;
        } catch (Throwable e) {
            if (registered) {
                doRetire(c, RETIRE_CLOSE);
            } else {
                releaseReservedSlot();
                if (!duplicate && createdInstance != null) {
                    destroyInstance(createdInstance);
                }
            }
            log.warn("doCreate error", e);
            return null;
        } finally {
            finishInFlightCreate();
        }
    }

    ObjectConf<T> doCreateIdle() {
        if (isIdleCreateBackoffActive() || !reserveSlot(true)) {
            return null;
        }
        IdentityWrapper<T> wrapper = null;
        T createdInstance = null;
        ObjectConf<T> c = null;
        boolean registered = false;
        boolean duplicate = false;
        try {
            T instance = createHandler.get();
            if (instance == null) {
                releaseReservedSlot();
                markIdleCreateFailure();
                log.warn("doCreateIdle returned null instance");
                return null;
            }
            createdInstance = instance;
            wrapper = new IdentityWrapper<>(instance);
            c = new ObjectConf<>();
            c.wrapper = wrapper;
            c.initState(ObjectConf.CREATING);
            ObjectConf<T> prev = conf.putIfAbsent(wrapper, c);
            if (prev != null) {
                duplicate = true;
                releaseReservedSlot();
                markIdleCreateFailure();
                log.warn("Object '{}' has already in this pool", wrapper);
                return null;
            }
            registered = true;
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
                return null;
            }
            if (!validateHandler.test(instance)) {
                doRetire(c, RETIRE_VALIDATE);
                markIdleCreateFailure();
                return null;
            }
            if (passivateHandler != null) {
                passivateHandler.accept(instance);
            }
            if (size() > effectiveCapacityLimit()) {
                doRetire(c, RETIRE_OVER_CAPACITY);
                return null;
            }
            if (!c.casState(ObjectConf.CREATING, ObjectConf.IDLE, true)) {
                return null;
            }
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
                return null;
            }
            createdCount.increment();
            clearIdleCreateFailure();
            offerSharedIdle(c);
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
                return null;
            }
            return c;
        } catch (Throwable e) {
            if (registered) {
                doRetire(c, RETIRE_CLOSE);
            } else {
                releaseReservedSlot();
                if (!duplicate && createdInstance != null) {
                    destroyInstance(createdInstance);
                }
            }
            if (!disposing && !isClosed()) {
                markIdleCreateFailure();
            }
            log.warn("doCreateIdle error", e);
            return null;
        } finally {
            finishInFlightCreate();
        }
    }

    ObjectConf<T> doPoll(long timeout) throws InterruptedException {
        return doPollNanos(TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeout)));
    }

    ObjectConf<T> doPollNanos(long timeoutNanos) throws InterruptedException {
        if (timeoutNanos <= 0L) {
            ObjectConf<T> c;
            while ((c = pollSharedIdle()) != null) {
                if (!c.casState(ObjectConf.IDLE, ObjectConf.BORROWED, false)) {
                    continue;
                }
                onEnterBorrowed();
                if (activateHandler != null) {
                    try {
                        activateHandler.accept(c.wrapper.instance);
                    } catch (Throwable e) {
                        doRetire(c, RETIRE_CLOSE);
                        log.warn("doPoll error", e);
                        continue;
                    }
                }
                return c;
            }
            return null;
        }

        long deadlineNanos = System.nanoTime() + timeoutNanos;
        while (true) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return null;
            }
            ObjectConf<T> c = pollSharedIdleNanos(remainingNanos);
            if (c == null) {
                return null;
            }
            if (!c.casState(ObjectConf.IDLE, ObjectConf.BORROWED, false)) {
                continue;
            }
            onEnterBorrowed();
            if (activateHandler != null) {
                try {
                    activateHandler.accept(c.wrapper.instance);
                } catch (Throwable e) {
                    doRetire(c, RETIRE_CLOSE);
                    log.warn("doPoll error", e);
                    continue;
                }
            }
            return c;
        }
    }

    /**
     * Raw borrow API (zero {@link Lease} allocation).
     * <p>Contract: raw {@link #borrow()} / {@link #recycle(Object)} cannot prevent cross-generation ABA
     * if a caller returns the same raw reference twice after another borrower has acquired it.
     * Prefer {@link #borrowLease()} for async, cross-thread, or network resource workflows.</p>
     */
    public T borrow() throws TimeoutException {
        return borrowConf(false, 0L).wrapper.instance;
    }

    public Lease<T> borrowLease() throws TimeoutException {
        ObjectConf<T> c = borrowConf(false, 0L);
        return new PoolLease<>(this, c, c.getGeneration(), c.wrapper.instance);
    }

    /**
     * Borrows a generation-safe {@link Lease} bounded by the earliest of this pool's {@code borrowTimeout},
     * any active outer borrow deadline, and {@code deadlineNanos}.
     */
    public Lease<T> borrowLeaseUntil(long deadlineNanos) throws TimeoutException {
        ObjectConf<T> c = borrowConf(true, deadlineNanos);
        return new PoolLease<>(this, c, c.getGeneration(), c.wrapper.instance);
    }

    /**
     * Non-blocking borrow attempt against already-idle objects only.
     * <ul>
     *     <li>Never waits on pool {@link Condition}s, never creates new objects, never triggers synchronous refill,
     *         and returns {@code null} immediately if the idle lock is contended or no valid idle object is available.</li>
     *     <li>Safe for I/O / EventLoop callers ONLY when {@code activateHandler} and {@code validateHandler} are
     *         themselves fast and non-blocking.</li>
     * </ul>
     */
    public Lease<T> tryBorrowLease() {
        if (disposing || isClosed()) {
            return null;
        }
        long localMaxLifetime = maxLifetime;
        while (!disposing && !isClosed()) {
            ObjectConf<T> c = tryPollSharedIdle();
            if (c == null) {
                return null;
            }
            if (!c.casState(ObjectConf.IDLE, ObjectConf.BORROWED, false)) {
                continue;
            }
            onEnterBorrowed();
            if (c.isExpired(localMaxLifetime)) {
                doRetire(c, RETIRE_EXPIRED);
                continue;
            }
            if (activateHandler != null) {
                try {
                    activateHandler.accept(c.wrapper.instance);
                } catch (Throwable e) {
                    doRetire(c, RETIRE_CLOSE);
                    log.warn("tryBorrowLease activate error", e);
                    continue;
                }
            }
            long expectedStateAndGen = c.getStateAndGen();
            boolean valid;
            try {
                valid = !disposing && !isClosed() && validateHandler.test(c.wrapper.instance);
            } catch (Throwable e) {
                doRetire(c, RETIRE_CLOSE);
                log.warn("tryBorrowLease validate error", e);
                continue;
            }
            if (!valid) {
                doRetire(c, RETIRE_VALIDATE);
                continue;
            }
            if (disposing || isClosed()
                    || conf.get(c.wrapper) != c
                    || c.getStateAndGen() != expectedStateAndGen) {
                doRetire(c, RETIRE_CLOSE);
                continue;
            }
            borrowAccumulator.increment();
            triggerMinIdleMaintain();
            return new PoolLease<>(this, c, ObjectConf.genOf(expectedStateAndGen), c.wrapper.instance);
        }
        return null;
    }

    private ObjectConf<T> borrowConf(boolean hasExplicitDeadline, long explicitDeadlineNanos) throws TimeoutException {
        checkBorrowable();
        Throwable lastError = null;
        DeadlineSlot deadlineSlot = CURRENT_BORROW_DEADLINE.get();
        boolean hadPrevDeadline = deadlineSlot.active;
        long prevDeadlineNanos = deadlineSlot.deadlineNanos;
        long ownDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(borrowTimeout);
        long deadlineNanos = (hadPrevDeadline && prevDeadlineNanos - ownDeadlineNanos < 0L)
                ? prevDeadlineNanos : ownDeadlineNanos;
        if (hasExplicitDeadline && explicitDeadlineNanos - deadlineNanos < 0L) {
            deadlineNanos = explicitDeadlineNanos;
        }
        deadlineSlot.active = true;
        deadlineSlot.deadlineNanos = deadlineNanos;
        boolean demandRegistered = false;
        long localMaxLifetime = maxLifetime;
        try {
            while (true) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                checkBorrowable();
                ObjectConf<T> c = null;
                try {
                    c = doPollNanos(0L);
                    if (c == null) {
                        if (!demandRegistered) {
                            demandRegistered = true;
                            int pending = pendingBorrowDemand.incrementAndGet();
                            recordConcurrentDemand(borrowedCount.get() + Math.max(waitingBorrowers.get(), pending));
                        }
                        boolean reserved = reserveSlot(false);
                        if (reserved) {
                            c = createWithReservedSlot();
                            if (c == null) {
                                remainingNanos = deadlineNanos - System.nanoTime();
                                if (remainingNanos <= 0L) {
                                    break;
                                }
                                if (!disposing && !isClosed()) {
                                    backoffCreateFailureNanos(remainingNanos);
                                }
                            }
                        } else {
                            remainingNanos = deadlineNanos - System.nanoTime();
                            if (remainingNanos <= 0L) {
                                break;
                            }
                            long queued = DiagnosticMetrics.startNanos();
                            try {
                                c = doPollNanos(remainingNanos);
                            } finally {
                                DiagnosticMetrics.recordElapsedMillis("rx.object_pool.wait.ms", queued, null);
                            }
                        }
                    }

                    if (c != null) {
                        if (c.isExpired(localMaxLifetime)) {
                            doRetire(c, RETIRE_EXPIRED);
                            continue;
                        }
                        long expectedStateAndGen = c.getStateAndGen();
                        checkBorrowable();
                        if (validateHandler.test(c.wrapper.instance)) {
                            // Linearization check: verify pool still open, identity/gen still BORROWED, and within deadline
                            if (disposing || isClosed()
                                    || conf.get(c.wrapper) != c
                                    || c.getStateAndGen() != expectedStateAndGen) {
                                doRetire(c, RETIRE_CLOSE);
                                checkBorrowable();
                                continue;
                            }
                            if (deadlineNanos - System.nanoTime() <= 0L) {
                                // Healthy object validated after borrow deadline: return cleanly to idle and fail timeout
                                recycleLease(c, ObjectConf.genOf(expectedStateAndGen));
                                break;
                            }
                            borrowAccumulator.increment();
                            triggerMinIdleMaintain();
                            return c;
                        }
                        doRetire(c, RETIRE_VALIDATE);
                        if (Thread.currentThread().isInterrupted()) {
                            lastError = new InterruptedException("borrow interrupted during validate");
                            break;
                        }
                    }
                } catch (InterruptedException e) {
                    if (c != null) {
                        doRetire(c, RETIRE_CLOSE);
                    }
                    Thread.currentThread().interrupt();
                    lastError = e;
                    break;
                } catch (Throwable e) {
                    if (c != null) {
                        doRetire(c, RETIRE_CLOSE);
                    }
                    if (isClosed() || disposing) {
                        checkBorrowable();
                    }
                    lastError = e;
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                }
            }
        } finally {
            if (demandRegistered) {
                pendingBorrowDemand.decrementAndGet();
            }
            deadlineSlot.active = hadPrevDeadline;
            deadlineSlot.deadlineNanos = prevDeadlineNanos;
        }
        ResourcePressure.Snapshot snap = resourcePressure.snapshot();
        String msg = "borrow timeout capacity=" + capacity() + " borrowed=" + borrowedSize()
                + " idle=" + idleSize() + " waiting=" + waitingSize() + " creating=" + inFlightCreateCount()
                + " mem=" + snap.effectiveMemoryLevel(System.nanoTime()) + " source=" + snap.memorySource
                + " directBytes=" + snap.directUsedBytes;
        if (lastError != null) {
            msg += ": " + lastError.getMessage();
        }
        borrowTimeoutCount.increment();
        throw new TimeoutException(msg);
    }

    void backoffCreateFailure(long remainingTime) throws InterruptedException {
        backoffCreateFailureNanos(TimeUnit.MILLISECONDS.toNanos(Math.max(1L, remainingTime)));
    }

    void backoffCreateFailureNanos(long remainingNanos) throws InterruptedException {
        long waitNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(100L), Math.max(1L, remainingNanos));
        LockSupport.parkNanos(waitNanos);
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    void checkBorrowable() throws TimeoutException {
        checkNotClosed();
        if (disposing) {
            throw new TimeoutException("pool disposing");
        }
    }

    public void recycle(@NonNull T obj) {
        IdentityWrapper<Object> lk = lookupKey.get();
        ObjectConf<T> c;
        try {
            lk.instance = obj;
            c = conf.get(lk);
        } finally {
            lk.instance = null;
        }
        if (c == null) {
            return;
        }
        recycle(c);
    }

    void recycle(ObjectConf<T> c) {
        if (conf.get(c.wrapper) != c) {
            return;
        }
        if (!c.casState(ObjectConf.BORROWED, ObjectConf.VALIDATING, false)) {
            if (c.isRetired() || conf.get(c.wrapper) != c) {
                return;
            }
            throw new InvalidException("Object '{}' has already in this pool", c.wrapper);
        }
        onLeaveBorrowed();
        finishRecycleValidating(c, true);
    }

    void recycleLease(ObjectConf<T> c, long expectedGen) {
        if (conf.get(c.wrapper) != c) {
            return;
        }
        if (!c.casStateForGen(expectedGen, ObjectConf.BORROWED, ObjectConf.VALIDATING, false)) {
            return;
        }
        onLeaveBorrowed();
        try {
            finishRecycleValidating(c, false);
        } finally {
            notifyReleaseObserver(false);
        }
    }

    void discardLease(ObjectConf<T> c, long expectedGen) {
        if (conf.get(c.wrapper) != c) {
            return;
        }
        if (!c.casStateForGen(expectedGen, ObjectConf.BORROWED, ObjectConf.RETIRED, false)) {
            return;
        }
        onLeaveBorrowed();
        try {
            doRetire(c, RETIRE_CLOSE);
        } finally {
            notifyReleaseObserver(true);
        }
    }

    private void notifyReleaseObserver(boolean discarded) {
        Consumer<Boolean> observer = releaseObserver;
        if (observer != null) {
            try {
                observer.accept(discarded ? Boolean.TRUE : Boolean.FALSE);
            } catch (Throwable e) {
                log.warn("ObjectPool {} releaseObserver error", name != null ? name : "unnamed", e);
            }
        }
    }

    private void finishRecycleValidating(ObjectConf<T> c, boolean throwIfAlreadyInPool) {
        try {
            if (disposing || isClosed()) {
                if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                    doRetire(c, RETIRE_CLOSE);
                }
                return;
            }
            if (size() > effectiveCapacityLimit()) {
                if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                    doRetire(c, RETIRE_OVER_CAPACITY);
                }
                return;
            }
            if (!validateHandler.test(c.wrapper.instance)) {
                if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                    doRetire(c, RETIRE_VALIDATE);
                }
                return;
            }
            if (passivateHandler != null) {
                passivateHandler.accept(c.wrapper.instance);
            }
        } catch (Throwable e) {
            if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                doRetire(c, RETIRE_CLOSE);
            }
            throw e;
        }

        if (disposing || isClosed()) {
            if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                doRetire(c, RETIRE_CLOSE);
            }
            return;
        }
        if (size() > effectiveCapacityLimit()) {
            if (c.casState(ObjectConf.VALIDATING, ObjectConf.RETIRED, false)) {
                doRetire(c, RETIRE_OVER_CAPACITY);
            }
            return;
        }
        if (conf.get(c.wrapper) != c) {
            return;
        }
        if (c.casState(ObjectConf.VALIDATING, ObjectConf.IDLE, true)) {
            offerSharedIdle(c);
            if (disposing || isClosed()) {
                doRetire(c, RETIRE_CLOSE);
            }
        } else if (throwIfAlreadyInPool) {
            if (c.isRetired() || conf.get(c.wrapper) != c) {
                return;
            }
            throw new InvalidException("Object '{}' has already in this pool", c.wrapper);
        }
    }

    void recordDiagnosticMetrics(long borrowsInWindow, int peakDemand, int currentCapacity) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        String tags = diagnosticTags();
        int total = size();
        int idle = idleSize();
        int borrowed = borrowedCount.get();
        int active = Math.max(borrowed, Math.max(0, total - idle));
        DiagnosticMetrics.record("rx.object_pool.size.count", total, tags);
        DiagnosticMetrics.record("rx.object_pool.capacity.count", currentCapacity, tags);
        DiagnosticMetrics.record("rx.object_pool.idle.count", idle, tags);
        DiagnosticMetrics.record("rx.object_pool.active.count", active, tags);
        DiagnosticMetrics.record("rx.object_pool.borrowed.count", borrowed, tags);
        DiagnosticMetrics.record("rx.object_pool.waiting.count", waitingBorrowers.get(), tags);
        DiagnosticMetrics.record("rx.object_pool.borrow.window.count", borrowsInWindow, tags);
        DiagnosticMetrics.record("rx.object_pool.peak_demand.count", peakDemand, tags);
        DiagnosticMetrics.record("rx.object_pool.target.count", currentCapacity, tags);
        DiagnosticMetrics.record("rx.object_pool.target.total.count", currentCapacity, tags);
        DiagnosticMetrics.record("rx.object_pool.created.count", createdCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.retired.count", retiredCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.retired.leaked.count", leakedRetiredCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.borrow.timeout.count", borrowTimeoutCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.maintain.rejected.count", maintainRejectedCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.budget.rejected.count", budgetRejectedCount.sum(), tags);
        DiagnosticMetrics.record("rx.object_pool.pressure.suppressed.count", pressureSuppressedCount.sum(), tags);
    }

    private String diagnosticTags() {
        StringBuilder b = new StringBuilder(96)
                .append("pool=").append(Integer.toHexString(System.identityHashCode(this)))
                .append(",handler=").append(sanitizeMetricTag(createHandler.getClass().getName()));
        String localName = name;
        if (localName != null && localName.length() != 0) {
            b.append(",name=").append(sanitizeMetricTag(localName));
        }
        return b.toString();
    }

    private static String sanitizeMetricTag(String value) {
        if (value == null || value.length() == 0) {
            return "unknown";
        }
        return value.replace(',', '_').replace('\r', ' ').replace('\n', ' ');
    }
}
