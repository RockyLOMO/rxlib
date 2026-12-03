package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;

import java.net.InetSocketAddress;

/**
 * UDP carrier send abstraction for {@link TransportPathManager}.
 * Implementation takes ownership of {@code packet} and must release it (or transfer to Netty).
 */
public interface UdpPath extends AutoCloseable {
    UdpCarrierMode carrierMode();

    int wireMtu();

    /**
     * Sends an authenticated UDP datagram via the configured carrier (direct, port-hopping, or udp2raw).
     * Returns {@code true} if accepted by the local socket; deterministic local unrecoverable errors
     * should invoke {@link TransportPathManager#onDeterministicUdpUnavailable(String)}.
     */
    boolean sendUdp(ByteBuf packet);

    /**
     * Returns whether the underlying UDP carrier socket is currently active and able to accept packets.
     */
    default boolean isActive() {
        return true;
    }

    /**
     * Returns whether the underlying UDP carrier socket is currently writable.
     */
    default boolean isWritable() {
        return true;
    }

    /**
     * Flushes any buffered UDP writes if the implementation batches writes before flushing.
     */
    default void flushUdp() {
    }

    /**
     * Updates verified peer address after authenticated NAT rebinding challenge completes.
     */
    default void updateVerifiedPeer(InetSocketAddress newPeer) {
    }

    @Override
    default void close() {
    }
}
