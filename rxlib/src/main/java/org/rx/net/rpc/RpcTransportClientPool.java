package org.rx.net.rpc;

import org.rx.core.ObjectPool;
import org.rx.net.transport.core.TransportClient;

import java.util.function.Consumer;

public interface RpcTransportClientPool extends AutoCloseable {
    /**
     * Borrows a generation-safe {@link ObjectPool.Lease} for a ready {@link TransportClient}.
     * Callers hold this lease across the request lifecycle and call {@link ObjectPool.Lease#recycle()}
     * or {@link ObjectPool.Lease#discard()}; stale duplicate calls are idempotent no-ops.
     */
    ObjectPool.Lease<TransportClient> borrowLease();

    /**
     * Borrows a generation-safe lease without exceeding the monotonic {@code deadlineNanos}.
     * Custom implementations MUST override this explicitly; ignoring deadlines is forbidden.
     */
    default ObjectPool.Lease<TransportClient> borrowLeaseUntil(long deadlineNanos) {
        throw new UnsupportedOperationException("borrowLeaseUntil not implemented by " + getClass().getName());
    }

    default boolean isHealthy() {
        return true;
    }

    default void forEachClient(Consumer<TransportClient> consumer) {
    }

    @Override
    default void close() throws Exception {
    }
}
