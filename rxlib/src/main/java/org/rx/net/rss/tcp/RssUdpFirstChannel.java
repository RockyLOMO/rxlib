package org.rx.net.rss.tcp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.channel.socket.DuplexChannel;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Logical Netty {@link DuplexChannel} backed by an independent UDP-first {@link RssUdpFirstSession}
 * with zero pre-built TCP sockets.
 *
 * <p>Adapts seamlessly to existing Netty/RSS pipelines ({@code SocksProxyServer}, {@code Socks5CommandRequestHandler},
 * {@code SocksTcpFrontendRelayHandler}, {@code SocksTcpBackendRelayHandler}, {@code TcpBackpressureHandler},
 * and business zlib) while keeping reliable stream state, KCP/FEC, path switching, and timers completely
 * decoupled from any native TCP socket.</p>
 */
public final class RssUdpFirstChannel extends AbstractChannel implements DuplexChannel {
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private static final int USER_WRITABILITY_INDEX = 1;
    private static final int MAX_PAUSED_INBOUND_BYTES = Math.max(16 * 1024,
            Integer.getInteger("app.rss.adaptive.maxPausedInboundBytes", 256 * 1024));

    private static final class FlushBarrier {
        final long targetOffset;
        final ChannelPromise promise;
        final long deadlineNanos;

        FlushBarrier(long targetOffset, ChannelPromise promise, long deadlineNanos) {
            this.targetOffset = targetOffset;
            this.promise = promise;
            this.deadlineNanos = deadlineNanos;
        }
    }

    private final DefaultChannelConfig config;
    private volatile SocketAddress localAddress;
    private volatile SocketAddress remoteAddress;
    private RssUdpFirstSession session;

    private volatile boolean active;
    private volatile boolean closed;
    private volatile boolean inputShutdown;
    private volatile boolean outputShutdown;
    private boolean closingGracefully;
    private boolean pendingRemoteFinEvent;
    private boolean streamWritable = true;

    private final Deque<ByteBuf> pausedInbound = new ArrayDeque<>();
    private final Deque<FlushBarrier> flushBarriers = new ArrayDeque<>();
    private int pausedInboundBytes;
    private int pausedInboundChargedBytes;
    private long appDeliveredOffset;
    private ChannelPromise gracefulClosePromise;
    private ScheduledFuture<?> closeDrainTimer;

    public RssUdpFirstChannel(SocketAddress localAddress, SocketAddress remoteAddress) {
        super(null);
        this.config = new DefaultChannelConfig(this);
        this.localAddress = localAddress;
        this.remoteAddress = remoteAddress;
    }

    public void attachSession(RssUdpFirstSession session) {
        this.session = session;
    }

    public RssUdpFirstSession session() {
        return session;
    }

    public void updateAddresses(SocketAddress local, SocketAddress remote) {
        if (local != null) {
            this.localAddress = local;
        }
        if (remote != null) {
            this.remoteAddress = remote;
        }
    }

    public void markActive() {
        if (closed || active) {
            return;
        }
        active = true;
        pipeline().fireChannelActive();
        if (config.isAutoRead()) {
            read();
        }
    }

    public boolean usingUdp() {
        return session != null && session.usingUdp();
    }

    public PathState pathState() {
        return session == null ? PathState.CLOSED : session.pathState();
    }

    public TransportPathManager pathManager() {
        return session == null ? null : session.pathManager();
    }

    public int pausedInboundBytes() {
        return pausedInboundBytes;
    }

    public long appDeliveredOffset() {
        return appDeliveredOffset;
    }

    // ---- Inbound delivery from RssUdpFirstSession (called on this channel's EventLoop) ----

    void deliverInbound(ByteBuf data) {
        if (closed || !active) {
            data.release();
            return;
        }
        if (!config.isAutoRead() || !pausedInbound.isEmpty()) {
            int len = data.readableBytes();
            RecoveryMemoryBudget.Slice slice = session != null ? session.memorySlice() : null;
            if (slice != null && (slice.tryReserve(len) || slice.tryReserveControl(len))) {
                pausedInboundChargedBytes += len;
            }
            pausedInbound.addLast(data);
            pausedInboundBytes += len;
            if (session != null) {
                session.setInboundPaused(true);
            }
            return;
        }
        appDeliveredOffset += data.readableBytes();
        pipeline().fireChannelRead(data);
        pipeline().fireChannelReadComplete();
        if (!config.isAutoRead() && session != null) {
            session.setInboundPaused(true);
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
        if (!closed && outputShutdown && session != null) {
            if (isOutboundQueueEmpty() && session.isOutputDrained()) {
                forceCloseNow(newPromise());
            } else {
                armCloseDrainTimerIfNeeded();
            }
        }
    }

    void onStreamReset(int reasonCode) {
        onFatalError(new IOException("UDP-first stream reset by peer: code=" + reasonCode));
    }

    void onFatalError(Throwable cause) {
        Throwable err = cause != null ? cause : new IOException("UDP-first transport fatal error");
        failFlushBarriers(err);
        if (!closed && active) {
            pipeline().fireExceptionCaught(err);
        }
        forceCloseNow(newPromise());
    }

    void onSessionWritabilityChanged(boolean writable) {
        updateWritabilityFlag(writable);
        if (writable && active && !closed) {
            unsafe().flush();
        }
        checkFlushBarriersAndCloseDrain();
    }

    void checkFlushBarriersAndCloseDrain() {
        if (session != null && !flushBarriers.isEmpty()) {
            long confirmed = session.txConfirmedOffset();
            while (!flushBarriers.isEmpty() && flushBarriers.peekFirst().targetOffset <= confirmed) {
                flushBarriers.pollFirst().promise.trySuccess();
            }
            long nowNanos = System.nanoTime();
            while (!flushBarriers.isEmpty() && nowNanos - flushBarriers.peekFirst().deadlineNanos >= 0L) {
                flushBarriers.pollFirst().promise.tryFailure(new ClosedChannelException());
            }
        }
        if ((closingGracefully || (inputShutdown && outputShutdown))
                && !closed && session != null && session.isOutputDrained() && isOutboundQueueEmpty()) {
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

    // ---- Netty AbstractChannel / DuplexChannel implementation ----

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new UdpFirstUnsafe();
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
        failFlushBarriers(new ClosedChannelException());
        releasePausedInbound();
        ChannelPromise pending = gracefulClosePromise;
        gracefulClosePromise = null;
        if (session != null) {
            session.closeFromChannel();
        }
        if (pending != null) {
            pending.trySuccess();
        }
    }

    private void forceCloseNow(ChannelPromise promise) {
        cancelCloseDrainTimer();
        closingGracefully = false;
        ((UdpFirstUnsafe) unsafe()).closeImmediate(promise);
    }

    private void cancelCloseDrainTimer() {
        ScheduledFuture<?> t = closeDrainTimer;
        if (t != null) {
            closeDrainTimer = null;
            t.cancel(false);
        }
    }

    @Override
    protected void doBeginRead() {
        if (closed || !active) {
            return;
        }
        if (!pausedInbound.isEmpty()) {
            while (!pausedInbound.isEmpty() && !closed && active) {
                ByteBuf buf = pausedInbound.pollFirst();
                int len = buf.readableBytes();
                pausedInboundBytes = Math.max(0, pausedInboundBytes - len);
                if (pausedInboundChargedBytes > 0 && session != null && session.memorySlice() != null) {
                    int rel = Math.min(pausedInboundChargedBytes, len);
                    pausedInboundChargedBytes -= rel;
                    session.memorySlice().release(rel);
                }
                appDeliveredOffset += len;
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
        if (session != null && !closed && active) {
            boolean shouldPause = !config.isAutoRead() || pausedInboundBytes >= MAX_PAUSED_INBOUND_BYTES;
            session.setInboundPaused(shouldPause);
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        if (closed || session == null) {
            while (!in.isEmpty()) {
                in.remove(new ClosedChannelException());
            }
            return;
        }
        boolean wroteAny = false;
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
            if (!buf.isReadable()) {
                in.remove();
                session.flushStreamNow();
                continue;
            }
            int accepted = session.writeStream(buf);
            if (accepted > 0) {
                wroteAny = true;
                if (!buf.isReadable()) {
                    in.remove();
                } else {
                    in.progress(accepted);
                    updateWritabilityFlag(false);
                    break;
                }
            } else {
                updateWritabilityFlag(false);
                break;
            }
        }
        if (wroteAny) {
            session.flushStreamNow();
        }
        if (closingGracefully && in.isEmpty() && !outputShutdown) {
            outputShutdown = true;
            session.shutdownStreamOutput();
        }
        updateWritabilityFlag(session.isWritable());
        checkFlushBarriersAndCloseDrain();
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

    // ---- DuplexChannel half-close methods ----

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
            if (!outputShutdown) {
                outputShutdown = true;
                updateWritabilityFlag(false);
                unsafe().flush();
                if (session != null) {
                    session.shutdownStreamOutput();
                }
            }
            promise.trySuccess();
            if (inputShutdown && !closed && session != null) {
                if (isOutboundQueueEmpty() && session.isOutputDrained()) {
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
        shutdownInput();
        return shutdownOutput(promise);
    }

    private void failFlushBarriers(Throwable err) {
        while (!flushBarriers.isEmpty()) {
            flushBarriers.pollFirst().promise.tryFailure(err);
        }
    }

    private void releasePausedInbound() {
        while (!pausedInbound.isEmpty()) {
            pausedInbound.pollFirst().release();
        }
        if (pausedInboundChargedBytes > 0 && session != null && session.memorySlice() != null) {
            session.memorySlice().release(pausedInboundChargedBytes);
        }
        pausedInboundChargedBytes = 0;
        pausedInboundBytes = 0;
    }

    private final class UdpFirstUnsafe extends AbstractUnsafe {
        @Override
        public void connect(SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) {
            if (localAddress != null) {
                RssUdpFirstChannel.this.localAddress = localAddress;
            }
            if (remoteAddress != null) {
                RssUdpFirstChannel.this.remoteAddress = remoteAddress;
            }
            promise.trySuccess();
        }

        @Override
        public void close(ChannelPromise promise) {
            if (closed || !active || closingGracefully || session == null || session.isClosed() || session.isDatagramOnly()) {
                closeImmediate(promise);
                return;
            }
            closingGracefully = true;
            gracefulClosePromise = promise;
            updateWritabilityFlag(false);
            flush();
            if (isOutboundQueueEmpty() && !outputShutdown) {
                outputShutdown = true;
                session.shutdownStreamOutput();
            }
            if (isOutboundQueueEmpty() && session.isOutputDrained()) {
                gracefulClosePromise = null;
                closeImmediate(promise);
                return;
            }
            armCloseDrainTimerIfNeeded();
        }

        void closeImmediate(ChannelPromise promise) {
            cancelCloseDrainTimer();
            closingGracefully = false;
            super.close(promise);
        }
    }

    private void armCloseDrainTimerIfNeeded() {
        if (closed || closeDrainTimer != null || !isRegistered()) {
            return;
        }
        long timeoutMs = Math.max(500L, Long.getLong("app.rss.adaptive.closeDrainTimeoutMillis",
                AdaptiveTcpStream.configuredDeadTimeoutMillis() + 5_000L));
        closeDrainTimer = eventLoop().schedule(() -> {
            closeDrainTimer = null;
            ChannelPromise p = gracefulClosePromise;
            gracefulClosePromise = null;
            forceCloseNow(p != null ? p : newPromise());
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }
}
