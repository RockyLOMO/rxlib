package org.rx.core.trace;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Minimal bootstrap-classloader bridge for JDK 8 {@link CompletableFuture} and {@code ForkJoinPool}/{@code ForkJoinTask}
 * trace propagation.
 * <p>
 * MUST depend strictly on JDK 8 bootstrap classes ({@code java.*}) with zero rxlib/SLF4J/ByteBuddy dependencies.
 * Injected into the bootstrap ClassLoader via {@code Instrumentation.appendToBootstrapClassLoaderSearch} before
 * first load so bootstrap JDK classes and application code share the single bootstrap instance.
 */
public final class AsyncTraceBridge {
    public interface Hook {
        String capture();

        Object attach(String traceId);

        void restore(Object scope);
    }

    /** Marker interface preventing duplicate callback wrapping or overwriting originally captured trace. */
    public interface TracedCallback {
    }

    public static volatile Hook hook;
    public static volatile boolean cfEnabled;
    public static volatile boolean fjEnabled;

    private static final Object NULL_TRACE_SENTINEL = new Object();
    private static final StripedWeakIdentityMap TASK_TRACES = new StripedWeakIdentityMap();

    private AsyncTraceBridge() {
    }

    // ===== CompletableFuture callback wrappers =====

    public static <T> Supplier<T> wrapSupplier(Supplier<T> fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedSupplier<T>(fn, h.capture(), h);
    }

    public static Runnable wrapRunnable(Runnable fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedRunnable(fn, h.capture(), h);
    }

    public static <T, R> Function<T, R> wrapFunction(Function<T, R> fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedFunction<T, R>(fn, h.capture(), h);
    }

    public static <T> Consumer<T> wrapConsumer(Consumer<T> fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedConsumer<T>(fn, h.capture(), h);
    }

    public static <T, U, R> BiFunction<T, U, R> wrapBiFunction(BiFunction<T, U, R> fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedBiFunction<T, U, R>(fn, h.capture(), h);
    }

    public static <T, U> BiConsumer<T, U> wrapBiConsumer(BiConsumer<T, U> fn) {
        if (!cfEnabled || fn == null || fn instanceof TracedCallback) {
            return fn;
        }
        Hook h = hook;
        if (h == null) {
            return fn;
        }
        return new TracedBiConsumer<T, U>(fn, h.capture(), h);
    }

    // ===== ForkJoinTask weak-identity trace tracking =====

    public static void captureTask(Object task) {
        if (!fjEnabled || task == null) {
            return;
        }
        if (cfEnabled && task instanceof CompletableFuture.AsynchronousCompletionTask) {
            // CompletableFuture stages already carry exact registration-time trace on their wrapped callbacks.
            return;
        }
        Hook h = hook;
        if (h == null) {
            return;
        }
        String tid = h.capture();
        TASK_TRACES.putIfAbsent(task, tid != null ? tid : NULL_TRACE_SENTINEL);
    }

    public static Object attachTask(Object task) {
        if (!fjEnabled || task == null) {
            return null;
        }
        // Atomically pop on doExec() entry: halves stripe lock acquisitions and ensures CountedCompleter
        // (whose exec() returns false and never marks non-root nodes isDone()) leaves zero map entries.
        Object val = TASK_TRACES.removeAndGet(task);
        if (val == null) {
            return null;
        }
        Hook h = hook;
        if (h == null) {
            return null;
        }
        String tid = val == NULL_TRACE_SENTINEL ? null : (String) val;
        return h.attach(tid);
    }

    public static void restoreTask(Object scope) {
        if (scope != null) {
            Hook h = hook;
            if (h != null) {
                h.restore(scope);
            }
        }
    }

    public static void clearTask(Object task) {
        if (task != null) {
            TASK_TRACES.remove(task);
        }
    }

    public static int trackedTaskCountForTest() {
        return TASK_TRACES.approximateSize();
    }

    // ===== Wrapper implementations (loaded in bootstrap CL alongside AsyncTraceBridge) =====

    public static final class TracedSupplier<T> implements Supplier<T>, TracedCallback {
        private final Supplier<T> delegate;
        private final String traceId;
        private final Hook hook;

        TracedSupplier(Supplier<T> delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public T get() {
            Object scope = hook.attach(traceId);
            try {
                return delegate.get();
            } finally {
                hook.restore(scope);
            }
        }
    }

    public static final class TracedRunnable implements Runnable, TracedCallback {
        private final Runnable delegate;
        private final String traceId;
        private final Hook hook;

        TracedRunnable(Runnable delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public void run() {
            Object scope = hook.attach(traceId);
            try {
                delegate.run();
            } finally {
                hook.restore(scope);
            }
        }
    }

    public static final class TracedFunction<T, R> implements Function<T, R>, TracedCallback {
        private final Function<T, R> delegate;
        private final String traceId;
        private final Hook hook;

        TracedFunction(Function<T, R> delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public R apply(T t) {
            Object scope = hook.attach(traceId);
            try {
                return delegate.apply(t);
            } finally {
                hook.restore(scope);
            }
        }
    }

    public static final class TracedConsumer<T> implements Consumer<T>, TracedCallback {
        private final Consumer<T> delegate;
        private final String traceId;
        private final Hook hook;

        TracedConsumer(Consumer<T> delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public void accept(T t) {
            Object scope = hook.attach(traceId);
            try {
                delegate.accept(t);
            } finally {
                hook.restore(scope);
            }
        }
    }

    public static final class TracedBiFunction<T, U, R> implements BiFunction<T, U, R>, TracedCallback {
        private final BiFunction<T, U, R> delegate;
        private final String traceId;
        private final Hook hook;

        TracedBiFunction(BiFunction<T, U, R> delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public R apply(T t, U u) {
            Object scope = hook.attach(traceId);
            try {
                return delegate.apply(t, u);
            } finally {
                hook.restore(scope);
            }
        }
    }

    public static final class TracedBiConsumer<T, U> implements BiConsumer<T, U>, TracedCallback {
        private final BiConsumer<T, U> delegate;
        private final String traceId;
        private final Hook hook;

        TracedBiConsumer(BiConsumer<T, U> delegate, String traceId, Hook hook) {
            this.delegate = delegate;
            this.traceId = traceId;
            this.hook = hook;
        }

        @Override
        public void accept(T t, U u) {
            Object scope = hook.attach(traceId);
            try {
                delegate.accept(t, u);
            } finally {
                hook.restore(scope);
            }
        }
    }

    // ===== Minimal 16-stripe Weak-Identity Map (zero external dependencies, zero strong task retention) =====

    static final class StripedWeakIdentityMap {
        private static final int STRIPES = 16;
        private static final int MASK = STRIPES - 1;
        private final Stripe[] stripes = new Stripe[STRIPES];

        StripedWeakIdentityMap() {
            for (int i = 0; i < STRIPES; i++) {
                stripes[i] = new Stripe();
            }
        }

        private Stripe stripeFor(int identityHash) {
            return stripes[(identityHash ^ (identityHash >>> 16)) & MASK];
        }

        void putIfAbsent(Object key, Object value) {
            int hash = System.identityHashCode(key);
            stripeFor(hash).putIfAbsent(key, hash, value);
        }

        Object get(Object key) {
            int hash = System.identityHashCode(key);
            return stripeFor(hash).get(key, hash);
        }

        void remove(Object key) {
            int hash = System.identityHashCode(key);
            stripeFor(hash).remove(key, hash);
        }

        Object removeAndGet(Object key) {
            int hash = System.identityHashCode(key);
            return stripeFor(hash).remove(key, hash);
        }

        int approximateSize() {
            int sum = 0;
            for (Stripe s : stripes) {
                sum += s.sizeAndExpunge();
            }
            return sum;
        }

        static final class Entry extends WeakReference<Object> {
            final int hash;
            Object value;
            Entry next;

            Entry(Object key, int hash, Object value, ReferenceQueue<Object> queue, Entry next) {
                super(key, queue);
                this.hash = hash;
                this.value = value;
                this.next = next;
            }
        }

        static final class Stripe {
            private final ReferenceQueue<Object> queue = new ReferenceQueue<Object>();
            private Entry[] table = new Entry[16];
            private int size;

            synchronized void putIfAbsent(Object key, int hash, Object value) {
                expungeStale();
                Entry[] tab = table;
                int idx = hash & (tab.length - 1);
                for (Entry e = tab[idx]; e != null; e = e.next) {
                    if (e.hash == hash && e.get() == key) {
                        return;
                    }
                }
                tab[idx] = new Entry(key, hash, value, queue, tab[idx]);
                if (++size >= (tab.length * 3) / 4 && tab.length < (1 << 16)) {
                    resize();
                }
            }

            synchronized Object get(Object key, int hash) {
                if (size == 0) {
                    return null;
                }
                Entry[] tab = table;
                int idx = hash & (tab.length - 1);
                for (Entry e = tab[idx]; e != null; e = e.next) {
                    if (e.hash == hash && e.get() == key) {
                        return e.value;
                    }
                }
                return null;
            }

            synchronized Object remove(Object key, int hash) {
                if (size == 0) {
                    return null;
                }
                expungeStale();
                Entry[] tab = table;
                int idx = hash & (tab.length - 1);
                Entry prev = null;
                for (Entry e = tab[idx]; e != null; e = e.next) {
                    if (e.hash == hash && e.get() == key) {
                        Object oldVal = e.value;
                        if (prev == null) {
                            tab[idx] = e.next;
                        } else {
                            prev.next = e.next;
                        }
                        e.value = null;
                        e.clear();
                        size--;
                        return oldVal;
                    }
                    prev = e;
                }
                return null;
            }

            synchronized int sizeAndExpunge() {
                expungeStale();
                return size;
            }

            private void expungeStale() {
                Entry stale;
                while ((stale = (Entry) queue.poll()) != null) {
                    Entry[] tab = table;
                    int idx = stale.hash & (tab.length - 1);
                    Entry prev = null;
                    for (Entry e = tab[idx]; e != null; e = e.next) {
                        if (e == stale) {
                            if (prev == null) {
                                tab[idx] = e.next;
                            } else {
                                prev.next = e.next;
                            }
                            e.value = null;
                            size--;
                            break;
                        }
                        prev = e;
                    }
                }
            }

            private void resize() {
                Entry[] oldTab = table;
                int newCap = oldTab.length << 1;
                Entry[] newTab = new Entry[newCap];
                int newMask = newCap - 1;
                int kept = 0;
                for (Entry head : oldTab) {
                    Entry e = head;
                    while (e != null) {
                        Entry next = e.next;
                        if (e.get() != null) {
                            int idx = e.hash & newMask;
                            e.next = newTab[idx];
                            newTab[idx] = e;
                            kept++;
                        } else {
                            e.value = null;
                        }
                        e = next;
                    }
                }
                table = newTab;
                size = kept;
            }
        }
    }
}
