package org.rx.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.rx.core.trace.AsyncTraceBridge;
import org.rx.util.function.TripleAction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated-JVM test suite for JDK 8 transparent {@link CompletableFuture} AsyncTrace ByteBuddy agent.
 * MUST be executed in its own JVM so bootstrap instrumentation does not affect non-agent unit tests.
 */
public class CompletableFutureTraceAgentTest {
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<TripleAction<EventPublisher.StaticEventPublisher, String>> listeners = new ArrayList<>();

    private ExecutorService track(ExecutorService exec) {
        executors.add(exec);
        return exec;
    }

    private void addListener(TripleAction<EventPublisher.StaticEventPublisher, String> l) {
        listeners.add(l);
        ThreadPool.onTraceIdChanged.add(l);
    }

    @BeforeAll
    static void installAgent() {
        assertTrue(AsyncTraceAgent.isJdk8Runtime(), "CompletableFutureTraceAgentTest targets JDK 8");
        assertTrue(AsyncTraceAgent.installCompletableFuture(),
                () -> "installCompletableFuture failed: " + AsyncTraceAgent.lastCompletableFutureError());
        assertTrue(AsyncTraceAgent.isCompletableFutureReady());
        assertTrue(AsyncTraceAgent.isCompletableFutureEnabled());
        assertNull(AsyncTraceAgent.lastCompletableFutureError());
        assertNull(AsyncTraceBridge.class.getClassLoader(),
                "AsyncTraceBridge MUST be loaded by bootstrap ClassLoader");
        assertEquals(AsyncTraceAgent.FLAG_CF_TRACE, Sys.transformedFlags & AsyncTraceAgent.FLAG_CF_TRACE);
        // Must never use System.getProperties() empty-key bridge hack
        assertFalse(System.getProperties().containsKey(""));
    }

    @AfterEach
    void tearDown() {
        AsyncTraceAgent.setCompletableFutureEnabled(true);
        for (TripleAction<EventPublisher.StaticEventPublisher, String> l : listeners) {
            ThreadPool.onTraceIdChanged.remove(l);
        }
        listeners.clear();
        for (ExecutorService e : executors) {
            e.shutdownNow();
        }
        executors.clear();
        AsyncTrace.clear();
    }

    @Test
    void idempotentInstallDoesNotHijackDefaultAsyncPoolAndPreservesNullChecks() throws Exception {
        // Idempotent re-install
        assertTrue(AsyncTraceAgent.installCompletableFuture());
        assertTrue(AsyncTraceAgent.isCompletableFutureReady());

        // Default asyncPool MUST remain JDK ForkJoinPool.commonPool (never hijacked to rxlib ThreadPool)
        String workerClass = CompletableFuture.supplyAsync(() -> Thread.currentThread().getClass().getName())
                .get(3, TimeUnit.SECONDS);
        assertFalse(workerClass.contains("ThreadPool$PoolWorkerThread"),
                "CF default async pool must NOT be replaced by rxlib ThreadPool: " + workerClass);

        // Null callback checks preserved identically to JDK 8
        CompletableFuture<String> base = CompletableFuture.completedFuture("x");
        assertThrows(NullPointerException.class, () -> CompletableFuture.supplyAsync(null));
        assertThrows(NullPointerException.class, () -> CompletableFuture.runAsync(null));
        assertThrows(NullPointerException.class, () -> base.thenApply(null));
        assertThrows(NullPointerException.class, () -> base.thenAccept(null));
        assertThrows(NullPointerException.class, () -> base.thenRun(null));
        assertThrows(NullPointerException.class, () -> base.thenCompose(null));
        assertThrows(NullPointerException.class, () -> base.thenCombine(base, null));
        assertThrows(NullPointerException.class, () -> base.thenAcceptBoth(base, null));
        assertThrows(NullPointerException.class, () -> base.runAfterBoth(base, null));
        assertThrows(NullPointerException.class, () -> base.applyToEither(base, null));
        assertThrows(NullPointerException.class, () -> base.acceptEither(base, null));
        assertThrows(NullPointerException.class, () -> base.runAfterEither(base, null));
        assertThrows(NullPointerException.class, () -> base.whenComplete(null));
        assertThrows(NullPointerException.class, () -> base.handle(null));
        assertThrows(NullPointerException.class, () -> base.exceptionally(null));
    }

    @Test
    void registrationTraceWinsOverCompleterTraceAndRestoresCompleterMdc() throws Exception {
        AtomicReference<String> mdc = new AtomicReference<>();
        addListener((s, e) -> mdc.set(e));

        CompletableFuture<String> pending = new CompletableFuture<>();
        AtomicReference<String> cbTrace = new AtomicReference<>();
        AtomicReference<String> cbMdc = new AtomicReference<>();
        AtomicReference<String> cbThread = new AtomicReference<>();

        // Register sync callback under Trace A
        CompletableFuture<String> chained = new CompletableFuture<>();
        AsyncTrace.runWith("TRACE-A", () -> {
            CompletableFuture<String> next = pending.thenApply(v -> {
                cbTrace.set(AsyncTrace.currentTraceId());
                cbMdc.set(mdc.get());
                cbThread.set(Thread.currentThread().getName());
                return v + ":" + AsyncTrace.currentTraceId();
            });
            next.whenComplete((v, e) -> {
                if (e != null) {
                    chained.completeExceptionally(e);
                } else {
                    chained.complete(v);
                }
            });
        });

        // Complete pending future under Trace B on a different thread
        ExecutorService completerExec = track(Executors.newSingleThreadExecutor(r -> new Thread(r, "completer-B")));
        AtomicReference<String> afterCompleteTrace = new AtomicReference<>();
        AtomicReference<String> afterCompleteMdc = new AtomicReference<>();
        completerExec.submit(() -> AsyncTrace.runWith("TRACE-B", () -> {
            assertEquals("TRACE-B", AsyncTrace.currentTraceId());
            assertEquals("TRACE-B", mdc.get());
            pending.complete("val");
            afterCompleteTrace.set(AsyncTrace.currentTraceId());
            afterCompleteMdc.set(mdc.get());
        })).get(3, TimeUnit.SECONDS);

        assertEquals("val:TRACE-A", chained.get(3, TimeUnit.SECONDS));
        assertEquals("TRACE-A", cbTrace.get(), "callback must observe registration trace A");
        assertEquals("TRACE-A", cbMdc.get(), "callback MDC must observe registration trace A");
        assertEquals("completer-B", cbThread.get(), "sync callback ran on completer thread");
        assertEquals("TRACE-B", afterCompleteTrace.get(), "completer thread trace B must be restored");
        assertEquals("TRACE-B", afterCompleteMdc.get(), "completer thread MDC B must be restored");
    }

    @Test
    void untracedRegistrationDoesNotInheritCompleterTrace() throws Exception {
        AtomicReference<String> mdc = new AtomicReference<>();
        addListener((s, e) -> mdc.set(e));

        CompletableFuture<String> pending = new CompletableFuture<>();
        AtomicReference<String> cbTrace = new AtomicReference<>("UNSET");
        AtomicReference<String> cbMdc = new AtomicReference<>("UNSET");

        // Registered with NO trace
        assertNull(AsyncTrace.currentTraceId());
        CompletableFuture<Void> done = pending.thenAccept(v -> {
            cbTrace.set(AsyncTrace.currentTraceId());
            cbMdc.set(mdc.get());
        });

        // Completed under TRACE-COMPLETER
        AsyncTrace.runWith("TRACE-COMPLETER", () -> {
            pending.complete("hello");
            assertEquals("TRACE-COMPLETER", AsyncTrace.currentTraceId());
            assertEquals("TRACE-COMPLETER", mdc.get());
        });

        done.get(3, TimeUnit.SECONDS);
        assertNull(cbTrace.get(), "untraced callback MUST NOT inherit completer trace");
        assertNull(cbMdc.get(), "untraced callback MDC MUST be cleared during execution");
    }

    @Test
    void alreadyCompletedFutureSyncCallbackUsesRegistrationTrace() throws Exception {
        CompletableFuture<String> completed = new CompletableFuture<>();
        AsyncTrace.runWith("TRACE-ORIGIN", () -> completed.complete("ready"));

        AtomicReference<String> seen = new AtomicReference<>();
        AsyncTrace.runWith("TRACE-REG", () -> {
            String res = completed.thenApply(v -> {
                seen.set(AsyncTrace.currentTraceId());
                return v + "-" + AsyncTrace.currentTraceId();
            }).join();
            assertEquals("ready-TRACE-REG", res);
            assertEquals("TRACE-REG", AsyncTrace.currentTraceId());
        });
        assertEquals("TRACE-REG", seen.get());
    }

    @Test
    void allJdk8CompletableFutureOverloadsPropagateTrace() throws Exception {
        ExecutorService customExec = track(Executors.newFixedThreadPool(2));
        final String T = "TRACE-ALL-43";

        AsyncTrace.runWith(T, () -> {
            try {
                // 1. supplyAsync / runAsync (default & custom executor)
                assertEquals(T, CompletableFuture.supplyAsync(AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));
                assertEquals(T, CompletableFuture.supplyAsync(AsyncTrace::currentTraceId, customExec).get(3, TimeUnit.SECONDS));

                AtomicReference<String> run1 = new AtomicReference<>();
                CompletableFuture.runAsync(() -> run1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                assertEquals(T, run1.get());

                AtomicReference<String> run2 = new AtomicReference<>();
                CompletableFuture.runAsync(() -> run2.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, run2.get());

                // 2. thenApply / thenApplyAsync (sync, default async, custom exec)
                CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> "v");
                assertEquals(T, f.thenApply(x -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.thenApplyAsync(x -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.thenApplyAsync(x -> AsyncTrace.currentTraceId(), customExec).get(3, TimeUnit.SECONDS));

                // 3. thenAccept / thenAcceptAsync
                AtomicReference<String> a1 = new AtomicReference<>(), a2 = new AtomicReference<>(), a3 = new AtomicReference<>();
                f.thenAccept(x -> a1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenAcceptAsync(x -> a2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenAcceptAsync(x -> a3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, a1.get());
                assertEquals(T, a2.get());
                assertEquals(T, a3.get());

                // 4. thenRun / thenRunAsync
                AtomicReference<String> r1 = new AtomicReference<>(), r2 = new AtomicReference<>(), r3 = new AtomicReference<>();
                f.thenRun(() -> r1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenRunAsync(() -> r2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenRunAsync(() -> r3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, r1.get());
                assertEquals(T, r2.get());
                assertEquals(T, r3.get());

                // 5. thenCompose / thenComposeAsync (outer & nested future!)
                assertEquals(T + "|" + T, f.thenCompose(x -> {
                    String t1 = AsyncTrace.currentTraceId();
                    return CompletableFuture.supplyAsync(() -> t1 + "|" + AsyncTrace.currentTraceId(), customExec);
                }).get(3, TimeUnit.SECONDS));
                assertEquals(T + "|" + T, f.thenComposeAsync(x -> {
                    String t1 = AsyncTrace.currentTraceId();
                    return CompletableFuture.supplyAsync(() -> t1 + "|" + AsyncTrace.currentTraceId());
                }).get(3, TimeUnit.SECONDS));
                assertEquals(T + "|" + T, f.thenComposeAsync(x -> {
                    String t1 = AsyncTrace.currentTraceId();
                    return CompletableFuture.supplyAsync(() -> t1 + "|" + AsyncTrace.currentTraceId(), customExec);
                }, customExec).get(3, TimeUnit.SECONDS));

                // 6. thenCombine / thenAcceptBoth / runAfterBoth (sync, async, exec)
                CompletableFuture<String> g = CompletableFuture.supplyAsync(() -> "w", customExec);
                assertEquals(T, f.thenCombine(g, (x, y) -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.thenCombineAsync(g, (x, y) -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.thenCombineAsync(g, (x, y) -> AsyncTrace.currentTraceId(), customExec).get(3, TimeUnit.SECONDS));

                AtomicReference<String> b1 = new AtomicReference<>(), b2 = new AtomicReference<>(), b3 = new AtomicReference<>();
                f.thenAcceptBoth(g, (x, y) -> b1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenAcceptBothAsync(g, (x, y) -> b2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.thenAcceptBothAsync(g, (x, y) -> b3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, b1.get());
                assertEquals(T, b2.get());
                assertEquals(T, b3.get());

                AtomicReference<String> rb1 = new AtomicReference<>(), rb2 = new AtomicReference<>(), rb3 = new AtomicReference<>();
                f.runAfterBoth(g, () -> rb1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.runAfterBothAsync(g, () -> rb2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.runAfterBothAsync(g, () -> rb3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, rb1.get());
                assertEquals(T, rb2.get());
                assertEquals(T, rb3.get());

                // 7. applyToEither / acceptEither / runAfterEither (sync, async, exec)
                assertEquals(T, f.applyToEither(g, x -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.applyToEitherAsync(g, x -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.applyToEitherAsync(g, x -> AsyncTrace.currentTraceId(), customExec).get(3, TimeUnit.SECONDS));

                AtomicReference<String> e1 = new AtomicReference<>(), e2 = new AtomicReference<>(), e3 = new AtomicReference<>();
                f.acceptEither(g, x -> e1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.acceptEitherAsync(g, x -> e2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.acceptEitherAsync(g, x -> e3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, e1.get());
                assertEquals(T, e2.get());
                assertEquals(T, e3.get());

                AtomicReference<String> re1 = new AtomicReference<>(), re2 = new AtomicReference<>(), re3 = new AtomicReference<>();
                f.runAfterEither(g, () -> re1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.runAfterEitherAsync(g, () -> re2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.runAfterEitherAsync(g, () -> re3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, re1.get());
                assertEquals(T, re2.get());
                assertEquals(T, re3.get());

                // 8. whenComplete / handle / exceptionally
                AtomicReference<String> wc1 = new AtomicReference<>(), wc2 = new AtomicReference<>(), wc3 = new AtomicReference<>();
                f.whenComplete((v, ex) -> wc1.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.whenCompleteAsync((v, ex) -> wc2.set(AsyncTrace.currentTraceId())).get(3, TimeUnit.SECONDS);
                f.whenCompleteAsync((v, ex) -> wc3.set(AsyncTrace.currentTraceId()), customExec).get(3, TimeUnit.SECONDS);
                assertEquals(T, wc1.get());
                assertEquals(T, wc2.get());
                assertEquals(T, wc3.get());

                assertEquals(T, f.handle((v, ex) -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.handleAsync((v, ex) -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));
                assertEquals(T, f.handleAsync((v, ex) -> AsyncTrace.currentTraceId(), customExec).get(3, TimeUnit.SECONDS));

                CompletableFuture<String> failing = CompletableFuture.supplyAsync(() -> {
                    throw new IllegalStateException("fail");
                }, customExec);
                assertEquals(T, failing.exceptionally(ex -> AsyncTrace.currentTraceId()).get(3, TimeUnit.SECONDS));

                // 9. Cancellation path notifies whenComplete & handle with registration trace
                CompletableFuture<String> cancellable = new CompletableFuture<>();
                AtomicReference<String> cancelWc = new AtomicReference<>();
                CompletableFuture<String> cancelHandle = cancellable
                        .whenComplete((v, ex) -> cancelWc.set(AsyncTrace.currentTraceId()))
                        .handle((v, ex) -> {
                            boolean isCancel = ex instanceof CancellationException
                                    || (ex instanceof CompletionException && ex.getCause() instanceof CancellationException);
                            return (isCancel ? "C:" : "X:") + AsyncTrace.currentTraceId();
                        });
                // Cancel from a DIFFERENT trace!
                AsyncTrace.runWith("TRACE-CANCELLER", () -> cancellable.cancel(true));
                assertEquals("C:" + T, cancelHandle.get(3, TimeUnit.SECONDS));
                assertEquals(T, cancelWc.get());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    void disableSwitchBypassesPropagationCleanlyAndReEnableRestores() throws Exception {
        ExecutorService exec = track(Executors.newSingleThreadExecutor());
        // Pre-warm worker thread BEFORE starting TRACE-DISABLED so InheritableThreadLocal does not seed it
        assertNull(exec.submit(AsyncTrace::currentTraceId).get(3, TimeUnit.SECONDS));
        AsyncTraceAgent.setCompletableFutureEnabled(false);
        assertFalse(AsyncTraceAgent.isCompletableFutureEnabled());

        AtomicReference<String> disabledSeen = new AtomicReference<>("UNSET");
        AsyncTrace.runWith("TRACE-DISABLED", () -> {
            try {
                CompletableFuture.runAsync(() -> disabledSeen.set(AsyncTrace.currentTraceId()), exec)
                        .get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertNull(disabledSeen.get(), "when disabled, CF callbacks must not capture/propagate trace");

        AsyncTraceAgent.setCompletableFutureEnabled(true);
        assertTrue(AsyncTraceAgent.isCompletableFutureEnabled());
        AtomicReference<String> enabledSeen = new AtomicReference<>();
        AsyncTrace.runWith("TRACE-REENABLED", () -> {
            try {
                CompletableFuture.runAsync(() -> enabledSeen.set(AsyncTrace.currentTraceId()), exec)
                        .get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertEquals("TRACE-REENABLED", enabledSeen.get());
    }

    @Test
    void concurrentMultiChainThreadReuseHasZeroCrossTalk() throws Exception {
        // Tiny 2-thread shared pool forces heavy thread reuse across 64 concurrent chains
        ExecutorService sharedExec = track(Executors.newFixedThreadPool(2));
        ExecutorService callers = track(Executors.newFixedThreadPool(8));
        int chainCount = 64;
        List<Future<Boolean>> results = new ArrayList<>();

        for (int i = 0; i < chainCount; i++) {
            final String expected = (i % 5 == 0) ? null : "CHAIN-" + i;
            results.add(callers.submit(() -> {
                AtomicReference<CompletableFuture<Boolean>> ref = new AtomicReference<>();
                AsyncTrace.runWith(expected, () -> {
                    CompletableFuture<Boolean> cf = CompletableFuture.supplyAsync(() ->
                                    java.util.Objects.equals(expected, AsyncTrace.currentTraceId()), sharedExec)
                            .thenApplyAsync(ok -> ok && java.util.Objects.equals(expected, AsyncTrace.currentTraceId()), sharedExec)
                            .thenComposeAsync(ok -> CompletableFuture.supplyAsync(() ->
                                    ok && java.util.Objects.equals(expected, AsyncTrace.currentTraceId())), sharedExec)
                            .handleAsync((ok, ex) -> ex == null && Boolean.TRUE.equals(ok)
                                    && java.util.Objects.equals(expected, AsyncTrace.currentTraceId()), sharedExec);
                    ref.set(cf);
                });
                return ref.get().get(10, TimeUnit.SECONDS);
            }));
        }

        for (int i = 0; i < chainCount; i++) {
            assertTrue(results.get(i).get(10, TimeUnit.SECONDS), "trace mismatch on chain #" + i);
        }
    }
}
