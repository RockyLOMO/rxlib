package org.rx.core;

import io.netty.util.internal.ThreadLocalRandom;
import lombok.NonNull;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.bean.DateTime;
import org.rx.bean.FlagsEnum;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.util.function.Action;
import org.rx.util.function.Func;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.Time;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.*;

// Java 11 ForkJoinPool.commonPool() has class loading issue
@Slf4j
public final class Tasks {
    private static final class GlobalPoolHolder {
        static final ThreadPool POOL = ThreadPool.createGlobalPool();
    }

    static final ExecutorService executor;
    static final ExecutorService completableFutureExecutor;
    static final WheelTimer timer;
    static final Queue<Action> shutdownActions = new ConcurrentLinkedQueue<>();
    static final Object unsafe;
    static final Method unsafeStaticFieldBase;
    static final Method unsafeStaticFieldOffset;
    static final Method unsafePutObject;

    static {
        Object u = null;
        Method staticFieldBase = null, staticFieldOffset = null, putObject = null;
        try {
            Field field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            field.setAccessible(true);
            u = field.get(null);
            Class<?> unsafeType = u.getClass();
            staticFieldBase = unsafeType.getMethod("staticFieldBase", Field.class);
            staticFieldOffset = unsafeType.getMethod("staticFieldOffset", Field.class);
            putObject = unsafeType.getMethod("putObject", Object.class, long.class, Object.class);
        } catch (Throwable e) {
            log.warn("initUnsafe", e);
        }
        unsafe = u;
        unsafeStaticFieldBase = staticFieldBase;
        unsafeStaticFieldOffset = staticFieldOffset;
        unsafePutObject = putObject;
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
        completableFutureExecutor = Executors.unconfigurableExecutorService(executor);
        timer = new WheelTimer(executor);

        Runtime.getRuntime().addShutdownHook(new Thread(Tasks::drainShutdownActions));

        // Delay CompletableFuture async-pool patching to avoid expanding the static-init dependency chain.
        timer.setTimeout(Tasks::initCompletableFutureAsyncPool, 1000);
    }

    static boolean initCompletableFutureAsyncPool() {
        if (!RxConfig.INSTANCE.threadPool.patchCompletableFutureAsyncPool) {
            log.info("CompletableFuture async pool patch disabled by app.threadPool.patchCompletableFutureAsyncPool=false");
            recordCompletableFuturePatchMetric("disabled", "none");
            return false;
        }

        if (setCompletableFutureAsyncPool("asyncPool")) {
            log.info("CompletableFuture async pool patched, field=asyncPool");
            recordCompletableFuturePatchMetric("success", "asyncPool");
            return true;
        }
        if (setCompletableFutureAsyncPool("ASYNC_POOL")) {
            log.info("CompletableFuture async pool patched, field=ASYNC_POOL");
            recordCompletableFuturePatchMetric("success", "ASYNC_POOL");
            return true;
        }
        log.warn("CompletableFuture async pool patch failed, field not found or write rejected, java={}",
                System.getProperty("java.version"));
        recordCompletableFuturePatchMetric("failed", "none");
        return false;
    }

    private static boolean setCompletableFutureAsyncPool(String fieldName) {
        try {
            Field field = CompletableFuture.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            // Force class initialization first, otherwise JDK17 may overwrite the patched field later.
            field.get(null);
            if (!Modifier.isFinal(field.getModifiers())) {
                field.set(null, completableFutureExecutor);
            } else if (!unsafeWriteStaticField(field, completableFutureExecutor)) {
                return false;
            }
            return field.get(null) == completableFutureExecutor;
        } catch (NoSuchFieldException e) {
            return false;
        } catch (Throwable e) {
            log.warn("setAsyncPool {}", fieldName, e);
            return false;
        }
    }

    private static boolean unsafeWriteStaticField(Field field, Object value) {
        if (unsafe == null || unsafeStaticFieldBase == null || unsafeStaticFieldOffset == null || unsafePutObject == null) {
            return false;
        }
        try {
            Object base = unsafeStaticFieldBase.invoke(unsafe, field);
            long offset = ((Number) unsafeStaticFieldOffset.invoke(unsafe, field)).longValue();
            unsafePutObject.invoke(unsafe, base, offset, value);
            return field.get(null) == value;
        } catch (Throwable e) {
            log.warn("unsafeWriteStaticField {}", field.getName(), e);
            return false;
        }
    }

    private static void recordCompletableFuturePatchMetric(String result, String field) {
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.thread_pool.completable_future.patch.count", 1D,
                    "result=" + result + ",field=" + field);
        }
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

    public static ExecutorService executor() {
        return executor;
    }

    public static WheelTimer timer() {
        return timer;
    }

    public static void shutdown() {
        executor.shutdown();
    }

    public static List<Runnable> shutdownNow() {
        return executor.shutdownNow();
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
