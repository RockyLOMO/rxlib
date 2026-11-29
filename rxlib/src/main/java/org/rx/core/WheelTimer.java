package org.rx.core;

import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import io.netty.util.Timer;
import io.netty.util.TimerTask;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.ThreadLocalRandom;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.bean.DateTime;
import org.rx.bean.FlagsEnum;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.util.function.Action;
import org.rx.util.function.Func;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;

@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PROTECTED)
public class WheelTimer extends AbstractExecutorService implements ScheduledExecutorService {
    static final class TimerWorkerThread extends FastThreadLocalThread {
        TimerWorkerThread(ThreadGroup group, Runnable target, String name) {
            super(group, target, name);
        }
    }

    public static boolean isTimerThread() {
        return Thread.currentThread() instanceof TimerWorkerThread;
    }

    private static ThreadFactory newTimerThreadFactory() {
        return new DefaultThreadFactory(ThreadPool.POOL_NAME_PREFIX + "TIMER", true, Thread.NORM_PRIORITY) {
            @Override
            protected Thread newThread(Runnable r, String name) {
                return new TimerWorkerThread(threadGroup, r, name);
            }
        };
    }
    class Task<T> implements TimerTask, TimeoutFuture<T> {
        final Func<T> fn;
        final FlagsEnum<TimeoutFlag> flags;
        final Object id;
        final LongUnaryOperator nextDelayFn;
        final ExecutorService targetExecutor;
        final boolean directSignal;
        final boolean priority;
        final Consumer<Throwable> onFinalFailure;
        final String traceId;
        final StackTraceElement[] stackTrace;
        final CountDownLatch createdLatch = new CountDownLatch(1);
        final CountDownLatch executionLatch = new CountDownLatch(1);
        final AtomicBoolean published = new AtomicBoolean();
        final AtomicBoolean cancelRequested = new AtomicBoolean();
        long delay;
        long expiredTime;
        int transientRejectionRetries;
        long firstRejectionNanos;
        volatile Timeout timeout;
        volatile Future<T> future;
        volatile boolean executionStarted;
        volatile boolean executionCompleted;
        volatile boolean cancelMayInterruptIfRunning;
        volatile T result;
        volatile Throwable terminalError;

        Task(Func<T> fn, FlagsEnum<TimeoutFlag> flags, Object id, LongUnaryOperator nextDelayFn) {
            this(fn, flags, id, nextDelayFn, null, false, false, null);
        }

        Task(Func<T> fn, FlagsEnum<TimeoutFlag> flags, Object id, LongUnaryOperator nextDelayFn,
                ExecutorService targetExecutor, boolean directSignal) {
            this(fn, flags, id, nextDelayFn, targetExecutor, directSignal, false, null);
        }

        Task(Func<T> fn, FlagsEnum<TimeoutFlag> flags, Object id, LongUnaryOperator nextDelayFn,
                ExecutorService targetExecutor, boolean directSignal, boolean priority,
                Consumer<Throwable> onFinalFailure) {
            this.fn = fn;
            this.flags = flags == null ? TimeoutFlag.NONE.flags() : flags;
            this.id = id;
            this.nextDelayFn = nextDelayFn;
            this.targetExecutor = targetExecutor;
            this.directSignal = directSignal;
            this.priority = priority;
            this.onFinalFailure = onFinalFailure;
            this.traceId = ThreadPool.traceId();
            this.stackTrace = captureStackTrace();
        }

        private ExecutorService effectiveExecutor() {
            return targetExecutor != null ? targetExecutor : executor;
        }

        @Override
        public void run(Timeout timeout) {
            this.timeout = timeout;
            if (cancelRequested.get() || !isCurrentHolder() || shutdownNow) {
                completeTask();
                publish();
                return;
            }

            if (directSignal) {
                runDirectSignal(timeout);
                return;
            }

            ExecutorService target = effectiveExecutor();
            try {
                Future<T> submitted = submitToExecutor((Callable<T>) ThreadPool.Task.adaptWithTrace(() -> {
                    runningTaskCount.incrementAndGet();
                    executionStarted = true;
                    executedCount.increment();
                    recordDiagnosticMetrics(false);
                    AsyncTrace.Scope traceScope = null;
                    boolean doContinue = false;
                    try {
                        traceScope = beginTrace(traceId, stackTrace);
                        doContinue = flags.has(TimeoutFlag.PERIOD);
                        T value = fn.get();
                        result = value;
                        return value;
                    } catch (Throwable e) {
                        terminalError = e;
                        throw e;
                    } finally {
                        try {
                            executionCompleted = true;
                            executionLatch.countDown();
                            onExecutionFinished(ThreadPool.continueFlag(doContinue), timeout.timer());
                        } finally {
                            try {
                                endTrace(traceScope);
                            } finally {
                                runningTaskCount.decrementAndGet();
                            }
                        }
                    }
                }, traceId, priority ? RunFlag.PRIORITY.flags(RunFlag.THREAD_TRACE) : RunFlag.THREAD_TRACE.flags()), target);
                transientRejectionRetries = 0;
                firstRejectionNanos = 0L;
                future = submitted;
                publish();
                if (cancelRequested.get() && submitted.cancel(cancelMayInterruptIfRunning)) {
                    completeTask();
                }
            } catch (RejectedExecutionException e) {
                rejectedCount.increment();
                boolean transientSaturation = !target.isShutdown() && !shutdown && !shutdownNow
                        && !cancelRequested.get() && isCurrentHolder();
                if (transientSaturation && flags.has(TimeoutFlag.PERIOD)) {
                    if (log.isWarnEnabled()) {
                        log.warn("WheelTimer periodic task {} rejected by saturated executor, rescheduling next tick", this);
                    }
                    recordDiagnosticMetrics(false);
                    rescheduleAfterRejection(timeout.timer());
                    return;
                }
                if (transientSaturation && tryRescheduleTransientOneShot(timeout.timer())) {
                    return;
                }
                failBeforeSubmit(e);
            } catch (Throwable e) {
                failBeforeSubmit(e);
            }
        }

        private void runDirectSignal(Timeout timeout) {
            runningTaskCount.incrementAndGet();
            executionStarted = true;
            executedCount.increment();
            recordDiagnosticMetrics(false);
            try {
                result = fn.get();
            } catch (Throwable e) {
                errorCount.increment();
                terminalError = e;
            } finally {
                executionCompleted = true;
                executionLatch.countDown();
                completeTask();
                publish();
                runningTaskCount.decrementAndGet();
            }
        }

        private boolean tryRescheduleTransientOneShot(Timer timer) {
            int maxRetries = Math.max(0, oneShotMaxTransientRetries);
            if (maxRetries <= 0 || transientRejectionRetries >= maxRetries) {
                return false;
            }
            long nowNanos = System.nanoTime();
            if (transientRejectionRetries == 0) {
                firstRejectionNanos = nowNanos;
            } else {
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNanos - firstRejectionNanos));
                if (elapsedMillis >= Math.max(1L, oneShotRetryBudgetMillis)) {
                    return false;
                }
            }
            int attempt = ++transientRejectionRetries;
            long base = Math.max(1L, oneShotRetryBaseDelayMillis);
            long maxDelay = Math.max(base, oneShotRetryMaxDelayMillis);
            long retryDelay = Math.min(maxDelay, base << Math.min(6, attempt - 1));
            transientRetryCount.increment();
            if (log.isWarnEnabled()) {
                log.warn("WheelTimer one-shot task {} transiently rejected (attempt {}/{}), retrying in {}ms",
                        this, attempt, maxRetries, retryDelay);
            }
            recordDiagnosticMetrics(false);
            try {
                if (shutdown || cancelRequested.get() || !isCurrentHolder()) {
                    return false;
                }
                this.timeout = timer.newTimeout(this, retryDelay, TimeUnit.MILLISECONDS);
                this.expiredTime = System.currentTimeMillis() + retryDelay;
                scheduledCount.increment();
                return true;
            } catch (Throwable ex) {
                failBeforeSubmit(ex);
                return true;
            }
        }

        private void rescheduleAfterRejection(Timer timer) {
            try {
                if (newTimeout(this, Math.max(TICK_DURATION, delay), timer)) {
                    return;
                }
            } catch (Throwable e) {
                failBeforeSubmit(e);
                return;
            }
            completeTask();
            publish();
        }

        private void failBeforeSubmit(Throwable e) {
            errorCount.increment();
            terminalError = e;
            completeTask();
            publish();
            recordDiagnosticMetrics(false);
            if (onFinalFailure != null && !cancelRequested.get()) {
                try {
                    onFinalFailure.accept(e);
                } catch (Throwable callbackErr) {
                    log.warn("WheelTimer final failure callback error for {}", this, callbackErr);
                }
            }
        }

        private void onExecutionFinished(boolean doContinue, Timer timer) {
            if (doContinue && !shutdown && !cancelRequested.get() && isCurrentHolder()) {
                try {
                    if (newTimeout(this, delay, timer)) {
                        return;
                    }
                } catch (Throwable e) {
                    terminalError = e;
                }
            }
            completeTask();
        }

        private boolean isCurrentHolder() {
            return id == null || holder.get(id) == this;
        }

        private void completeTask() {
            removeHolder();
            activeTasks.remove(this);
        }

        private void removeHolder() {
            if (id != null) {
                holder.remove(id, this);
            }
        }

        private void publish() {
            if (published.compareAndSet(false, true)) {
                createdLatch.countDown();
            }
        }

        @Override
        public Timer timer() {
            return timeout == null ? timer : timeout.timer();
        }

        @Override
        public TimerTask task() {
            return this;
        }

        @Override
        public boolean isExpired() {
            return timeout != null && timeout.isExpired();
        }

        @Override
        public boolean isCancelled() {
            Future<T> current = future;
            return cancelRequested.get() || (current != null && current.isCancelled());
        }

        @Override
        public boolean cancel() {
            return cancel(true);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            Future<T> currentFuture = future;
            boolean cancelled = false;
            boolean completeNow = false;
            if (mayInterruptIfRunning) {
                cancelMayInterruptIfRunning = true;
            }
            if (flags.has(TimeoutFlag.PERIOD)) {
                cancelled = !cancelRequested.getAndSet(true);
            } else {
                cancelled = false;
            }

            Timeout currentTimeout = timeout;
            if (currentFuture == null) {
                boolean timeoutCancelled = currentTimeout == null
                        || (!currentTimeout.isExpired() && currentTimeout.cancel());
                if (timeoutCancelled && (mayInterruptIfRunning || !executionStarted)) {
                    cancelRequested.set(true);
                    cancelled = true;
                    completeNow = true;
                }
            } else if ((mayInterruptIfRunning || !executionStarted) && currentFuture.cancel(mayInterruptIfRunning)) {
                cancelRequested.set(true);
                cancelled = true;
                completeNow = true;
            }

            if (currentTimeout != null) {
                currentTimeout.cancel();
            }
            if (cancelled) {
                cancelledCount.increment();
            }
            if (completeNow) {
                completeTask();
                publish();
                recordDiagnosticMetrics(false);
            } else if (cancelled) {
                recordDiagnosticMetrics(false);
            }
            return cancelled;
        }

        @Override
        public boolean isDone() {
            if (terminalError != null) {
                return true;
            }
            if (flags.has(TimeoutFlag.PERIOD)) {
                return cancelRequested.get() || shutdown;
            }
            Future<T> current = future;
            return executionCompleted || (current != null ? current.isDone() : cancelRequested.get());
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            createdLatch.await();
            try {
                return resolveGetResult(0, null);
            } catch (TimeoutException e) {
                throw new ExecutionException(e);
            }
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            long waitMillis = TimeUnit.MILLISECONDS.convert(timeout, unit);
            long deadline = System.currentTimeMillis() + waitMillis;
            if (!createdLatch.await(waitMillis, TimeUnit.MILLISECONDS)) {
                throw new TimeoutException();
            }
            long remaining = Math.max(0L, deadline - System.currentTimeMillis());
            return resolveGetResult(remaining, TimeUnit.MILLISECONDS);
        }

        private T resolveGetResult(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            if (terminalError != null && future == null) {
                throw new ExecutionException(terminalError);
            }
            if (directSignal && executionCompleted) {
                if (cancelRequested.get()) {
                    throw new CancellationException();
                }
                return result;
            }
            Future<T> current = future;
            if (current == null) {
                if (cancelRequested.get()) {
                    throw new CancellationException();
                }
                if (unit == null) {
                    throw new ExecutionException(new IllegalStateException("Timer task was not submitted"));
                }
                throw new TimeoutException();
            }
            if (current.isCancelled()) {
                throw new CancellationException();
            }
            if (unit == null) {
                executionLatch.await();
            } else if (!executionLatch.await(timeout, unit)) {
                if (current.isCancelled()) {
                    throw new CancellationException();
                }
                throw new TimeoutException();
            }
            if (terminalError != null) {
                throw new ExecutionException(terminalError);
            }
            if (cancelRequested.get() || current.isCancelled()) {
                throw new CancellationException();
            }
            if (!executionCompleted) {
                throw new TimeoutException();
            }
            return result;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            if (expiredTime == Long.MAX_VALUE) {
                return Long.MAX_VALUE;
            }
            return unit.convert(expiredTime - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed o) {
            long diff = getDelay(TimeUnit.MILLISECONDS) - o.getDelay(TimeUnit.MILLISECONDS);
            return diff == 0 ? 0 : (diff < 0 ? -1 : 1);
        }

        @Override
        public String toString() {
            String hc = id != null ? id.toString() : Integer.toHexString(hashCode());
            return "TimeTask-" + hc + "[" + flags.getValue() + "]";
        }
    }

    final class PeriodicTask implements TimerTask, TimeoutFuture<Object> {
        final Runnable command;
        final long periodMillis;
        final boolean fixedRate;
        final ExecutorService targetExecutor;
        final CountDownLatch terminalLatch = new CountDownLatch(1);
        final AtomicBoolean completed = new AtomicBoolean();
        final String traceId = ThreadPool.traceId();
        final StackTraceElement[] stackTrace = captureStackTrace();
        volatile Timeout timeout;
        volatile Future<?> future;
        volatile boolean executionStarted;
        volatile boolean executionRunning;
        volatile boolean cancelMayInterruptIfRunning;
        volatile boolean cancelled;
        volatile Throwable terminalError;
        volatile long expiredTime;
        volatile long nextFireTime;

        PeriodicTask(Runnable command, long initialDelayMillis, long periodMillis, boolean fixedRate) {
            this(command, initialDelayMillis, periodMillis, fixedRate, null);
        }

        PeriodicTask(Runnable command, long initialDelayMillis, long periodMillis, boolean fixedRate,
                ExecutorService targetExecutor) {
            this.command = command;
            this.periodMillis = periodMillis;
            this.fixedRate = fixedRate;
            this.targetExecutor = targetExecutor;
            this.nextFireTime = System.currentTimeMillis() + Math.max(0L, initialDelayMillis);
            periodicTasks.add(this);
        }

        private ExecutorService effectiveExecutor() {
            return targetExecutor != null ? targetExecutor : executor;
        }

        void schedule(long delayMillis) {
            if (shutdown) {
                signalComplete();
                return;
            }
            long safeDelay = Math.max(0L, delayMillis);
            expiredTime = System.currentTimeMillis() + safeDelay;
            timeout = timer.newTimeout(this, safeDelay, TimeUnit.MILLISECONDS);
            scheduledCount.increment();
            recordDiagnosticMetrics(false);
        }

        @Override
        public void run(Timeout timeout) {
            this.timeout = timeout;
            if (cancelled || shutdownNow) {
                signalComplete();
                return;
            }

            ExecutorService target = effectiveExecutor();
            try {
                Future<?> submitted = submitToExecutor((Callable<Void>) ThreadPool.Task.<Void>adaptWithTrace(() -> {
                    runningTaskCount.incrementAndGet();
                    executionStarted = true;
                    executionRunning = true;
                    executedCount.increment();
                    recordDiagnosticMetrics(false);
                    AsyncTrace.Scope traceScope = null;
                    try {
                        traceScope = beginTrace(traceId, stackTrace);
                        command.run();
                        scheduleNext();
                    } catch (Throwable e) {
                        errorCount.increment();
                        terminalError = e;
                        signalComplete();
                        recordDiagnosticMetrics(false);
                        throw e;
                    } finally {
                        try {
                            endTrace(traceScope);
                        } finally {
                            executionRunning = false;
                            runningTaskCount.decrementAndGet();
                        }
                    }
                    return null;
                }, traceId, RunFlag.THREAD_TRACE.flags()), target);
                future = submitted;
                if (cancelled && submitted.cancel(cancelMayInterruptIfRunning)) {
                    signalComplete();
                }
            } catch (RejectedExecutionException e) {
                rejectedCount.increment();
                if (!target.isShutdown() && !shutdown && !cancelled) {
                    if (log.isWarnEnabled()) {
                        log.warn("WheelTimer scheduled periodic task rejected by saturated executor, rescheduling next tick");
                    }
                    recordDiagnosticMetrics(false);
                    scheduleNext();
                    return;
                }
                errorCount.increment();
                terminalError = e;
                signalComplete();
                recordDiagnosticMetrics(false);
            } catch (Throwable e) {
                errorCount.increment();
                terminalError = e;
                signalComplete();
                recordDiagnosticMetrics(false);
            }
        }

        private void scheduleNext() {
            if (cancelled || shutdown) {
                signalComplete();
                return;
            }

            try {
                long now = System.currentTimeMillis();
                long delayMillis;
                if (fixedRate) {
                    nextFireTime += periodMillis;
                    delayMillis = Math.max(0L, nextFireTime - now);
                } else {
                    nextFireTime = now + periodMillis;
                    delayMillis = periodMillis;
                }
                schedule(delayMillis);
            } catch (Throwable e) {
                terminalError = e;
                signalComplete();
            }
        }

        private void signalComplete() {
            if (completed.compareAndSet(false, true)) {
                periodicTasks.remove(this);
                terminalLatch.countDown();
            }
        }

        @Override
        public Timer timer() {
            return timeout == null ? timer : timeout.timer();
        }

        @Override
        public TimerTask task() {
            return this;
        }

        @Override
        public boolean isExpired() {
            return timeout != null && timeout.isExpired();
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean cancel() {
            return cancel(true);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (cancelled || terminalError != null) {
                return false;
            }
            cancelled = true;
            if (mayInterruptIfRunning) {
                cancelMayInterruptIfRunning = true;
            }
            Timeout currentTimeout = timeout;
            boolean timeoutCancelled = false;
            if (currentTimeout != null) {
                timeoutCancelled = !currentTimeout.isExpired() && currentTimeout.cancel();
            }
            Future<?> currentFuture = future;
            boolean futureCancelled = false;
            if (currentFuture != null && (mayInterruptIfRunning || !executionRunning)) {
                futureCancelled = currentFuture.cancel(mayInterruptIfRunning);
            }
            cancelledCount.increment();
            recordDiagnosticMetrics(false);
            if (mayInterruptIfRunning || (futureCancelled && !executionRunning)
                    || (!executionRunning && (currentTimeout == null || timeoutCancelled))) {
                signalComplete();
            }
            return true;
        }

        @Override
        public boolean isDone() {
            return cancelled || terminalError != null || completed.get();
        }

        @Override
        public Object get() throws InterruptedException, ExecutionException {
            terminalLatch.await();
            return resolveTerminal();
        }

        @Override
        public Object get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            if (!terminalLatch.await(timeout, unit)) {
                throw new TimeoutException();
            }
            return resolveTerminal();
        }

        private Object resolveTerminal() throws ExecutionException {
            if (cancelled) {
                throw new CancellationException();
            }
            if (terminalError != null) {
                throw new ExecutionException(terminalError);
            }
            if (shutdown) {
                throw new CancellationException();
            }
            throw new IllegalStateException("Periodic task should not complete normally");
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(expiredTime - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed o) {
            long diff = getDelay(TimeUnit.MILLISECONDS) - o.getDelay(TimeUnit.MILLISECONDS);
            return diff == 0 ? 0 : (diff < 0 ? -1 : 1);
        }
    }

    class EmptyTimeout implements Timeout, TimerTask {
        @Override
        public Timer timer() {
            return timer;
        }

        @Override
        public TimerTask task() {
            return this;
        }

        @Override
        public boolean isExpired() {
            return true;
        }

        @Override
        public boolean isCancelled() {
            return true;
        }

        @Override
        public boolean cancel() {
            return true;
        }

        @Override
        public void run(Timeout timeout) {}
    }

    static final long TICK_DURATION = 100;
    static volatile int oneShotMaxTransientRetries = 4;
    static volatile long oneShotRetryBaseDelayMillis = 25L;
    static volatile long oneShotRetryMaxDelayMillis = 200L;
    static volatile long oneShotRetryBudgetMillis = 600L;

    public static LongUnaryOperator dailyOperator(@NonNull Func<String> timeFn) {
        return d -> {
            long delay = DateTime.now().setTimePart(timeFn.get()).getTime() - System.currentTimeMillis();
            return delay > 0 ? delay : Constants.ONE_DAY_TOTAL_SECONDS * 1000 + delay;
        };
    }

    final ExecutorService executor;
    final HashedWheelTimer timer = new HashedWheelTimer(newTimerThreadFactory(), TICK_DURATION, TimeUnit.MILLISECONDS);
    final EmptyTimeout nonTask = new EmptyTimeout();
    final Map<Object, TimeoutFuture<?>> holder = new ConcurrentHashMap<>();
    final Set<Task<?>> activeTasks = ConcurrentHashMap.newKeySet();
    final Set<PeriodicTask> periodicTasks = ConcurrentHashMap.newKeySet();
    final LongAdder scheduledCount = new LongAdder();
    final LongAdder executedCount = new LongAdder();
    final LongAdder cancelledCount = new LongAdder();
    final LongAdder errorCount = new LongAdder();
    final LongAdder rejectedCount = new LongAdder();
    final LongAdder transientRetryCount = new LongAdder();
    final AtomicInteger runningTaskCount = new AtomicInteger();
    final AtomicLong lastDiagnosticMillis = new AtomicLong();
    final AtomicBoolean timerStopStarted = new AtomicBoolean();
    volatile boolean timerStopped;
    @Getter
    volatile boolean shutdown;
    volatile boolean shutdownNow;

    private <T> Future<T> submitToExecutor(Callable<T> callable, ExecutorService target) {
        ExecutorService exec = target != null ? target : executor;
        if (exec instanceof ThreadPool) {
            return ((ThreadPool) exec).trySubmit(callable);
        }
        if (exec == Tasks.executor) {
            return Tasks.pool().trySubmit(callable);
        }
        return exec.submit(callable);
    }

    public TimeoutFuture<?> getFutureById(Object taskId) {
        return holder.get(taskId);
    }

    /**
     * Package-private internal O(1) signal on the wheel timer thread.
     * Callers MUST guarantee strictly O(1), non-blocking state updates only (never run user callbacks,
     * Future completions with synchronous user continuations, blocking I/O, locks, or thread creation).
     */
    TimeoutFuture<?> setDirectTimeout(@NonNull Action signal, long delay) {
        return setDirectTimeout(signal, delay, null, null);
    }

    TimeoutFuture<?> setDirectTimeout(@NonNull Action signal, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        Task<?> task = new Task<>(signal.toFunc(), flags, taskId, null, null, true, false, null);
        task.delay = delay;
        return setTimeout(task);
    }

    /**
     * Schedules a critical one-shot timeout dispatched with {@link RunFlag#PRIORITY} (using target pool's
     * control reserve lane when configured) and an optional {@code onFinalFailure} hook invoked if
     * bounded transient retries are exhausted or the target executor is shut down.
     */
    public TimeoutFuture<?> setPriorityTimeout(@NonNull Action fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor, Consumer<Throwable> onFinalFailure) {
        Task<?> task = new Task<>(fn.toFunc(), flags, taskId, null, targetExecutor, false, true, onFinalFailure);
        task.delay = delay;
        return setTimeout(task);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor, Consumer<Throwable> onFinalFailure) {
        Task<?> task = new Task<>(fn.toFunc(), flags, taskId, null, targetExecutor, false, false, onFinalFailure);
        task.delay = delay;
        return setTimeout(task);
    }

    public TimeoutFuture<?> setTimeout(Action fn, LongUnaryOperator nextDelay) {
        return setTimeout(fn, nextDelay, null, null, null);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, LongUnaryOperator nextDelay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return setTimeout(fn, nextDelay, taskId, flags, null);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, LongUnaryOperator nextDelay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor) {
        return setTimeout(new Task<>(fn.toFunc(), flags, taskId, nextDelay, targetExecutor, false));
    }

    public <T> TimeoutFuture<T> setTimeout(Func<T> fn, LongUnaryOperator nextDelay) {
        return setTimeout(fn, nextDelay, null, null, null);
    }

    public <T> TimeoutFuture<T> setTimeout(@NonNull Func<T> fn, LongUnaryOperator nextDelay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return setTimeout(fn, nextDelay, taskId, flags, null);
    }

    public <T> TimeoutFuture<T> setTimeout(@NonNull Func<T> fn, LongUnaryOperator nextDelay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor) {
        return setTimeout(new Task<>(fn, flags, taskId, nextDelay, targetExecutor, false));
    }

    public TimeoutFuture<?> setTimeout(Action fn, long delay) {
        return setTimeout(fn, delay, null, null, null);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, long delay, ExecutorService targetExecutor) {
        return setTimeout(fn, delay, null, null, targetExecutor);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return setTimeout(fn, delay, taskId, flags, null);
    }

    public TimeoutFuture<?> setTimeout(@NonNull Action fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor) {
        Task<?> task = new Task<>(fn.toFunc(), flags, taskId, null, targetExecutor, false);
        task.delay = delay;
        return setTimeout(task);
    }

    public <T> TimeoutFuture<T> setTimeout(Func<T> fn, long delay) {
        return setTimeout(fn, delay, null, null, null);
    }

    public <T> TimeoutFuture<T> setTimeout(@NonNull Func<T> fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags) {
        return setTimeout(fn, delay, taskId, flags, null);
    }

    public <T> TimeoutFuture<T> setTimeout(@NonNull Func<T> fn, long delay, Object taskId, FlagsEnum<TimeoutFlag> flags,
            ExecutorService targetExecutor) {
        Task<T> task = new Task<>(fn, flags, taskId, null, targetExecutor, false);
        task.delay = delay;
        return setTimeout(task);
    }

    private <T> TimeoutFuture<T> setTimeout(Task<T> task) {
        ensureRunning();
        if (task.id == null) {
            scheduleInitial(task);
            return task;
        }

        HolderRef<T> ref = new HolderRef<>();
        holder.compute(task.id, (k, current) -> {
            if (task.flags.has(TimeoutFlag.SINGLE) && isActive(current)) {
                ref.existing = (TimeoutFuture<T>) current;
                return current;
            }
            ref.replaced = current;
            return task;
        });
        if (ref.existing != null) {
            return ref.existing;
        }

        try {
            scheduleInitial(task);
        } catch (Throwable e) {
            holder.remove(task.id, task);
            activeTasks.remove(task);
            task.terminalError = e;
            task.publish();
            throw e;
        }
        if (task.flags.has(TimeoutFlag.REPLACE) && ref.replaced != null && ref.replaced != task) {
            ref.replaced.cancel();
        }
        return task;
    }

    private <T> boolean scheduleInitial(Task<T> task) {
        if (newTimeout(task, 0, timer)) {
            return true;
        }
        task.completeTask();
        if (shutdown) {
            RejectedExecutionException error = new RejectedExecutionException("WheelTimer is shutdown");
            rejectedCount.increment();
            task.terminalError = error;
            task.publish();
            recordDiagnosticMetrics(false);
            throw error;
        }
        task.cancelRequested.set(true);
        cancelledCount.increment();
        task.publish();
        recordDiagnosticMetrics(false);
        return false;
    }

    private boolean isActive(TimeoutFuture<?> future) {
        return future != null && !future.isCancelled() && !future.isDone();
    }

    private <T> boolean newTimeout(Task<T> task, long initDelay, Timer timer) {
        if (shutdown) {
            return false;
        }
        if (task.nextDelayFn != null) {
            task.delay = task.nextDelayFn.applyAsLong(initDelay);
        }
        if (task.delay == Constants.TIMEOUT_INFINITE) {
            task.timeout = nonTask;
            task.expiredTime = Long.MAX_VALUE;
            activeTasks.add(task);
            return true;
        }
        if (task.delay < 0) {
            task.timeout = nonTask;
            task.expiredTime = System.currentTimeMillis();
            return false;
        }
        task.timeout = timer.newTimeout(task, task.delay, TimeUnit.MILLISECONDS);
        task.expiredTime = System.currentTimeMillis() + task.delay;
        activeTasks.add(task);
        scheduledCount.increment();
        recordDiagnosticMetrics(false);
        return true;
    }

    private StackTraceElement[] captureStackTrace() {
        RxConfig conf = RxConfig.INSTANCE;
        if (conf.trace.slowMethodElapsedMicros <= 0) {
            return null;
        }
        int threshold = conf.threadPool.slowMethodSamplingPercent;
        if (threshold <= 0 || ThreadLocalRandom.current().nextInt(0, 100) >= threshold) {
            return null;
        }
        return new Throwable().getStackTrace();
    }

    private AsyncTrace.Scope beginTrace(String traceId, StackTraceElement[] stackTrace) {
        String current = AsyncTrace.currentTraceId();
        AsyncTrace.Scope scope;
        if (Thread.currentThread() instanceof ThreadPool.PoolWorkerThread
                && current != null && (traceId == null || traceId.equals(current))) {
            // Already attached by ThreadPool.beforeExecute — avoid double attach/restore or duplicate ID generation
            scope = AsyncTrace.Scope.NOOP;
        } else {
            scope = AsyncTrace.attachForTask(traceId, true);
        }
        ThreadPool.CTX_STACK_TRACE.set(stackTrace != null ? stackTrace : Boolean.TRUE);
        return scope;
    }

    private void endTrace(AsyncTrace.Scope scope) {
        ThreadPool.CTX_STACK_TRACE.remove();
        AsyncTrace.restore(scope);
    }

    private void ensureRunning() {
        if (shutdown) {
            rejectedCount.increment();
            recordDiagnosticMetrics(false);
            throw new RejectedExecutionException("WheelTimer is shutdown");
        }
    }

    private void recordDiagnosticMetrics(boolean force) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = lastDiagnosticMillis.get();
        if (!force && now - last < 1000L) {
            return;
        }
        if (!lastDiagnosticMillis.compareAndSet(last, now)) {
            return;
        }
        String tags = diagnosticTags();
        DiagnosticMetrics.record(now, "rx.wheel_timer.holder.count", holder.size(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.active.count", activeTasks.size(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.running.count", runningTaskCount.get(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.periodic.count", periodicTasks.size(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.pending.count", timer.pendingTimeouts(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.scheduled.count", scheduledCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.executed.count", executedCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.cancelled.count", cancelledCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.error.count", errorCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.rejected.count", rejectedCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.retry.count", transientRetryCount.sum(), tags, null);
        DiagnosticMetrics.record(now, "rx.wheel_timer.shutdown.count", shutdown ? 1D : 0D, tags, null);
    }

    private void stopTimer() {
        if (!timerStopStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            timer.stop();
            timerStopped = true;
        } catch (RuntimeException | Error e) {
            timerStopStarted.set(false);
            throw e;
        }
    }

    private String diagnosticTags() {
        return "timer=" + Integer.toHexString(System.identityHashCode(this))
                + ",executor=" + sanitizeMetricTag(executor.getClass().getName());
    }

    private static String sanitizeMetricTag(String value) {
        if (value == null || value.length() == 0) {
            return "unknown";
        }
        return value.replace(',', '_').replace('\r', ' ').replace('\n', ' ');
    }

    private void validatePeriodic(long periodMillis, String name) {
        if (periodMillis <= 0) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
    }

    static final class HolderRef<T> {
        TimeoutFuture<T> existing;
        TimeoutFuture<?> replaced;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        ensureRunning();
        return setTimeout(command::run, Math.max(0L, TimeUnit.MILLISECONDS.convert(delay, unit)));
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        ensureRunning();
        return setTimeout(callable::call, Math.max(0L, TimeUnit.MILLISECONDS.convert(delay, unit)));
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
        return scheduleAtFixedRate(command, initialDelay, period, unit, null);
    }

    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit,
            ExecutorService targetExecutor) {
        ensureRunning();
        long initialDelayMillis = Math.max(0L, TimeUnit.MILLISECONDS.convert(initialDelay, unit));
        long periodMillis = TimeUnit.MILLISECONDS.convert(period, unit);
        validatePeriodic(periodMillis, "period");

        PeriodicTask periodicTask = new PeriodicTask(command, initialDelayMillis, periodMillis, true, targetExecutor);
        periodicTask.schedule(initialDelayMillis);
        return periodicTask;
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long period, TimeUnit unit) {
        return scheduleWithFixedDelay(command, initialDelay, period, unit, null);
    }

    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long period, TimeUnit unit,
            ExecutorService targetExecutor) {
        ensureRunning();
        long initialDelayMillis = Math.max(0L, TimeUnit.MILLISECONDS.convert(initialDelay, unit));
        long periodMillis = TimeUnit.MILLISECONDS.convert(period, unit);
        validatePeriodic(periodMillis, "delay");

        PeriodicTask periodicTask = new PeriodicTask(command, initialDelayMillis, periodMillis, false, targetExecutor);
        periodicTask.schedule(initialDelayMillis);
        return periodicTask;
    }

    @Override
    public void execute(Runnable command) {
        ensureRunning();
        executor.execute(command);
        recordDiagnosticMetrics(false);
    }

    @Override
    public void shutdown() {
        shutdown = true;
        for (TimeoutFuture<?> future : holder.values()) {
            future.cancel(false);
        }
        for (Task<?> task : activeTasks) {
            task.cancel(false);
        }
        for (PeriodicTask periodicTask : periodicTasks) {
            periodicTask.cancel(false);
        }
        stopTimer();
        recordDiagnosticMetrics(true);
    }

    @Override
    public List<Runnable> shutdownNow() {
        shutdown = true;
        shutdownNow = true;
        for (TimeoutFuture<?> future : holder.values()) {
            future.cancel(true);
        }
        for (Task<?> task : activeTasks) {
            task.cancel(true);
        }
        for (PeriodicTask periodicTask : periodicTasks) {
            periodicTask.cancel(true);
        }
        holder.clear();
        activeTasks.clear();
        periodicTasks.clear();
        stopTimer();
        recordDiagnosticMetrics(true);
        return Collections.emptyList();
    }

    @Override
    public boolean isTerminated() {
        return timerStopped && (shutdownNow || (shutdown && holder.isEmpty() && activeTasks.isEmpty()
                && periodicTasks.isEmpty() && runningTaskCount.get() == 0));
    }

    @SneakyThrows
    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        long deadline = System.currentTimeMillis() + TimeUnit.MILLISECONDS.convert(timeout, unit);
        while (!isTerminated() && System.currentTimeMillis() < deadline) {
            Thread.sleep(Math.min(50L, Math.max(1L, deadline - System.currentTimeMillis())));
        }
        return isTerminated();
    }
}
