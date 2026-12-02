package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;

/**
 * Native TCP fallback carrier abstraction for {@link TransportPathManager}.
 * Created lazily ONLY when UDP path is genuinely unavailable (never pre-built while UDP is healthy).
 */
public interface TcpPath extends AutoCloseable {
    boolean isConnected();

    /**
     * Returns whether the underlying TCP transport can accept additional outbound frames
     * without unbounded queueing (maps to Netty {@code Channel.isWritable()}).
     */
    default boolean isWritable() {
        return isConnected();
    }

    /**
     * Controls inbound read backpressure on the fallback TCP socket (e.g. {@code ChannelConfig.setAutoRead}).
     */
    default void setAutoRead(boolean autoRead) {
    }

    /**
     * Initiates asynchronous connection to the independent reachable native TCP fallback endpoint.
     * Calls {@code callback.onConnected()} or {@code callback.onFailed(cause)} on the owning EventLoop.
     */
    void connect(ConnectCallback callback);

    /**
     * Sends a framed control or business message over the native TCP fallback path.
     * Takes ownership of {@code frame}.
     */
    boolean sendTcpFrame(ByteBuf frame);

    /**
     * Closes the temporary native TCP fallback connection (e.g. after returning to {@code UDP_ACTIVE}).
     */
    void disconnect();

    @Override
    default void close() {
        disconnect();
    }

    interface ConnectCallback {
        void onConnected();

        void onFailed(Throwable cause);
    }
}
