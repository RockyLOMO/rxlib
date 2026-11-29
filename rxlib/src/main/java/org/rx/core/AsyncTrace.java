package org.rx.core;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.bean.Tuple;

import java.util.ArrayDeque;
import java.util.Objects;

/**
 * Unified, lightweight asynchronous trace context propagation core shared by
 * {@link ThreadPool}, {@link WheelTimer}, and JDK 8 bytecode trace agents.
 * <ul>
 *     <li>Zero allocation when reading empty trace state (returns {@code null} without creating collections).</li>
 *     <li>Zero collection allocation for single-level traces (stores the immutable {@link String} directly).</li>
 *     <li>{@link #attach(String)} / {@link #restore(Scope)} always saves and restores the executing thread's
 *         exact previous trace stack and MDC state instead of blindly clearing it.</li>
 *     <li>Fast path returns {@link Scope#NOOP} when captured trace equals current active trace.</li>
 *     <li>Explicitly distinguishes no-trace capture ({@code null}) from traced execution so an untraced
 *         callback running on a traced thread sees {@code null} and restores the thread's trace afterward.</li>
 * </ul>
 */
@Slf4j
public final class AsyncTrace {
    public static final class Scope implements AutoCloseable {
        public static final Scope NOOP = new Scope(null, null);

        final Object prevRaw;
        final String prevTop;

        Scope(Object prevRaw, String prevTop) {
            this.prevRaw = prevRaw;
            this.prevTop = prevTop;
        }

        @Override
        public void close() {
            restore(this);
        }
    }

    /**
     * Thread-local storage for trace state:
     * <ul>
     *     <li>{@code null}: no active trace (zero allocation).</li>
     *     <li>{@link String}: depth-1 traceId (zero collection allocation, safely immutable for child threads).</li>
     *     <li>{@link ArrayDeque}: nested trace stack (elements are {@link String} or {@code Tuple<String, Integer>}).</li>
     * </ul>
     * Native child {@link Thread} instances inherit an immutable snapshot of the parent's top traceId
     * (never sharing a mutable {@link ArrayDeque}).
     */
    private static final InheritableThreadLocal<Object> CURRENT = new InheritableThreadLocal<Object>() {
        @Override
        protected Object childValue(Object parentValue) {
            String top = topOf(parentValue);
            return top == null ? null : Tuple.of(top, 0);
        }
    };

    private AsyncTrace() {
    }

    /**
     * Captures the current thread's immutable active traceId ({@code null} when none). Zero allocation.
     */
    public static String capture() {
        return topOf(CURRENT.get());
    }

    /**
     * Alias for {@link #capture()}.
     */
    public static String currentTraceId() {
        return topOf(CURRENT.get());
    }

    /**
     * Attaches {@code capturedTraceId} (which may be {@code null} to temporarily clear any active trace
     * for an untraced callback) and returns a {@link Scope} that restores the executing thread's exact
     * previous stack and MDC listener state when passed to {@link #restore(Scope)}.
     */
    public static Scope attach(String capturedTraceId) {
        Object curRaw = CURRENT.get();
        String curTop = topOf(curRaw);
        if (Objects.equals(curTop, capturedTraceId)) {
            return Scope.NOOP;
        }
        if (capturedTraceId == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(capturedTraceId);
        }
        notifyTraceChanged(capturedTraceId);
        return new Scope(curRaw, curTop);
    }

    /**
     * Attaches trace context for a framework-dispatched task ({@link ThreadPool} / {@link WheelTimer}):
     * <ul>
     *     <li>If {@code capturedTraceId} is non-empty, attaches it.</li>
     *     <li>Else if {@code generateIfMissing} is true, generates a new traceId and attaches it.</li>
     *     <li>Else attaches {@code null} (ensuring untraced task does not inherit executing thread's trace).</li>
     * </ul>
     */
    public static Scope attachForTask(String capturedTraceId, boolean generateIfMissing) {
        if (capturedTraceId != null && !capturedTraceId.isEmpty()) {
            return attach(capturedTraceId);
        }
        if (generateIfMissing) {
            return attach(ThreadPool.newTraceId());
        }
        return attach(null);
    }

    /**
     * Restores the exact trace stack and MDC listener state saved by {@link #attach(String)}.
     */
    public static void restore(Scope scope) {
        if (scope == null || scope == Scope.NOOP) {
            return;
        }
        if (scope.prevRaw == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(scope.prevRaw);
        }
        notifyTraceChanged(scope.prevTop);
    }

    /**
     * Runs {@code task} under {@code capturedTraceId} and always restores the caller's exact previous context.
     */
    public static void runWith(String capturedTraceId, Runnable task) {
        Scope scope = attach(capturedTraceId);
        try {
            task.run();
        } finally {
            restore(scope);
        }
    }

    /**
     * Clears the current thread's trace state and notifies listeners with {@code null}.
     */
    public static void clear() {
        CURRENT.remove();
        notifyTraceChanged(null);
    }

    /**
     * Clears inherited trace state silently on freshly started pool worker threads before first task execution.
     */
    static void clearWorkerStartupTrace() {
        if (CURRENT.get() != null) {
            CURRENT.remove();
        }
    }

    @SuppressWarnings("unchecked")
    public static String startTrace(String traceId, boolean requiresNew) {
        Object curRaw = CURRENT.get();
        int maxDepth = RxConfig.INSTANCE.threadPool.maxTraceDepth;
        byte f = 0;
        String activeTid;

        if (curRaw == null) {
            activeTid = traceId != null ? traceId : ThreadPool.newTraceId();
            CURRENT.set(activeTid);
            f = 1;
        } else if (curRaw instanceof String) {
            String current = (String) curRaw;
            if (traceId != null && !traceId.equals(current)) {
                if (!requiresNew) {
                    log.warn("RTrace - The traceId already mapped to {} and can not set to {}", current, traceId);
                    activeTid = current;
                } else {
                    log.info("RTrace - Trace requires new to {} with parent {}", traceId, current);
                    if (1 > maxDepth) {
                        log.warn("RTrace - Discard traceId {}", traceId);
                        activeTid = current;
                    } else {
                        ArrayDeque<Object> stack = new ArrayDeque<>(4);
                        stack.addFirst(current);
                        stack.addFirst(traceId);
                        CURRENT.set(stack);
                        activeTid = traceId;
                    }
                    f = 3;
                }
            } else {
                if (1 > maxDepth) {
                    log.warn("RTrace - Discard traceId {}", current);
                } else {
                    ArrayDeque<Object> stack = new ArrayDeque<>(4);
                    stack.addFirst(Tuple.of(current, 2));
                    CURRENT.set(stack);
                }
                activeTid = current;
                f = 2;
            }
        } else if (curRaw instanceof Tuple) {
            Tuple<String, Integer> inherited = (Tuple<String, Integer>) curRaw;
            ArrayDeque<Object> stack = new ArrayDeque<>(4);
            stack.addFirst(inherited);
            CURRENT.set(stack);
            return startTraceOnStack(stack, traceId, requiresNew, maxDepth);
        } else {
            ArrayDeque<Object> stack = (ArrayDeque<Object>) curRaw;
            return startTraceOnStack(stack, traceId, requiresNew, maxDepth);
        }

        notifyTraceChanged(activeTid);
        logStartDebug(f, CURRENT.get());
        return activeTid;
    }

    @SuppressWarnings("unchecked")
    private static String startTraceOnStack(ArrayDeque<Object> stack, String traceId, boolean requiresNew, int maxDepth) {
        Object peek = stack.peekFirst();
        Tuple<String, Integer> nestTid = null;
        String tid = peek instanceof Tuple ? (nestTid = (Tuple<String, Integer>) peek).left : (String) peek;
        byte f = 0;

        if (tid == null) {
            tid = traceId != null ? traceId : ThreadPool.newTraceId();
            stack.addFirst(tid);
            f = 1;
        } else if (traceId != null && !traceId.equals(tid)) {
            if (!requiresNew) {
                log.warn("RTrace - The traceId already mapped to {} and can not set to {}", peek, traceId);
            } else {
                log.info("RTrace - Trace requires new to {} with parent {}", traceId, peek);
                if (stack.size() > maxDepth) {
                    log.warn("RTrace - Discard traceId {}", traceId);
                } else {
                    stack.addFirst(tid = traceId);
                }
                f = 3;
            }
        } else {
            if (stack.size() > maxDepth) {
                log.warn("RTrace - Discard traceId {}", peek);
            } else {
                stack.pollFirst();
                if (nestTid == null) {
                    nestTid = Tuple.of(tid, 1);
                }
                nestTid.right++;
                stack.addFirst(nestTid);
            }
            f = 2;
        }

        notifyTraceChanged(tid);
        logStartDebug(f, stack);
        return tid;
    }

    @SuppressWarnings("unchecked")
    public static void endTrace() {
        Object curRaw = CURRENT.get();
        if (curRaw == null) {
            log.debug("RTrace - not started");
            return;
        }
        if (curRaw instanceof String) {
            CURRENT.remove();
            log.debug("RTrace - end [] -> {}", curRaw);
            notifyTraceChanged(null);
            return;
        }
        if (curRaw instanceof Tuple) {
            Tuple<String, Integer> t = (Tuple<String, Integer>) curRaw;
            if (--t.right <= 0) {
                CURRENT.remove();
                log.debug("RTrace - end [] -> {}", t);
                notifyTraceChanged(null);
            } else {
                notifyTraceChanged(t.left);
            }
            return;
        }

        ArrayDeque<Object> stack = (ArrayDeque<Object>) curRaw;
        if (stack.isEmpty()) {
            CURRENT.remove();
            log.debug("RTrace - not started");
            notifyTraceChanged(null);
            return;
        }

        boolean popped = false;
        Object peek = stack.peekFirst();
        Tuple<String, Integer> nestTid = null;
        String activeTid = peek instanceof Tuple ? (nestTid = (Tuple<String, Integer>) peek).left : (String) peek;
        if (nestTid == null || --nestTid.right <= 0) {
            stack.pollFirst();
            popped = true;
        }
        log.debug("RTrace - end {} -> {}", stack, peek);

        while (popped) {
            peek = stack.peekFirst();
            nestTid = null;
            activeTid = peek instanceof Tuple ? (nestTid = (Tuple<String, Integer>) peek).left : (String) peek;
            if (nestTid != null && nestTid.right <= 0) {
                stack.pollFirst();
            } else {
                popped = false;
            }
        }
        if (stack.isEmpty()) {
            CURRENT.remove();
            activeTid = null;
        }
        notifyTraceChanged(activeTid);
    }

    @SuppressWarnings("unchecked")
    private static String topOf(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String) {
            return (String) raw;
        }
        if (raw instanceof Tuple) {
            return ((Tuple<String, Integer>) raw).left;
        }
        ArrayDeque<Object> stack = (ArrayDeque<Object>) raw;
        Object peek = stack.peekFirst();
        if (peek == null) {
            return null;
        }
        return peek instanceof Tuple ? ((Tuple<String, Integer>) peek).left : (String) peek;
    }

    @SneakyThrows
    private static void notifyTraceChanged(String traceId) {
        if (!ThreadPool.onTraceIdChanged.isEmpty()) {
            ThreadPool.onTraceIdChanged.invoke(EventPublisher.STATIC_QUIETLY_EVENT_INSTANCE, traceId);
        }
    }

    private static void logStartDebug(byte f, Object state) {
        if (log.isDebugEnabled()) {
            switch (f) {
                case 1:
                    log.debug("RTrace - start new [{}]", state);
                    break;
                case 2:
                    log.debug("RTrace - start nest {}", state);
                    break;
                case 3:
                    log.debug("RTrace - start requires new {}", state);
                    break;
            }
        }
    }
}
