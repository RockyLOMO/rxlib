package org.rx.core;

import lombok.extern.slf4j.Slf4j;
import net.bytebuddy.agent.ByteBuddyAgent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/**
 * JDK 8 transparent AsyncTrace ByteBuddy agent installer &amp; {@code -javaagent} entry point.
 * <p>
 * Supports:
 * <ul>
 *     <li>JDK 8 {@link java.util.concurrent.CompletableFuture} (all 15 internal {@code *Stage} funnel methods
 *         covering all 43 public/CompletionStage overloads, without touching {@code asyncPool} or executors).</li>
 *     <li>JDK 8 {@link java.util.concurrent.ForkJoinPool} / {@link java.util.concurrent.ForkJoinTask} /
 *         {@code parallelStream} (weak-identity task tracking without replacing task objects).</li>
 * </ul>
 * Injects {@code org.rx.core.trace.AsyncTraceBridge} into the bootstrap ClassLoader before loading any bridge
 * reference so bootstrap JDK classes and application code share a single isolated bridge without polluting
 * {@link System#getProperties()}.
 */
@Slf4j
public final class AsyncTraceAgent {
    static final byte FLAG_CF_TRACE = 4;
    static final byte FLAG_FJ_TRACE = 8;

    private static final int EXPECTED_CF_STAGE_METHODS = 15;
    private static final int EXPECTED_FJ_METHODS = 5;

    private static final String[] BRIDGE_CLASS_RESOURCES = new String[]{
            "org/rx/core/trace/AsyncTraceBridge.class",
            "org/rx/core/trace/AsyncTraceBridge$Hook.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedCallback.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedSupplier.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedRunnable.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedFunction.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedConsumer.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedBiFunction.class",
            "org/rx/core/trace/AsyncTraceBridge$TracedBiConsumer.class",
            "org/rx/core/trace/AsyncTraceBridge$StripedWeakIdentityMap.class",
            "org/rx/core/trace/AsyncTraceBridge$StripedWeakIdentityMap$Entry.class",
            "org/rx/core/trace/AsyncTraceBridge$StripedWeakIdentityMap$Stripe.class"
    };

    private static volatile Instrumentation premainInstrumentation;
    private static volatile boolean bootstrapInjected;
    private static volatile boolean cfReady;
    private static volatile boolean fjReady;
    private static volatile Throwable lastCfError;
    private static volatile Throwable lastFjError;

    private AsyncTraceAgent() {
    }

    /**
     * Optional {@code -javaagent:rxlib.jar[=cf|forkjoin|all]} startup entry point for controlled JDK 8 deployments.
     */
    public static void premain(String agentArgs, Instrumentation inst) {
        premainInstrumentation = inst;
        String mode = agentArgs == null ? "cf" : agentArgs.trim().toLowerCase();
        if ("none".equals(mode) || "off".equals(mode)) {
            return;
        }
        installCompletableFuture(inst);
        if ("forkjoin".equals(mode) || "fj".equals(mode) || "all".equals(mode)) {
            installForkJoin(inst);
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }

    public static boolean isCompletableFutureReady() {
        return cfReady;
    }

    public static boolean isForkJoinReady() {
        return fjReady;
    }

    public static Throwable lastCompletableFutureError() {
        return lastCfError;
    }

    public static Throwable lastForkJoinError() {
        return lastFjError;
    }

    public static boolean isCompletableFutureEnabled() {
        return cfReady && AsyncTraceAdvices.isCfEnabled();
    }

    public static boolean isForkJoinEnabled() {
        return fjReady && AsyncTraceAdvices.isFjEnabled();
    }

    public static void setCompletableFutureEnabled(boolean enabled) {
        if (cfReady) {
            AsyncTraceAdvices.setCfEnabled(enabled);
        }
    }

    public static void setForkJoinEnabled(boolean enabled) {
        if (fjReady) {
            AsyncTraceAdvices.setFjEnabled(enabled);
        }
    }

    static int trackedForkJoinTaskCountForTest() {
        return fjReady ? AsyncTraceAdvices.trackedForkJoinTaskCount() : 0;
    }

    /**
     * Installs JDK 8 {@link java.util.concurrent.CompletableFuture} transparent trace propagation idempotently.
     * Degrades gracefully on failure without blocking application startup; allows retry on subsequent calls.
     */
    public static boolean installCompletableFuture() {
        return installCompletableFuture(null);
    }

    public static synchronized boolean installCompletableFuture(Instrumentation explicitInst) {
        if (cfReady && (Sys.transformedFlags & FLAG_CF_TRACE) == FLAG_CF_TRACE) {
            AsyncTraceAdvices.setCfEnabled(true);
            return true;
        }
        if (!isJdk8Runtime()) {
            IllegalStateException ex = new IllegalStateException(
                    "AsyncTraceAgent currently targets JDK 8 only, detected java.specification.version="
                            + System.getProperty("java.specification.version"));
            lastCfError = ex;
            log.warn("CompletableFuture AsyncTraceAgent skipped: {}", ex.getMessage());
            return false;
        }
        try {
            Instrumentation inst = resolveInstrumentation(explicitInst);
            ensureBootstrapBridge(inst);
            AsyncTraceAdvices.bindHookAndState(true, false);

            // Force target class load before redefinition so REDEFINITION listener verifies actual transformation.
            Class.forName("java.util.concurrent.CompletableFuture", true, null);
            AsyncTraceAdvices.TransformResult res = AsyncTraceAdvices.installCompletableFutureTransformer(inst);
            if (!res.transformed || res.error != null || res.matchedMethods < EXPECTED_CF_STAGE_METHODS) {
                Throwable cause = res.error != null ? res.error
                        : new IllegalStateException("CompletableFuture transform incomplete: transformed="
                        + res.transformed + ", matchedMethods=" + res.matchedMethods
                        + " (expected " + EXPECTED_CF_STAGE_METHODS + ")");
                lastCfError = cause;
                AsyncTraceAdvices.setCfEnabled(false);
                log.warn("CompletableFuture AsyncTraceAgent degraded to native rxlib propagation: {}", cause.getMessage(), cause);
                return false;
            }
            Sys.transformedFlags |= FLAG_CF_TRACE;
            cfReady = true;
            lastCfError = null;
            log.info("CompletableFuture AsyncTraceAgent installed on JDK 8 (matchedMethods={})", res.matchedMethods);
            return true;
        } catch (Throwable e) {
            lastCfError = e;
            log.warn("CompletableFuture AsyncTraceAgent install failed, degraded to native rxlib propagation: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Installs JDK 8 {@link java.util.concurrent.ForkJoinPool}/{@link java.util.concurrent.ForkJoinTask}
     * transparent trace propagation idempotently (covers {@code parallelStream} and custom ForkJoinPools).
     */
    public static boolean installForkJoin() {
        return installForkJoin(null);
    }

    public static synchronized boolean installForkJoin(Instrumentation explicitInst) {
        if (fjReady && (Sys.transformedFlags & FLAG_FJ_TRACE) == FLAG_FJ_TRACE) {
            AsyncTraceAdvices.setFjEnabled(true);
            return true;
        }
        if (!isJdk8Runtime()) {
            IllegalStateException ex = new IllegalStateException(
                    "ForkJoin AsyncTraceAgent currently targets JDK 8 only, detected java.specification.version="
                            + System.getProperty("java.specification.version"));
            lastFjError = ex;
            log.warn("ForkJoin AsyncTraceAgent skipped: {}", ex.getMessage());
            return false;
        }
        try {
            Instrumentation inst = resolveInstrumentation(explicitInst);
            ensureBootstrapBridge(inst);
            AsyncTraceAdvices.bindHookAndState(false, true);

            Class.forName("java.util.concurrent.ForkJoinTask", true, null);
            Class.forName("java.util.concurrent.ForkJoinPool", true, null);
            AsyncTraceAdvices.TransformResult res = AsyncTraceAdvices.installForkJoinTransformer(inst);
            if (!res.transformed || res.error != null || res.matchedMethods < EXPECTED_FJ_METHODS) {
                Throwable cause = res.error != null ? res.error
                        : new IllegalStateException("ForkJoin transform incomplete: transformed="
                        + res.transformed + ", matchedMethods=" + res.matchedMethods
                        + " (expected " + EXPECTED_FJ_METHODS + ")");
                lastFjError = cause;
                AsyncTraceAdvices.setFjEnabled(false);
                log.warn("ForkJoin AsyncTraceAgent degraded: {}", cause.getMessage(), cause);
                return false;
            }
            Sys.transformedFlags |= FLAG_FJ_TRACE;
            fjReady = true;
            lastFjError = null;
            log.info("ForkJoin AsyncTraceAgent installed on JDK 8 (matchedMethods={})", res.matchedMethods);
            return true;
        } catch (Throwable e) {
            lastFjError = e;
            log.warn("ForkJoin AsyncTraceAgent install failed, degraded gracefully: {}", e.getMessage(), e);
            return false;
        }
    }

    static boolean isJdk8Runtime() {
        String spec = System.getProperty("java.specification.version", "");
        return "1.8".equals(spec) || "8".equals(spec);
    }

    private static Instrumentation resolveInstrumentation(Instrumentation explicitInst) {
        if (explicitInst != null) {
            return explicitInst;
        }
        if (premainInstrumentation != null) {
            return premainInstrumentation;
        }
        Instrumentation inst = ByteBuddyAgent.install();
        premainInstrumentation = inst;
        return inst;
    }

    private static void ensureBootstrapBridge(Instrumentation inst) throws Exception {
        if (bootstrapInjected) {
            return;
        }
        // Check if already present in bootstrap ClassLoader (e.g., placed on -Xbootclasspath)
        try {
            Class<?> existing = Class.forName("org.rx.core.trace.AsyncTraceBridge", false, null);
            if (existing.getClassLoader() == null) {
                bootstrapInjected = true;
                return;
            }
        } catch (ClassNotFoundException ignored) {
            // Expected before injection
        }

        File jarFile = buildBootstrapBridgeJar();
        inst.appendToBootstrapClassLoaderSearch(new JarFile(jarFile));

        Class<?> loaded = Class.forName("org.rx.core.trace.AsyncTraceBridge", true, null);
        if (loaded.getClassLoader() != null) {
            throw new IllegalStateException("Failed to inject AsyncTraceBridge into bootstrap ClassLoader");
        }
        bootstrapInjected = true;
    }

    private static File buildBootstrapBridgeJar() throws IOException {
        File tempJar = File.createTempFile("rxlib-async-trace-bridge-", ".jar");
        tempJar.deleteOnExit();
        ClassLoader cl = AsyncTraceAgent.class.getClassLoader();
        if (cl == null) {
            cl = ClassLoader.getSystemClassLoader();
        }
        byte[] buf = new byte[4096];
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(tempJar))) {
            for (String res : BRIDGE_CLASS_RESOURCES) {
                try (InputStream in = cl.getResourceAsStream(res)) {
                    if (in == null) {
                        throw new IOException("Missing bootstrap bridge class resource: " + res);
                    }
                    jos.putNextEntry(new JarEntry(res));
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        jos.write(buf, 0, n);
                    }
                    jos.closeEntry();
                }
            }
        }
        return tempJar;
    }
}
