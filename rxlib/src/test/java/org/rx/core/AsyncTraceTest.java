package org.rx.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.bean.FlagsEnum;
import org.rx.util.function.TripleAction;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class AsyncTraceTest {
    private final List<ThreadPool> pools = new ArrayList<>();
    private final List<WheelTimer> timers = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<TripleAction<EventPublisher.StaticEventPublisher, String>> listeners = new ArrayList<>();

    private ThreadPool track(ThreadPool pool) {
        pools.add(pool);
        return pool;
    }

    private WheelTimer track(WheelTimer timer) {
        timers.add(timer);
        return timer;
    }

    private ExecutorService track(ExecutorService exec) {
        executors.add(exec);
        return exec;
    }

    private void addListener(TripleAction<EventPublisher.StaticEventPublisher, String> l) {
        listeners.add(l);
        ThreadPool.onTraceIdChanged.add(l);
    }

    @AfterEach
    void tearDown() {
        for (TripleAction<EventPublisher.StaticEventPublisher, String> l : listeners) {
            ThreadPool.onTraceIdChanged.remove(l);
        }
        listeners.clear();
        for (WheelTimer t : timers) {
            t.shutdownNow();
        }
        timers.clear();
        for (ThreadPool p : pools) {
            if (!p.isShutdown()) {
                p.shutdownNow();
            }
        }
        pools.clear();
        for (ExecutorService e : executors) {
            e.shutdownNow();
        }
        executors.clear();
        AsyncTrace.clear();
    }

    @Test
    void nestedStartAndEndTraceRestoreExactOuterMdcState() {
        List<String> events = Collections.synchronizedList(new ArrayList<String>());
        addListener((s, e) -> events.add(e));

        assertNull(AsyncTrace.capture());
        assertNull(AsyncTrace.currentTraceId());

        assertEquals("A", AsyncTrace.startTrace("A", false));
        assertEquals("A", AsyncTrace.currentTraceId());

        // Same-id nest
        assertEquals("A", AsyncTrace.startTrace("A", false));
        assertEquals("A", AsyncTrace.currentTraceId());

        // Requires-new nested trace B
        assertEquals("B", AsyncTrace.startTrace("B", true));
        assertEquals("B", AsyncTrace.currentTraceId());

        // Ending B MUST notify listeners with restored outer "A", NOT "B"!
        AsyncTrace.endTrace();
        assertEquals("A", AsyncTrace.currentTraceId());
        assertEquals("A", events.get(events.size() - 1));

        // Ending nested A decrements count from 2 -> 1, still "A"
        AsyncTrace.endTrace();
        assertEquals("A", AsyncTrace.currentTraceId());
        assertEquals("A", events.get(events.size() - 1));

        // Ending outer A notifies null
        AsyncTrace.endTrace();
        assertNull(AsyncTrace.currentTraceId());
        assertNull(events.get(events.size() - 1));
    }

    @Test
    void attachAndRestoreHandleFastPathNestedStackNullIsolationAndExceptions() {
        AtomicReference<String> mdc = new AtomicReference<>();
        addListener((s, e) -> mdc.set(e));

        AsyncTrace.startTrace("OUTER-1", false);
        AsyncTrace.startTrace("OUTER-2", true);
        assertEquals("OUTER-2", mdc.get());

        // Same traceId takes NOOP fast path
        AsyncTrace.Scope noop = AsyncTrace.attach("OUTER-2");
        assertSame(AsyncTrace.Scope.NOOP, noop);
        AsyncTrace.restore(noop);
        assertEquals("OUTER-2", AsyncTrace.currentTraceId());

        // Attach different trace, mutate inside, throw exception -> exact outer stack ["OUTER-2", "OUTER-1"] & MDC restored
        assertThrows(IllegalStateException.class, () -> AsyncTrace.runWith("INNER", () -> {
            assertEquals("INNER", AsyncTrace.currentTraceId());
            assertEquals("INNER", mdc.get());
            AsyncTrace.startTrace("LEAKED-NESTED", true);
            assertEquals("LEAKED-NESTED", AsyncTrace.currentTraceId());
            throw new IllegalStateException("boom");
        }));
        assertEquals("OUTER-2", AsyncTrace.currentTraceId());
        assertEquals("OUTER-2", mdc.get());

        // Attach null (untraced callback on traced thread) MUST see null and restore OUTER-2 afterward
        AsyncTrace.runWith(null, () -> {
            assertNull(AsyncTrace.currentTraceId());
            assertNull(mdc.get());
        });
        assertEquals("OUTER-2", AsyncTrace.currentTraceId());
        assertEquals("OUTER-2", mdc.get());

        // Outer stack depth remained completely intact
        AsyncTrace.endTrace();
        assertEquals("OUTER-1", AsyncTrace.currentTraceId());
        assertEquals("OUTER-1", mdc.get());
        AsyncTrace.endTrace();
        assertNull(AsyncTrace.currentTraceId());
        assertNull(mdc.get());
    }

    @Test
    void threadPoolTaskDirectRunWithTraceAndNonManagedCallRestoreOuterTraceInsteadOfClearing() throws Exception {
        AtomicReference<String> mdc = new AtomicReference<>();
        addListener((s, e) -> mdc.set(e));

        AsyncTrace.startTrace("CALLER-OUTER", false);
        assertEquals("CALLER-OUTER", mdc.get());

        // Capture a task under a different trace
        AtomicReference<ThreadPool.Task<String>> captured = new AtomicReference<>();
        AsyncTrace.runWith("TASK-TRACE", () -> {
            ThreadPool.Task<String> task = ThreadPool.Task.adapt((java.util.concurrent.Callable<String>) () -> {
                assertEquals("TASK-TRACE", AsyncTrace.currentTraceId());
                assertEquals("TASK-TRACE", mdc.get());
                return "ok";
            }, RunFlag.NONE.flags(), null);
            captured.set(task);
        });

        // Running non-poolManaged Task.call() directly on caller thread MUST restore CALLER-OUTER & MDC
        assertEquals("ok", captured.get().call());
        assertEquals("CALLER-OUTER", AsyncTrace.currentTraceId());
        assertEquals("CALLER-OUTER", mdc.get());

        // Direct Task.runWithTrace with null trace MUST isolate null during execution and restore CALLER-OUTER
        ThreadPool.Task.runWithTrace(null, () -> {
            assertNull(AsyncTrace.currentTraceId());
            assertNull(mdc.get());
        });
        assertEquals("CALLER-OUTER", AsyncTrace.currentTraceId());
        assertEquals("CALLER-OUTER", mdc.get());

        // Direct Task.callWithTrace with explicit trace MUST restore CALLER-OUTER
        String res = ThreadPool.Task.callWithTrace("INNER-CALL", () -> {
            assertEquals("INNER-CALL", AsyncTrace.currentTraceId());
            assertEquals("INNER-CALL", mdc.get());
            return "called";
        });
        assertEquals("called", res);
        assertEquals("CALLER-OUTER", AsyncTrace.currentTraceId());
        assertEquals("CALLER-OUTER", mdc.get());
    }

    @Test
    void nativeChildThreadInheritsImmutableSnapshotWithoutMutatingParent() throws Exception {
        AsyncTrace.startTrace("PARENT-1", false);
        AsyncTrace.startTrace("PARENT-2", true);

        AtomicReference<String> childInitial = new AtomicReference<>();
        AtomicReference<String> childAfterEnd = new AtomicReference<>();
        Thread child = new Thread(() -> {
            childInitial.set(AsyncTrace.currentTraceId());
            AsyncTrace.startTrace("CHILD-NEW", true);
            assertEquals("CHILD-NEW", AsyncTrace.currentTraceId());
            AsyncTrace.endTrace();
            assertEquals("PARENT-2", AsyncTrace.currentTraceId());
            AsyncTrace.endTrace();
            childAfterEnd.set(AsyncTrace.currentTraceId());
        });
        child.start();
        child.join(3000);

        assertEquals("PARENT-2", childInitial.get());
        assertNull(childAfterEnd.get());
        // Parent's nested stack MUST be completely untouched
        assertEquals("PARENT-2", AsyncTrace.currentTraceId());
        AsyncTrace.endTrace();
        assertEquals("PARENT-1", AsyncTrace.currentTraceId());
        AsyncTrace.endTrace();
        assertNull(AsyncTrace.currentTraceId());
    }

    @Test
    void newlySpawnedPoolWorkerDoesNotLeakCreatorTraceToUntracedTask() throws Exception {
        // Pre-create and warm clean submitter thread BEFORE starting CREATOR-TRACE so submitter itself has null trace
        ExecutorService submitter = track(Executors.newSingleThreadExecutor());
        assertNull(submitter.submit(AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));

        AsyncTrace.startTrace("CREATOR-TRACE", false);
        ThreadPool pool = track(ThreadPool.fixed("TRACE-ISOLATE", 1, 8));
        // Trigger worker thread creation under CREATOR-TRACE via prestartCoreThread, then submit an untraced task
        pool.prestartCoreThread();

        String observed = submitter.submit(() -> {
            assertNull(AsyncTrace.currentTraceId());
            return pool.runAsync(() -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS);
        }).get(3, TimeUnit.SECONDS);
        assertNull(observed, "untraced task on freshly created worker must never inherit pool creator trace");
    }

    @Test
    void wheelTimerPropagatesTraceAndIsolatesExternalExecutorWithoutDoubleAttach() throws Exception {
        // 1. WheelTimer on ThreadPool: propagates captured trace across periodic ticks & avoids double THREAD_TRACE gen
        ThreadPool pool = track(ThreadPool.fixed("WT-TRACE-POOL", 1, 16));
        WheelTimer poolTimer = track(new WheelTimer(pool));

        List<String> periodicObserved = Collections.synchronizedList(new ArrayList<String>());
        CountDownLatch periodicLatch = new CountDownLatch(2);
        AtomicReference<TimeoutFuture<?>> periodicRef = new AtomicReference<>();
        AsyncTrace.runWith("WT-PERIODIC", () -> periodicRef.set(poolTimer.setTimeout(() -> {
            periodicObserved.add(AsyncTrace.currentTraceId());
            periodicLatch.countDown();
            if (periodicLatch.getCount() == 0 && periodicRef.get() != null) {
                periodicRef.get().cancel();
            }
        }, 30, null, TimeoutFlag.PERIOD.flags())));
        assertTrue(periodicLatch.await(3, TimeUnit.SECONDS));
        if (periodicRef.get() != null) {
            periodicRef.get().cancel();
        }
        assertTrue(periodicObserved.size() >= 2);
        for (String tid : periodicObserved) {
            assertEquals("WT-PERIODIC", tid);
        }

        // Untraced WheelTimer task on ThreadPool generates exactly one traceId (no duplicate attach/generate)
        AtomicInteger genCount = new AtomicInteger();
        org.rx.util.function.Func<String> prevGen = ThreadPool.traceIdGenerator;
        ThreadPool.traceIdGenerator = () -> "GEN-" + genCount.incrementAndGet();
        try {
            CountDownLatch genLatch = new CountDownLatch(1);
            AtomicReference<String> genObserved = new AtomicReference<>();
            poolTimer.setTimeout(() -> {
                genObserved.set(AsyncTrace.currentTraceId());
                genLatch.countDown();
            }, 20);
            assertTrue(genLatch.await(3, TimeUnit.SECONDS));
            assertEquals("GEN-1", genObserved.get());
            assertEquals(1, genCount.get(), "WheelTimer on ThreadPool must generate traceId only once");
        } finally {
            ThreadPool.traceIdGenerator = prevGen;
        }

        // 2. WheelTimer on external ExecutorService: isolates stale thread trace and restores it afterward
        ExecutorService extExec = track(Executors.newSingleThreadExecutor());
        WheelTimer extTimer = track(new WheelTimer(extExec));

        // Intentionally leave a stale trace on the single external thread
        extExec.submit(() -> AsyncTrace.startTrace("STALE-EXT", false)).get(3, TimeUnit.SECONDS);

        // Untraced timer task MUST NOT inherit STALE-EXT (gets fresh generated trace), and thread restores STALE-EXT afterward
        CountDownLatch untracedLatch = new CountDownLatch(1);
        AtomicReference<String> untracedObserved = new AtomicReference<>();
        extTimer.setTimeout(() -> {
            untracedObserved.set(AsyncTrace.currentTraceId());
            untracedLatch.countDown();
        }, 20);
        assertTrue(untracedLatch.await(3, TimeUnit.SECONDS));
        assertNotNull(untracedObserved.get());
        assertNotEquals("STALE-EXT", untracedObserved.get());
        assertEquals("STALE-EXT", extExec.submit(AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));

        // Traced timer task MUST see WT-EXT and restore STALE-EXT afterward
        CountDownLatch tracedLatch = new CountDownLatch(1);
        AtomicReference<String> tracedObserved = new AtomicReference<>();
        AsyncTrace.runWith("WT-EXT", () -> extTimer.setTimeout(() -> {
            tracedObserved.set(AsyncTrace.currentTraceId());
            tracedLatch.countDown();
        }, 20));
        assertTrue(tracedLatch.await(3, TimeUnit.SECONDS));
        assertEquals("WT-EXT", tracedObserved.get());
        assertEquals("STALE-EXT", extExec.submit(AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));
    }
}
