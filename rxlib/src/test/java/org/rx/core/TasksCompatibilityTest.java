package org.rx.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class TasksCompatibilityTest {
    @Test
    void globalExecutorIsNonOwningAndSupportsExplicitCompletableFuture() throws Exception {
        Tasks.executor().shutdown();
        Tasks.executor().shutdownNow();
        assertFalse(Tasks.pool().isShutdown());

        String result = CompletableFuture.supplyAsync(() -> "explicit-exec", Tasks.executor())
                .get(3, TimeUnit.SECONDS);
        assertEquals("explicit-exec", result);

        CompletableFuture<Void> defaultPoolFuture = CompletableFuture.runAsync(() -> {
        });
        defaultPoolFuture.get(3, TimeUnit.SECONDS);
    }
}
