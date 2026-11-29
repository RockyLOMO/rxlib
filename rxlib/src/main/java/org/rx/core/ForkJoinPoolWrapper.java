package org.rx.core;

import lombok.extern.slf4j.Slf4j;

/**
 * Compatibility facade for JDK 8 ForkJoinPool / ForkJoinTask / {@code parallelStream} trace propagation.
 * Delegates to {@link AsyncTraceAgent#installForkJoin()} which preserves task identity via weak-identity tracking
 * and uses the bootstrap {@code AsyncTraceBridge} without flag collision against {@code LoggingAgent}.
 */
@Slf4j
public class ForkJoinPoolWrapper {
    public static synchronized boolean transform() {
        return AsyncTraceAgent.installForkJoin();
    }
}
