package org.rx.net.transport.core.multiplex;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.channel.socket.DuplexChannel;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Independent logical Netty {@link DuplexChannel} representing ONE reliable stream inside a
 * Scheme B {@link MultiplexTransportSession} (N6.1).
 *
 * <p>Each {@code MultiplexStreamChannel} maps 1:1 to an independent KCP instance, independent stream
 * offsets/FIN/RESET, and independent backpressure; closing or resetting this stream NEVER closes
 * sibling streams or the underlying shared {@link MultiplexTransportSession}.</p>
 */
public final class MultiplexStreamChannel extends AbstractChannel implements DuplexChannel {
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private static final int USER_WRITABILITY_INDEX = 1;
    private static final int MAX_PAUSED_INBOUND_BYTES = 256 * 1024;
    private static final long CLOSE_DRAIN_CHECK_MILLIS = 5_000L;
    private static final long CLOSE_DRAIN_STALL_MILLIS = 20_000L;
    private static final long CLOSE_DRAIN_HARD_CAP_MILLIS = 120_000L;

    private final MultiplexTransportSession session;
    private final int streamId;
    private volatile long openId;
    private final DefaultChannelConfig config;
    private volatile SocketAddress localAddress;
    private volatile SocketAddress remoteAddress;

    private volatile boolean active;
    private volatile boolean closed;
    private volatile boolean inputShutdown;
    private volatile boolean outputShutdown;
    private boolean pendingOutputShutdown;
    private boolean closingGracefully;
    private boolean pendingRemoteFinEvent;
    private boolean streamWritable = true;

    private final Deque<ByteBuf> pausedInbound = new ArrayDeque<>();
    private int pausedInboundBytes;
    private int pausedInboundChargedBytes;
    private ChannelPromise gracefulClosePromise;
    private ScheduledFuture<?> closeDrainTimer;
    private long drainStartMillis;
    private long lastDrainProgressMillis;
    private long lastDrainConfirmedOffset;

    MultiplexStreamChannel(MultiplexTransportSession session, int streamId,
                           SocketAddress localAddress, SocketAddress remoteAddress) {
        this(session, streamId, 0L, localAddress, remoteAddress);
    }

    MultiplexStreamChannel(MultiplexTransportSession session, int streamId, long openId,
                           SocketAddress localAddress, SocketAddress remoteAddress) {
        super(null);
        this.session = session;
        this.streamId = streamId;
        this.openId = openId;
        this.config = new DefaultChannelConfig(this);
        this.config.setWriteBufferWaterMark(new WriteBufferWaterMark(128 * 1024, 256 * 1024));
        this.localAddress = localAddress;
        this.remoteAddress = remoteAddress;
    }

    public MultiplexTransportSession session() {
        return session;
    }

    public int streamId() {
        return streamId;
    }

    public long openId() {
        return openId;
    }

    void updateOpenId(long newOpenId) {
        if (active) {
            throw new IllegalStateException("Cannot update openId after stream is active");
        }
        this.openId = newOpenId;
    }

    public boolean usingUdp() {
        return session != null && session.usingUdp();
    }

    public PathState pathState() {
        return session == null ? PathState.CLOSED : session.pathState();
    }

    void updateAddresses(SocketAddress local, SocketAddress remote) {
        if (local != null) {
            this.localAddress = local;
        }
        if (remote != null) {
            this.remoteAddress = remote;
        }
    }

    void markActive() {
        if (closed || active) {
            return;
        }
        active = true;
        pipeline().fireChannelActive();
        if (config.isAutoRead()) {
            read();
        }
    }

    void deliverInbound(ByteBuf data) {
        if (closed || !active) {
            data.release();
            return;
        }
        if (!config.isAutoRead() || !pausedInbound.isEmpty()) {
            int len = data.readableBytes();
            RecoveryMemoryBudget.Slice slice = session.streamMemorySlice(streamId);
            if (slice != null && (slice.tryReserve(len) || slice.tryReserveControl(len))) {
                pausedInboundChargedBytes += len;
            }
            pausedInbound.addLast(data);
            pausedInboundBytes += len;
            session.setStreamInboundPaused(streamId, true);
            return;
        }
        pipeline().fireChannelRead(data);
        pipeline().fireChannelReadComplete();
        if (!config.isAutoRead()) {
            session.setStreamInboundPaused(streamId, true);
        }
    }

    void onStreamRemoteFin() {
        if (inputShutdown || closed) {
            return;
        }
        inputShutdown = true;
        if (!pausedInbound.isEmpty()) {
            pendingRemoteFinEvent = true;
            return;
        }
        fireRemoteFinEvents();
    }

    private void fireRemoteFinEvents() {
        pendingRemoteFinEvent = false;
        if (closed || !active) {
            return;
        }
        pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        pipeline().fireUserEventTriggered(ChannelInputShutdownReadComplete.INSTANCE);
        if (!closed && (outputShutdown || pendingOutputShutdown)) {
            if (outputShutdown && isOutboundQueueEmpty() && session.isStreamOutputDrained(streamId)) {
                forceCloseNow(newPromise());
            } else {
                armCloseDrainTimerIfNeeded();
            }
        }
    }

    public static final class StreamResetException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int streamId;
        private final int reasonCode;

        StreamResetException(int streamId, int reasonCode) {
            super("Native v4 stream " + streamId + " reset: code=" + reasonCode);
            this.streamId = streamId;
            this.reasonCode = reasonCode;
            if (reasonCode != 0) {
                super.fillInStackTrace();
            }
        }

        public int streamId() {
            return streamId;
        }

        public int reasonCode() {
            return reasonCode;
        }

        public boolean isNormalClose() {
            return reasonCode == 0;
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    public static boolean isNormalStreamReset(Throwable cause) {
        return cause instanceof StreamResetException && ((StreamResetException) cause).isNormalClose();
    }

    void onStreamReset(int reasonCode) {
        onFatalError(new StreamResetException(streamId, reasonCode));
    }

    void onFatalError(Throwable cause) {
        Throwable err = cause != null ? cause : new IOException("Native v4 stream fatal error");
        if (!closed && active) {
            pipeline().fireExceptionCaught(err);
        }
        forceCloseNow(newPromise());
    }

    boolean isStreamWritableFlag() {
        return streamWritable;
    }

    boolean isClosingGracefully() {
        return closingGracefully;
    }

    private boolean isClosingOrBothShutdown() {
        return closingGracefully || (inputShutdown && outputShutdown);
    }

    void onStreamWritabilityChanged(boolean writable) {
        updateWritabilityFlag(writable);
        if (writable && active && !closed) {
            unsafe().flush();
        }
        checkCloseDrain();
    }

    void checkCloseDrain() {
        if (isClosingOrBothShutdown() && !closed && session.isStreamOutputDrained(streamId) && isOutboundQueueEmpty()) {
            ChannelPromise p = gracefulClosePromise;
            gracefulClosePromise = null;
            forceCloseNow(p != null ? p : newPromise());
        }
    }

    private boolean isOutboundQueueEmpty() {
        ChannelOutboundBuffer ob = unsafe().outboundBuffer();
        return ob == null || ob.isEmpty();
    }

    private void updateWritabilityFlag(boolean writable) {
        boolean effective = writable && !closed && !outputShutdown && !closingGracefully;
        if (effective != streamWritable) {
            streamWritable = effective;
            ChannelOutboundBuffer ob = unsafe().outboundBuffer();
            if (ob != null) {
                ob.setUserDefinedWritability(USER_WRITABILITY_INDEX, effective);
            }
        }
    }

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new StreamUnsafe();
    }

    @Override
    protected boolean isCompatible(EventLoop loop) {
        return loop != null;
    }

    @Override
    protected SocketAddress localAddress0() {
        return localAddress;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        return remoteAddress;
    }

    @Override
    protected void doBind(SocketAddress localAddress) {
        this.localAddress = localAddress;
    }

    @Override
    protected void doDisconnect() {
        doClose();
    }

    @Override
    protected void doClose() {
        if (closed) {
            return;
        }
        closed = true;
        active = false;
        inputShutdown = true;
        outputShutdown = true;
        cancelCloseDrainTimer();
        releasePausedInbound();
        ChannelPromise pending = gracefulClosePromise;
        gracefulClosePromise = null;
        session.closeStreamFromChannel(streamId);
        if (pending != null) {
            pending.trySuccess();
        }
    }

    private void forceCloseNow(ChannelPromise promise) {
        cancelCloseDrainTimer();
        closingGracefully = false;
        ((StreamUnsafe) unsafe()).closeImmediate(promise);
    }

    private void cancelCloseDrainTimer() {
        ScheduledFuture<?> t = closeDrainTimer;
        if (t != null) {
            closeDrainTimer = null;
            t.cancel(false);
        }
    }

    private void releasePausedInbound() {
        RecoveryMemoryBudget.Slice slice = session.streamMemorySlice(streamId);
        ByteBuf buf;
        while ((buf = pausedInbound.pollFirst()) != null) {
            buf.release();
        }
        if (pausedInboundChargedBytes > 0 && slice != null) {
            slice.release(pausedInboundChargedBytes);
        }
        pausedInboundBytes = 0;
        pausedInboundChargedBytes = 0;
    }

    @Override
    protected void doBeginRead() {
        if (closed || !active) {
            return;
        }
        if (!pausedInbound.isEmpty()) {
            RecoveryMemoryBudget.Slice slice = session.streamMemorySlice(streamId);
            while (!pausedInbound.isEmpty() && !closed && active) {
                ByteBuf buf = pausedInbound.pollFirst();
                int len = buf.readableBytes();
                pausedInboundBytes = Math.max(0, pausedInboundBytes - len);
                if (pausedInboundChargedBytes > 0 && slice != null) {
                    int rel = Math.min(pausedInboundChargedBytes, len);
                    pausedInboundChargedBytes -= rel;
                    slice.release(rel);
                }
                pipeline().fireChannelRead(buf);
                if (!config.isAutoRead()) {
                    break;
                }
            }
            pipeline().fireChannelReadComplete();
            if (pendingRemoteFinEvent && pausedInbound.isEmpty() && !closed && active) {
                fireRemoteFinEvents();
            }
        }
        if (!closed && active) {
            session.setStreamInboundPaused(streamId, !config.isAutoRead() || pausedInboundBytes >= MAX_PAUSED_INBOUND_BYTES);
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        if (closed) {
            while (!in.isEmpty()) {
                in.remove(new ClosedChannelException());
            }
            return;
        }
        boolean wroteAny = false;
        session.beginEventBatch();
        try {
            for (; ; ) {
                Object msg = in.current();
                if (msg == null) {
                    break;
                }
                if (!(msg instanceof ByteBuf)) {
                    in.remove(new UnsupportedOperationException("Unsupported message type: " + msg.getClass().getName()));
                    continue;
                }
                ByteBuf buf = (ByteBuf) msg;
                int readable = buf.readableBytes();
                if (readable == 0) {
                    in.remove();
                    continue;
                }
                int accepted = session.writeStream(streamId, buf);
                if (accepted > 0) {
                    wroteAny = true;
                    in.progress(accepted);
                    if (!buf.isReadable()) {
                        in.remove();
                    } else {
                        updateWritabilityFlag(false);
                        break;
                    }
                } else {
                    updateWritabilityFlag(false);
                    break;
                }
            }
            if (wroteAny) {
                session.flushStreamNow(streamId);
            }
            if ((closingGracefully || pendingOutputShutdown) && in.isEmpty() && !outputShutdown) {
                pendingOutputShutdown = false;
                outputShutdown = true;
                session.shutdownStreamOutput(streamId);
                if (inputShutdown && !closed) {
                    armCloseDrainTimerIfNeeded();
                }
            }
        } finally {
            session.endEventBatch();
        }
        updateWritabilityFlag(session.isStreamWritable(streamId));
        checkCloseDrain();
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public boolean isOpen() {
        return !closed;
    }

    @Override
    public boolean isActive() {
        return active && !closed;
    }

    @Override
    public ChannelMetadata metadata() {
        return METADATA;
    }

    @Override
    public boolean isInputShutdown() {
        return inputShutdown || closed;
    }

    @Override
    public ChannelFuture shutdownInput() {
        return shutdownInput(newPromise());
    }

    @Override
    public ChannelFuture shutdownInput(ChannelPromise promise) {
        Runnable task = () -> {
            inputShutdown = true;
            releasePausedInbound();
            promise.trySuccess();
        };
        if (eventLoop().inEventLoop()) {
            task.run();
        } else {
            eventLoop().execute(task);
        }
        return promise;
    }

    @Override
    public boolean isOutputShutdown() {
        return outputShutdown || closed;
    }

    @Override
    public ChannelFuture shutdownOutput() {
        return shutdownOutput(newPromise());
    }

    @Override
    public ChannelFuture shutdownOutput(ChannelPromise promise) {
        Runnable task = () -> {
            if (closed) {
                promise.tryFailure(new ClosedChannelException());
                return;
            }
            if (!outputShutdown && !pendingOutputShutdown) {
                pendingOutputShutdown = true;
                updateWritabilityFlag(false);
                unsafe().flush();
                if (isOutboundQueueEmpty() && !outputShutdown) {
                    pendingOutputShutdown = false;
                    outputShutdown = true;
                    session.shutdownStreamOutput(streamId);
                }
            }
            promise.trySuccess();
            if (inputShutdown && !closed) {
                if (outputShutdown && isOutboundQueueEmpty() && session.isStreamOutputDrained(streamId)) {
                    forceCloseNow(newPromise());
                } else {
                    armCloseDrainTimerIfNeeded();
                }
            }
        };
        if (eventLoop().inEventLoop()) {
            task.run();
        } else {
            eventLoop().execute(task);
        }
        return promise;
    }

    @Override
    public boolean isShutdown() {
        return isInputShutdown() && isOutputShutdown();
    }

    @Override
    public ChannelFuture shutdown() {
        return shutdown(newPromise());
    }

    @Override
    public ChannelFuture shutdown(ChannelPromise promise) {
        shutdownOutput();
        return shutdownInput(promise);
    }

    private final class StreamUnsafe extends AbstractUnsafe {
        @Override
        public void connect(SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) {
            promise.tryFailure(new UnsupportedOperationException("Use MultiplexTransportSession.openStream"));
        }

        @Override
        public void close(ChannelPromise promise) {
            boolean hasPending = !isOutboundQueueEmpty() || session.hasStreamPendingOutbound(streamId);
            if (closed || !active || !hasPending) {
                closeImmediate(promise);
                return;
            }
            if (closingGracefully) {
                if (gracefulClosePromise != null && gracefulClosePromise != promise) {
                    gracefulClosePromise.addListener(f -> promise.trySuccess());
                } else {
                    promise.trySuccess();
                }
                return;
            }
            closingGracefully = true;
            gracefulClosePromise = promise;
            updateWritabilityFlag(false);
            // Drain any Netty outbound buffer into KCP first; FIN is emitted once outboundBuffer empties.
            flush();
            if (isOutboundQueueEmpty() && !outputShutdown) {
                pendingOutputShutdown = false;
                outputShutdown = true;
                session.shutdownStreamOutput(streamId);
            }
            if (isOutboundQueueEmpty() && session.isStreamOutputDrained(streamId)) {
                gracefulClosePromise = null;
                closeImmediate(promise);
                return;
            }
            armCloseDrainTimerIfNeeded();
            checkCloseDrain();
        }

        void closeImmediate(ChannelPromise promise) {
            super.close(promise);
        }
    }

    private void armCloseDrainTimerIfNeeded() {
        if (closed || closeDrainTimer != null || !isRegistered()) {
            return;
        }
        long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        drainStartMillis = now;
        lastDrainProgressMillis = now;
        lastDrainConfirmedOffset = session.streamTxConfirmedOffset(streamId);
        long stallMs = Math.max(2_000L, Long.getLong("app.rss.adaptive.closeDrainTimeoutMillis", CLOSE_DRAIN_STALL_MILLIS));
        long checkMs = Math.min(CLOSE_DRAIN_CHECK_MILLIS, Math.max(500L, stallMs / 3L));
        closeDrainTimer = eventLoop().scheduleAtFixedRate(() -> {
            if (closed || !isClosingOrBothShutdown()) {
                cancelCloseDrainTimer();
                return;
            }
            if (isOutboundQueueEmpty() && session.isStreamOutputDrained(streamId)) {
                ChannelPromise p = gracefulClosePromise;
                gracefulClosePromise = null;
                forceCloseNow(p != null ? p : newPromise());
                return;
            }
            long t = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            long curOff = session.streamTxConfirmedOffset(streamId);
            if (curOff > lastDrainConfirmedOffset) {
                lastDrainConfirmedOffset = curOff;
                lastDrainProgressMillis = t;
            }
            if ((t - lastDrainProgressMillis) >= stallMs || (t - drainStartMillis) >= CLOSE_DRAIN_HARD_CAP_MILLIS) {
                ChannelPromise p = gracefulClosePromise;
                gracefulClosePromise = null;
                forceCloseNow(p != null ? p : newPromise());
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS);
    }
}
