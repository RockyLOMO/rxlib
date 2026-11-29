package org.rx.net.rpc;

import org.rx.net.transport.core.TransportClient;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public interface RpcTransportClientPool extends AutoCloseable {
    /**
     * Per-borrow generation-safe lease credential.
     * Callers hold this handle across the request lifecycle and call {@link #recycle()} or {@link #discard()}
     * on the exact lease they borrowed; stale duplicate calls are guaranteed no-ops and never affect newer borrows.
     */
    interface ClientLease extends AutoCloseable {
        TransportClient client();

        void recycle();

        void discard();

        @Override
        default void close() {
            recycle();
        }
    }

    /**
     * Legacy raw borrow API. Cannot prevent cross-generation ABA if the caller returns the same raw instance twice;
     * internal callers should prefer {@link #borrowLease()}.
     */
    TransportClient borrowClient();

    /**
     * Legacy raw return API.
     */
    TransportClient returnClient(TransportClient client);

    default ClientLease borrowLease() {
        final TransportClient client = borrowClient();
        final AtomicBoolean released = new AtomicBoolean();
        return new ClientLease() {
            @Override
            public TransportClient client() {
                return client;
            }

            @Override
            public void recycle() {
                if (released.compareAndSet(false, true)) {
                    returnClient(client);
                }
            }

            @Override
            public void discard() {
                if (released.compareAndSet(false, true)) {
                    if (client != null) {
                        client.close();
                    }
                    returnClient(client);
                }
            }
        };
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
