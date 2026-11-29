package org.rx.core;

import io.netty.util.internal.ThreadLocalRandom;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.bean.DateTime;
import org.rx.bean.FlagsEnum;
import org.rx.util.function.Action;
import org.rx.util.function.Func;

import java.sql.Time;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

@Slf4j
public final class Tasks {
    private static volatile boolean globalPoolInitialized;

    private static final class GlobalPoolHolder {
        static final ThreadPool POOL = initGlobalPool();

        private static ThreadPool initGlobalPool() {
            ThreadPool p = ThreadPool.createGlobalPool();
            globalPoolInitialized = true;
            return p;
        }
    }

    /**
     * Pre-reserved slot in the bounded internal completion finalizer.
     * Ensures an already-admitted critical operation keeps a guaranteed slot inside the 1024-slot
     * finalizer queue even when unreserved/general traffic saturates the remaining capacity.
     */
    public static final class FinalizationPermit {
        private final AtomicBoolean consumed = new AtomicBoolean();

        FinalizationPermit() {
        }

        public boolean isConsumed() {
            return consumed.get();
        }

        /**
         * Dispatches the critical finalization task using this pre-reserved slot.
         * Returns false only if this permit was already released or dispatched.
         */
        public boolean dispatch(@NonNull Runnable task) {
            if (!consumed.compareAndSet(false, true)) {
                return false;
            }
            CompletionFinalizerHolder.activePermits.decrementAndGet();
            try {
                CompletionFinalizerHolder.EXECUTOR.execute(() -> {
                    CompletionFinalizerHolder.occupiedSlots.decrementAndGet();
                    runFinalizerSafely(task);
                });
                finalizerDispatchedCount.increment();
                finalizerReservedDispatchedCount.increment();
                return true;
            } catch (RejectedExecutionException e) {
                CompletionFinalizerHolder.occupiedSlots.decrementAndGet();
                recordFinalizerDrop();
                return false;
            }
        }

        /**
         * Releases an unused pre-reserved slot when the operation finishes normally without needing finalization.
         */
        public void release() {
            if (consumed.compareAndSet(false, true)) {
                CompletionFinalizerHolder.activePermits.decrementAndGet();
                CompletionFinalizerHolder.occupiedSlots.decrementAndGet();
            }
        }
    }

    /**
     * Strictly bounded internal off-timer / off-EventLoop finalization dispatcher.
     * Used ONLY for delivering timeout failures, SERIAL off-timer cleanup, and critical control completions
     * when both Net (priority) and Global pools are saturated simultaneously.
     * Lazy 0..2 daemon threads with 30s idle expiry and 1024-slot bounded queue — NOT a general business pool.
     * Invariant: {@code EXECUTOR.getQueue().size() + activePermits <= occupiedSlots <= QUEUE_CAPACITY}.
     */
    private static final class CompletionFinalizerHolder {
        static final int QUEUE_CAPACITY = 1024;
        static final int MAX_RESERVED_PERMITS = 512;
        static final int MAX_PENDING_RETRIES = 256;
        static final int MAX_RETRY_ATTEMPTS = 25;
        static final long RETRY_BASE_DELAY_MS = 20L;
        static final long RETRY_MAX_DELAY_MS = 200L;
        static final AtomicInteger THREAD_SEQ = new AtomicInteger();
        static final AtomicInteger occupiedSlots = new AtomicInteger();
        static final AtomicInteger activePermits = new AtomicInteger();
        static final AtomicInteger pendingRetries = new AtomicInteger();
        static final ThreadPoolExecutor EXECUTOR = createExecutor();

        private static ThreadPoolExecutor createExecutor() {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                    2, 2, 30L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, ThreadPool.POOL_NAME_PREFIX + "finalizer-" + THREAD_SEQ.incrementAndGet());
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            exec.allowCoreThreadTimeOut(true);
            return exec;
        }
    }

    static final LongAdder finalizerDispatchedCount = new LongAdder();
    static final LongAdder finalizerReservedDispatchedCount = new LongAdder();
    static final LongAdder finalizerDroppedCount = new LongAdder();
    static final LongAdder finalizerRetriedCount = new LongAdder();
    static final LongAdder finalizerExhaustedCount = new LongAdder();
    private static final AtomicLong lastFinalizerDropWarnNanos = new AtomicLong();
    private static final AtomicLong lastFinalizerExhaustWarnNanos = new AtomicLong();
    private static final long FINALIZER_DROP_WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5L);

    static final ExecutorService executor;
    static final WheelTimer timer;
    static final Queue<Action> shutdownActions = new ConcurrentLinkedQueue<>();

    static {
        executor = new AbstractExecutorService() {
            @Override
            public Future<?> submit(Runnable task) {
                return pool().submit(task);
            }

            @Override
            public <T> Future<T> submit(Runnable task, T result) {
                return pool().submit(task, result);
            }

            @Override
            public <T> Future<T> submit(Callable<T> task) {
                return pool().submit(task);
            }

            @Override
            public void execute(Runnable command) {
                pool().execute(command);
            }

            @Override
            public void shutdown() {
                log.warn("Ignore Tasks.executor().shutdown(); Tasks is a global wrapper");
            }

            @Override
            public List<Runnable> shutdownNow() {
                log.warn("Ignore Tasks.executor().shutdownNow(); Tasks is a global wrapper");
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return false;
            }
        };
        timer = new WheelTimer(executor);

        Runtime.getRuntime().addShutdownHook(new Thread(Tasks::drainShutdownActions));
    }

    private static void drainShutdownActions() {
        Action fn;
        while ((fn = shutdownActions.poll()) != null) {
            try {
                fn.invoke();
            } catch (Throwable e) {
                log.error("shutdownHook", e);
            }
        }
    }

    public static ThreadPool pool() {
        return GlobalPoolHolder.POOL;
    }

    static boolean isGlobalPoolInitialized() {
        return globalPoolInitialized;
    }

    /**
     * Atomically reserves a pre-allocated slot inside the bounded 1024-slot completion finalizer
     * for a critical operation (e.g., NTP timeout, UDP punch deadline, RPC COMPUTE_ARGS, reconnect, SERIAL).
     * Returns {@code null} when reservation cap ({@code 512}) or total capacity ({@code 1024}) is reached.
     * Callers MUST invoke either {@link FinalizationPermit#release()} on normal completion or
     * {@link FinalizationPermit#dispatch(Runnable)} on finalization failure.
     */
    public static FinalizationPermit tryReserveFinalization() {
        while (true) {
            int curPermits = CompletionFinalizerHolder.activePermits.get();
            if (curPermits >= CompletionFinalizerHolder.MAX_RESERVED_PERMITS) {
                return null;
            }
            if (CompletionFinalizerHolder.activePermits.compareAndSet(curPermits, curPermits + 1)) {
                break;
            }
        }
        while (true) {
            int curSlots = CompletionFinalizerHolder.occupiedSlots.get();
            if (curSlots >= CompletionFinalizerHolder.QUEUE_CAPACITY) {
                CompletionFinalizerHolder.activePermits.decrementAndGet();
                return null;
            }
            if (CompletionFinalizerHolder.occupiedSlots.compareAndSet(curSlots, curSlots + 1)) {
                return new FinalizationPermit();
            }
        }
    }

    /**
     * Returns {@code true} when all 1024 bounded finalizer slots are occupied (queued tasks + active reservations).
     * Admission-controlled critical operations should reject/fast-path new work rather than starving admitted work.
     */
    public static boolean isFinalizerSaturated() {
        return CompletionFinalizerHolder.occupiedSlots.get() >= CompletionFinalizerHolder.QUEUE_CAPACITY
                || CompletionFinalizerHolder.EXECUTOR.getQueue().remainingCapacity() == 0;
    }

    /**
     * Dispatches a critical finalization or timeout-completion task off the WheelTimer / EventLoop thread
     * into the fixed bounded internal finalizer (max 2 lazy daemon threads, 1024 queue slots).
     * Never blocks the caller; returns false and records a dropped metric only if the bounded queue overflows.
     */
    public static boolean dispatchFinalization(@NonNull Runnable task) {
        while (true) {
            int cur = CompletionFinalizerHolder.occupiedSlots.get();
            if (cur >= CompletionFinalizerHolder.QUEUE_CAPACITY) {
                recordFinalizerDrop();
                return false;
            }
            if (CompletionFinalizerHolder.occupiedSlots.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        try {
            CompletionFinalizerHolder.EXECUTOR.execute(() -> {
                CompletionFinalizerHolder.occupiedSlots.decrementAndGet();
                runFinalizerSafely(task);
            });
            finalizerDispatchedCount.increment();
            return true;
        } catch (RejectedExecutionException e) {
            CompletionFinalizerHolder.occupiedSlots.decrementAndGet();
            recordFinalizerDrop();
            return false;
        }
    }

    /**
     * Unified critical finalization handoff:
     * <ol>
     *     <li>Always executes {@code internalCleanup} immediately (must be O(1) non-blocking internal state cleanup;
     *         never arbitrary user callbacks).</li>
     *     <li>Delivers {@code userDelivery} off WheelTimer / EventLoop via the pre-reserved {@code permit} first
     *         (guaranteed slot inside the 1024-slot queue), falling back to {@link #dispatchFinalization(Runnable)}
     *         and finally bounded non-blocking WheelTimer re-offer retries (never running user callbacks on WheelTimer).</li>
     *     <li>If bounded retries cannot be scheduled or exhaust (e.g. finalizer workers permanently deadlocked by
     *         untrusted user callbacks), records explicit exhaustion metrics and returns {@code false}.</li>
     * </ol>
     */
    public static boolean dispatchCriticalFinalization(FinalizationPermit permit, Runnable internalCleanup,
                                                       Runnable userDelivery, String context) {
        if (internalCleanup != null) {
            try {
                internalCleanup.run();
            } catch (Throwable e) {
                log.warn("Critical finalization internal cleanup error ({})", context, e);
            }
        }
        if (userDelivery == null) {
            if (permit != null) {
                permit.release();
            }
            return true;
        }
        if (permit != null && permit.dispatch(userDelivery)) {
            return true;
        }
        if (dispatchFinalization(userDelivery)) {
            return true;
        }
        return tryScheduleFinalizationRetry(userDelivery, context);
    }

    private static boolean tryScheduleFinalizationRetry(Runnable userDelivery, String context) {
        if (timer.isShutdown()) {
            recordFinalizerExhausted(context, "timer-shutdown");
            return false;
        }
        while (true) {
            int cur = CompletionFinalizerHolder.pendingRetries.get();
            if (cur >= CompletionFinalizerHolder.MAX_PENDING_RETRIES) {
                recordFinalizerExhausted(context, "retry-cap");
                return false;
            }
            if (CompletionFinalizerHolder.pendingRetries.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        scheduleFinalizationRetryStep(userDelivery, context, 1);
        return true;
    }

    private static void scheduleFinalizationRetryStep(Runnable userDelivery, String context, int attempt) {
        long delayMs = Math.min(CompletionFinalizerHolder.RETRY_MAX_DELAY_MS,
                CompletionFinalizerHolder.RETRY_BASE_DELAY_MS << Math.min(4, attempt - 1));
        try {
            timer.setDirectTimeout(() -> {
                // Runs on WheelTimer thread: ONLY O(1) non-blocking queue offer, NEVER invokes userDelivery inline!
                if (dispatchFinalization(userDelivery)) {
                    CompletionFinalizerHolder.pendingRetries.decrementAndGet();
                    finalizerRetriedCount.increment();
                    return;
                }
                if (attempt < CompletionFinalizerHolder.MAX_RETRY_ATTEMPTS && !timer.isShutdown()) {
                    scheduleFinalizationRetryStep(userDelivery, context, attempt + 1);
                    return;
                }
                CompletionFinalizerHolder.pendingRetries.decrementAndGet();
                recordFinalizerExhausted(context, "retries-exhausted");
            }, delayMs);
        } catch (Throwable e) {
            CompletionFinalizerHolder.pendingRetries.decrementAndGet();
            recordFinalizerExhausted(context, "schedule-error");
        }
    }

    private static void runFinalizerSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable e) {
            log.warn("Bounded completion finalizer task error", e);
        }
    }

    private static void recordFinalizerDrop() {
        finalizerDroppedCount.increment();
        if (org.rx.diagnostic.DiagnosticMetrics.isEnabled()) {
            org.rx.diagnostic.DiagnosticMetrics.record("rx.thread_pool.finalizer.dropped.count", 1D);
        }
        long now = System.nanoTime();
        long prev = lastFinalizerDropWarnNanos.get();
        if ((prev == 0L || now - prev >= FINALIZER_DROP_WARN_INTERVAL_NANOS)
                && lastFinalizerDropWarnNanos.compareAndSet(prev, now)) {
            log.warn("Bounded completion finalizer queue full (cap={}, activePermits={}), dropped={}",
                    CompletionFinalizerHolder.QUEUE_CAPACITY,
                    CompletionFinalizerHolder.activePermits.get(),
                    finalizerDroppedCount.sum());
        }
    }

    private static void recordFinalizerExhausted(String context, String reason) {
        finalizerExhaustedCount.increment();
        if (org.rx.diagnostic.DiagnosticMetrics.isEnabled()) {
            org.rx.diagnostic.DiagnosticMetrics.record("rx.thread_pool.finalizer.exhausted.count", 1D,
                    "reason=" + reason);
        }
        long now = System.nanoTime();
        long prev = lastFinalizerExhaustWarnNanos.get();
        if ((prev == 0L || now - prev >= FINALIZER_DROP_WARN_INTERVAL_NANOS)
                && lastFinalizerExhaustWarnNanos.compareAndSet(prev, now)) {
            log.error("Critical completion finalization exhausted ({}, reason={}, occupied={}, permits={}, retries={}, exhausted={})",
                    context, reason,
                    CompletionFinalizerHolder.occupiedSlots.get(),
                    CompletionFinalizerHolder.activePermits.get(),
                    CompletionFinalizerHolder.pendingRetries.get(),
                    finalizerExhaustedCount.sum());
        }
    }

    public static int finalizerOccupiedSlots() {
        return CompletionFinalizerHolder.occupiedSlots.get();
    }

    public static int finalizerActivePermits() {
        return CompletionFinalizerHolder.activePermits.get();
    }

    public static int finalizerQueueSize() {
        return CompletionFinalizerHolder.EXECUTOR.getQueue().size();
    }

    public static int finalizerPendingRetries() {
        return CompletionFinalizerHolder.pendingRetries.get();
    }

    public static long finalizerDroppedCount() {
        return finalizerDroppedCount.sum();
    }

    public static long finalizerExhaustedCount() {
        return finalizerExhaustedCount.sum();
    }

    public static long finalizerRetriedCount() {
        return finalizerRetriedCount.sum();
    }

    public static ExecutorService executor() {
        return executor;
    }

    public static WheelTimer timer() {
        return timer;
    }

    public static void addShutdownHook(Action fn) {
        shutdownActions.offer(fn);
    }

    @SneakyThrows
    @SafeVarargs
    public static <T> T sequentialRetry(Func<T>... funcs) {
        Throwable last = null;
        for (Func<T> func : funcs) {
            try {
                return func.invoke();
            } catch (Throwable e) {
                last = e;
            }
        }
        if (last != null) {
            throw last;
        }
        return null;
    }

    @SneakyThrows
    @SafeVarargs
    public static <T> T randomRetry(Func<T>... funcs) {
        int mid = ThreadLocalRandom.current().nextInt(0, funcs.length);
        Throwable last = null;
        for (int i = 0; i < mid; i++) {
            try {
                return funcs[i].invoke();
            } catch (Throwable e) {
                last = e;
            }
        }
        for (int i = mid; i < funcs.length; i++) {
            try {
                return funcs[i].invoke();
            } catch (Throwable e) {
                last = e;
            }
        }
        if (last != null) {
            throw last;
        }
        return null;
    }

    @SneakyThrows
    public static <T> T await(Future<T> future) {
        if (future.isDone()) {
            return future instanceof CompletableFuture ? ((CompletableFuture<T>) future).join() : future.get();
        }
        if (future instanceof ThreadPool.PoolFuture) {
            return future instanceof CompletableFuture ? ((CompletableFuture<T>) future).join() : future.get();
        }
        int token = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, null);
        try {
            if (future instanceof CompletableFuture) {
                return ((CompletableFuture<T>) future).join();
            }
            return future.get();
        } finally {
            ThreadPool.afterManagedBlock(token);
        }
    }

    public static <T> T awaitQuietly(Func<T> func, long millis) {
        return awaitQuietly(run(func), millis);
    }

    public static <T> T awaitQuietly(Future<T> future, long millis) {
        int token = 0;
        if (!future.isDone() && !(future instanceof ThreadPool.PoolFuture)) {
            token = ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, null);
        }
        try {
            return future.get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.warn("awaitNow {} timeout", Reflects.CLASS_TRACER.getClassTrace(2).getName());
        } catch (Exception e) {
            log.error("awaitQuietly", e);
        } finally {
            ThreadPool.afterManagedBlock(token);
        }
        return null;
    }

    public static Future<Void> run(Action task) {
        return pool().run(task);
    }

    public static Future<Void> run(Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().run(task, taskId, flags);
    }

    public static <T> Future<T> run(Func<T> task) {
        return pool().run(task);
    }

    public static <T> Future<T> run(Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().run(task, taskId, flags);
    }

    public static CompletableFuture<Void> runAsync(Action task) {
        return pool().runAsync(task);
    }

    public static CompletableFuture<Void> runAsync(Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().runAsync(task, taskId, flags);
    }

    public static <T> CompletableFuture<T> runAsync(Func<T> task) {
        return pool().runAsync(task);
    }

    public static <T> CompletableFuture<T> runAsync(Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().runAsync(task, taskId, flags);
    }

    public static boolean tryExecute(@NonNull Runnable command) {
        return pool().tryExecute(command);
    }

    public static Future<Void> tryRun(@NonNull Action task) {
        try {
            return pool().trySubmit(ThreadPool.Task.adapt(task, null, null));
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    public static <T> Future<T> tryRun(@NonNull Func<T> task) {
        try {
            return pool().trySubmit(ThreadPool.Task.adapt(task, null, null));
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    public static CompletableFuture<Void> tryRunAsync(@NonNull Action task) {
        return tryRunAsync(task, null, null);
    }

    public static CompletableFuture<Void> tryRunAsync(@NonNull Action task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().tryRunAsync(task, taskId, flags);
    }

    public static <T> CompletableFuture<T> tryRunAsync(@NonNull Func<T> task) {
        return tryRunAsync(task, null, null);
    }

    public static <T> CompletableFuture<T> tryRunAsync(@NonNull Func<T> task, Object taskId, FlagsEnum<RunFlag> flags) {
        return pool().tryRunAsync(task, taskId, flags);
    }

    public static TimeoutFuture<?> setTimeout(Action task, long delay) {
        return timer.setTimeout(task, delay);
    }

    public static TimeoutFuture<?> setTimeout(Action task, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return timer.setTimeout(task, delay, taskId, flags);
    }

    public static List<? extends ScheduledFuture<?>> scheduleDaily(Action task, String... timeArray) {
        return Linq.from(timeArray).select(p -> scheduleDaily(task, Time.valueOf(p))).toList();
    }

    /**
     * 每天按指定时间执行
     *
     * @param task Action
     * @param time "HH:mm:ss"
     * @return Future
     */
    public static ScheduledFuture<?> scheduleDaily(@NonNull Action task, @NonNull Time time) {
        long oneDay = Constants.ONE_DAY_TOTAL_SECONDS * 1000;
        long initDelay = DateTime.now().setTimePart(time.toString()).getTime() - System.currentTimeMillis();
        initDelay = initDelay > 0 ? initDelay : oneDay + initDelay;

        return schedulePeriod(task, initDelay, oneDay);
    }

    public static ScheduledFuture<?> schedulePeriod(Action task, long period) {
        return schedulePeriod(task, period, period);
    }

    public static ScheduledFuture<?> schedulePeriod(@NonNull Action task, long initialDelay, long period) {
        // WheelTimer passes d=0 only on the first tick; clamp 0 to 1ms so subsequent ticks use period without extra state.
        long init = initialDelay == 0 ? 1 : initialDelay;
        return timer.setTimeout(task, d -> d == 0 ? init : period, null, Constants.TIMER_PERIOD_FLAG);
    }
}
