package org.rx.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.rx.core.trace.AsyncTraceBridge;
import org.rx.exception.LoggingAgent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated-JVM test suite for JDK 8 transparent {@link ForkJoinPool} / {@link ForkJoinTask} / {@code parallelStream}
 * AsyncTrace ByteBuddy agent.
 * MUST be executed in its own JVM so bootstrap instrumentation does not affect non-agent unit tests.
 */
public class ForkJoinTraceAgentTest {
    private final List<ForkJoinPool> pools = new ArrayList<>();

    private ForkJoinPool track(ForkJoinPool pool) {
        pools.add(pool);
        return pool;
    }

    @BeforeAll
    static void installAgent() {
        assertTrue(AsyncTraceAgent.isJdk8Runtime(), "ForkJoinTraceAgentTest targets JDK 8");
        assertTrue(AsyncTraceAgent.installForkJoin(),
                () -> "installForkJoin failed: " + AsyncTraceAgent.lastForkJoinError());
        assertTrue(AsyncTraceAgent.isForkJoinReady());
        assertTrue(AsyncTraceAgent.isForkJoinEnabled());
        assertNull(AsyncTraceAgent.lastForkJoinError());
        assertNull(AsyncTraceBridge.class.getClassLoader(),
                "AsyncTraceBridge MUST be loaded by bootstrap ClassLoader");
        assertEquals(AsyncTraceAgent.FLAG_FJ_TRACE, Sys.transformedFlags & AsyncTraceAgent.FLAG_FJ_TRACE);
        // Must never use System.getProperties() empty-key bridge hack
        assertFalse(System.getProperties().containsKey(""));
    }

    @AfterEach
    void tearDown() {
        AsyncTraceAgent.setForkJoinEnabled(true);
        for (ForkJoinPool p : pools) {
            p.shutdownNow();
        }
        pools.clear();
        AsyncTrace.clear();
    }

    @Test
    void doesNotCollideWithLoggingAgentOrCompletableFutureFlags() {
        // Verify bit=2 (LoggingAgent), bit=4 (CF), bit=8 (ForkJoin) are strictly independent
        LoggingAgent.transform();
        assertTrue(AsyncTraceAgent.installCompletableFuture());
        assertTrue(AsyncTraceAgent.installForkJoin());
        // ForkJoinPoolWrapper legacy entry point delegates idempotently
        ForkJoinPoolWrapper.transform();

        assertEquals(AsyncTraceAgent.FLAG_CF_TRACE, Sys.transformedFlags & AsyncTraceAgent.FLAG_CF_TRACE);
        assertEquals(AsyncTraceAgent.FLAG_FJ_TRACE, Sys.transformedFlags & AsyncTraceAgent.FLAG_FJ_TRACE);
        assertTrue(AsyncTraceAgent.isCompletableFutureReady());
        assertTrue(AsyncTraceAgent.isForkJoinReady());
    }

    @Test
    void parallelStreamForEachMapCollectAndNestedParallelStreamPropagateTrace() {
        List<Integer> items = IntStream.range(0, 64).boxed().collect(Collectors.toList());
        Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        Set<String> observedTraces = ConcurrentHashMap.newKeySet();

        AsyncTrace.runWith("TRACE-PS-MAIN", () -> {
            List<String> mapped = items.parallelStream()
                    .map(i -> {
                        workerThreads.add(Thread.currentThread().getName());
                        String tid = AsyncTrace.currentTraceId();
                        observedTraces.add(String.valueOf(tid));
                        return i + ":" + tid;
                    })
                    .collect(Collectors.toList());
            assertEquals(64, mapped.size());
            for (int i = 0; i < 64; i++) {
                assertEquals(i + ":TRACE-PS-MAIN", mapped.get(i));
            }
        });

        assertEquals(Collections.singleton("TRACE-PS-MAIN"), observedTraces);

        // Nested parallelStream with requiresNew inner trace
        List<Integer> outer = IntStream.range(0, 8).boxed().collect(Collectors.toList());
        List<Integer> inner = IntStream.range(0, 16).boxed().collect(Collectors.toList());
        AtomicInteger innerMismatch = new AtomicInteger();
        AtomicInteger outerMismatch = new AtomicInteger();

        AsyncTrace.runWith("TRACE-OUTER", () -> outer.parallelStream().forEach(o -> {
            if (!"TRACE-OUTER".equals(AsyncTrace.currentTraceId())) {
                outerMismatch.incrementAndGet();
            }
            String innerTid = "TRACE-INNER-" + o;
            AsyncTrace.startTrace(innerTid, true);
            try {
                inner.parallelStream().forEach(in -> {
                    if (!innerTid.equals(AsyncTrace.currentTraceId())) {
                        innerMismatch.incrementAndGet();
                    }
                });
            } finally {
                AsyncTrace.endTrace();
            }
            if (!"TRACE-OUTER".equals(AsyncTrace.currentTraceId())) {
                outerMismatch.incrementAndGet();
            }
        }));

        assertEquals(0, outerMismatch.get());
        assertEquals(0, innerMismatch.get());
        assertEquals(0, AsyncTraceAgent.trackedForkJoinTaskCountForTest(),
                "parallelStream CountedCompleter tasks must be evicted immediately on doExec without waiting for GC");
    }

    @Test
    void customForkJoinPoolAllSubmissionApisPreserveTaskIdentityAndTrace() throws Exception {
        ForkJoinPool pool = track(new ForkJoinPool(4));

        AsyncTrace.runWith("TRACE-FJP-API", () -> {
            try {
                // 1. submit(ForkJoinTask) preserves exact task identity (==)
                RecursiveTask<String> rt = new RecursiveTask<String>() {
                    @Override
                    protected String compute() {
                        return AsyncTrace.currentTraceId();
                    }
                };
                ForkJoinTask<String> submitted = pool.submit(rt);
                assertSame(rt, submitted, "ForkJoinTask identity MUST be preserved (no adapt replacement)");
                assertEquals("TRACE-FJP-API", submitted.get(3, TimeUnit.SECONDS));

                // 2. invoke(RecursiveTask) with child fork/join
                RecursiveTask<String> tree = new RecursiveTask<String>() {
                    @Override
                    protected String compute() {
                        RecursiveTask<String> left = new RecursiveTask<String>() {
                            @Override
                            protected String compute() {
                                return "L:" + AsyncTrace.currentTraceId();
                            }
                        };
                        RecursiveTask<String> right = new RecursiveTask<String>() {
                            @Override
                            protected String compute() {
                                return "R:" + AsyncTrace.currentTraceId();
                            }
                        };
                        left.fork();
                        String rVal = right.invoke();
                        String lVal = left.join();
                        return lVal + "|" + rVal + "|P:" + AsyncTrace.currentTraceId();
                    }
                };
                assertEquals("L:TRACE-FJP-API|R:TRACE-FJP-API|P:TRACE-FJP-API", pool.invoke(tree));

                // 3. execute(Runnable), submit(Runnable), submit(Runnable, result), submit(Callable), invokeAll
                CountDownLatch execLatch = new CountDownLatch(1);
                AtomicReference<String> execSeen = new AtomicReference<>();
                pool.execute(() -> {
                    execSeen.set(AsyncTrace.currentTraceId());
                    execLatch.countDown();
                });
                assertTrue(execLatch.await(3, TimeUnit.SECONDS));
                assertEquals("TRACE-FJP-API", execSeen.get());

                AtomicReference<String> runSeen = new AtomicReference<>();
                pool.submit(() -> runSeen.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                assertEquals("TRACE-FJP-API", runSeen.get());

                AtomicReference<String> runResSeen = new AtomicReference<>();
                assertEquals("OK", pool.submit(() -> runResSeen.set(AsyncTrace.currentTraceId()), "OK").get(3, TimeUnit.SECONDS));
                assertEquals("TRACE-FJP-API", runResSeen.get());

                assertEquals("TRACE-FJP-API", pool.submit((Callable<String>) AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));

                List<Callable<String>> callables = java.util.Arrays.asList(
                        AsyncTrace::currentTraceId,
                        AsyncTrace::currentTraceId,
                        AsyncTrace::currentTraceId);
                for (Future<String> f : pool.invokeAll(callables)) {
                    assertEquals("TRACE-FJP-API", f.get(3, TimeUnit.SECONDS));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    void reinitializeCancelExceptionAndUntracedIsolationKeepMapBounded() throws Exception {
        ForkJoinPool pool = track(new ForkJoinPool(2));

        // 1. reinitialize() allows reusing the exact same ForkJoinTask under a NEW trace without stale trace
        RecursiveTask<String> reusable = new RecursiveTask<String>() {
            @Override
            protected String compute() {
                return AsyncTrace.currentTraceId();
            }
        };
        AtomicReference<String> run1 = new AtomicReference<>();
        AsyncTrace.runWith("TRACE-RUN-1", () -> run1.set(pool.invoke(reusable)));
        assertEquals("TRACE-RUN-1", run1.get());

        reusable.reinitialize();
        AtomicReference<String> run2 = new AtomicReference<>();
        AsyncTrace.runWith("TRACE-RUN-2", () -> run2.set(pool.invoke(reusable)));
        assertEquals("TRACE-RUN-2", run2.get());

        // 2. Exception task does not leak trace on worker or leak map entry
        RecursiveTask<String> failing = new RecursiveTask<String>() {
            @Override
            protected String compute() {
                assertEquals("TRACE-FAIL", AsyncTrace.currentTraceId());
                throw new IllegalStateException("boom");
            }
        };
        AsyncTrace.runWith("TRACE-FAIL", () -> assertThrows(IllegalStateException.class, () -> pool.invoke(failing)));

        // 3. Untraced tasks running concurrently with traced tasks on the same pool see null (zero cross-talk)
        List<ForkJoinTask<Boolean>> mixed = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            final String expected = (i % 2 == 0) ? null : "TRACE-MIX-" + i;
            AsyncTrace.runWith(expected, () -> mixed.add(pool.submit(() ->
                    Objects.equals(expected, AsyncTrace.currentTraceId()))));
        }
        for (int i = 0; i < mixed.size(); i++) {
            assertTrue(mixed.get(i).get(5, TimeUnit.SECONDS), "cross-talk at task #" + i);
        }

        // 4. Cancelled task before execution clears map entry immediately
        CountDownLatch blockStart = new CountDownLatch(2);
        CountDownLatch blockRelease = new CountDownLatch(1);
        List<ForkJoinTask<?>> blockers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            blockers.add(pool.submit(() -> {
                blockStart.countDown();
                try {
                    blockRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        assertTrue(blockStart.await(3, TimeUnit.SECONDS));
        AtomicReference<ForkJoinTask<String>> cancelledRef = new AtomicReference<>();
        AsyncTrace.runWith("TRACE-CANCEL", () -> cancelledRef.set(pool.submit(AsyncTrace::currentTraceId)));
        assertTrue(cancelledRef.get().cancel(false));
        blockRelease.countDown();
        for (ForkJoinTask<?> b : blockers) {
            b.get(3, TimeUnit.SECONDS);
        }

        // 5. Batch of 1000 tasks -> tracked map count MUST drop back to 0 (no leak!)
        List<ForkJoinTask<String>> batch = new ArrayList<>();
        AsyncTrace.runWith("TRACE-BATCH", () -> {
            for (int i = 0; i < 1000; i++) {
                batch.add(pool.submit(AsyncTrace::currentTraceId));
            }
        });
        for (ForkJoinTask<String> t : batch) {
            assertEquals("TRACE-BATCH", t.get(5, TimeUnit.SECONDS));
        }
        assertEquals(0, AsyncTraceAgent.trackedForkJoinTaskCountForTest(),
                "completed and cancelled ForkJoinTasks must not leak in weak-identity trace map");
    }
}
