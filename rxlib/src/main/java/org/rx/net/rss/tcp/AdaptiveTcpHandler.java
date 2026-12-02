package org.rx.net.rss.tcp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Below the RSS transport codecs: carries enhanced TCP business streams UDP-first via KCP + FEC
 * with strictly mutually exclusive TCP fallback on sustained dead UDP (§4, §5).
 */
public final class AdaptiveTcpHandler extends ChannelDuplexHandler {
    private static final int USER_WRITABILITY_INDEX = 1;
    private static final int MAX_PENDING_WRITE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAUSED_INBOUND_BYTES = Math.max(16 * 1024,
            Integer.getInteger("app.rss.adaptive.maxPausedInboundBytes", 256 * 1024));
    private static final long UDP_REBUILD_INITIAL_BACKOFF_MILLIS = 5_000L;
    private static final long UDP_REBUILD_MAX_BACKOFF_MILLIS = 30_000L;

    private static long closeDrainTimeoutMillis() {
        long def = AdaptiveTcpStream.configuredDeadTimeoutMillis() + 5_000L;
        return Math.max(500L, Long.getLong("app.rss.adaptive.closeDrainTimeoutMillis", def));
    }

    private static long flushBarrierTimeoutMillis() {
        long def = AdaptiveTcpStream.configuredDeadTimeoutMillis() + 5_000L;
        return Math.max(500L, Long.getLong("app.rss.adaptive.flushBarrierTimeoutMillis", def));
    }

    private static final class PendingWrite {
        final ByteBuf buf;
        final ChannelPromise promise;

        PendingWrite(ByteBuf buf, ChannelPromise promise) {
            this.buf = buf;
            this.promise = promise;
        }
    }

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

    private final long id;
    private final byte[] key;
    private final boolean server;
    private AdaptiveUdpPort port;
    private final int primaryPort, aliasPort;
    private final int profile, udpFrameLimit;
    private final boolean udpHop;
    private final boolean udp2raw;
    private final InetSocketAddress udpTarget;
    private final Consumer<Boolean> udpHealthListener;
    private final boolean deferredUdp;

    private AdaptiveTcpStream stream;
    private ChannelHandlerContext ctx;
    private ScheduledFuture<?> timer;
    private ScheduledFuture<?> closeDrainTimer;
    private ScheduledFuture<?> udpRebuildTimer;
    private long udpRebuildBackoffMillis = UDP_REBUILD_INITIAL_BACKOFF_MILLIS;
    private ChannelPromise closePromise;
    private boolean closing;
    private boolean localFinSent;
    private boolean remoteFinReceived;
    private boolean pendingRemoteFinEvent;
    private boolean udpReady;
    private boolean ownsPort;
    private boolean streamWritability = true;
    private boolean diagnosticsRecorded;

    private final Deque<PendingWrite> pendingWrites = new ArrayDeque<>();
    private final Deque<FlushBarrier> flushBarriers = new ArrayDeque<>();
    private int pendingWriteBytes;
    private final Deque<ByteBuf> pausedInbound = new ArrayDeque<>();
    private int pausedInboundBytes;
    private int pausedInboundChargedBytes;
    private long appDeliveredOffset;
    private long budgetRejectedWrites;

    // On the TCP EventLoop. UDP TX counts frames handed to the port, RX counts its authenticated deliveries.
    private long tcpTxBytes, tcpRxBytes, udpTxBytes, udpRxBytes;
    private long tcpTxFrames, tcpRxFrames, udpTxFrames, udpRxFrames;

    public static void install(Channel tcp, long id, byte[] key, AdaptiveUdpPort port, int primary, int alias, int profile) {
        install(tcp, id, key, port, primary, alias, profile, primary != alias, false, null, 0, null);
    }

    public static void install(Channel tcp, long id, byte[] key, AdaptiveUdpPort port, int primary, int alias, int profile,
                               boolean udpHop, InetSocketAddress udpTarget) {
        install(tcp, id, key, port, primary, alias, profile, udpHop, false, udpTarget, 0, null);
    }

    public static void install(Channel tcp, long id, byte[] key, AdaptiveUdpPort port, int primary, int alias, int profile,
                               boolean udpHop, InetSocketAddress udpTarget, int wireMtu) {
        install(tcp, id, key, port, primary, alias, profile, udpHop, false, udpTarget, wireMtu, null);
    }

    public static void install(Channel tcp, long id, byte[] key, AdaptiveUdpPort port, int primary, int alias, int profile,
                               boolean udpHop, InetSocketAddress udpTarget, int wireMtu,
                               Consumer<Boolean> udpHealthListener) {
        install(tcp, id, key, port, primary, alias, profile, udpHop, false, udpTarget, wireMtu, udpHealthListener);
    }

    public static void install(Channel tcp, long id, byte[] key, AdaptiveUdpPort port, int primary, int alias, int profile,
                               boolean udpHop, boolean udp2raw, InetSocketAddress udpTarget, int wireMtu,
                               Consumer<Boolean> udpHealthListener) {
        int frameLimit = AdaptiveUdpPort.frameLimit(wireMtu);
        ChannelPipeline pipeline = tcp.pipeline();
        LengthFieldBasedFrameDecoder decoder = new LengthFieldBasedFrameDecoder(
                AdaptiveTcpStream.MAX_TCP_FRAME + 2, 0, 2, 0, 2);
        if (pipeline.context(org.rx.net.EgressCodec.INNER_ANCHOR) == null) {
            if (pipeline.context(org.rx.net.socks.RssSocksCarrier.TCP_HANDLER) != null) {
                pipeline.addAfter(org.rx.net.socks.RssSocksCarrier.TCP_HANDLER, "rssAdaptiveLength", decoder);
            } else {
                pipeline.addFirst("rssAdaptiveLength", decoder);
            }
        } else {
            pipeline.addAfter(org.rx.net.EgressCodec.INNER_ANCHOR, "rssAdaptiveLength", decoder);
        }
        pipeline.addAfter("rssAdaptiveLength", "rssAdaptive",
                new AdaptiveTcpHandler(id, key, port, primary, alias, profile, udpHop, udp2raw, udpTarget,
                        frameLimit, udpHealthListener, false, port != null));
    }

    /**
     * Installs {@link AdaptiveTcpHandler} in deferred-UDP mode (starts in {@code TCP_ACTIVE} until a verified
     * peer UDP path is attached via {@link #attachVerifiedUdpPath(AdaptiveUdpPort, InetSocketAddress)},
     * e.g. when reliable transport runs over an in-process RRP RAW Relay {@code LocalChannel}).
     */
    public static void installDeferred(Channel tcp, long id, byte[] key, boolean serverRole, int wireMtu) {
        int frameLimit = AdaptiveUdpPort.frameLimit(wireMtu);
        ChannelPipeline pipeline = tcp.pipeline();
        LengthFieldBasedFrameDecoder decoder = new LengthFieldBasedFrameDecoder(
                AdaptiveTcpStream.MAX_TCP_FRAME + 2, 0, 2, 0, 2);
        if (pipeline.context(org.rx.net.EgressCodec.INNER_ANCHOR) == null) {
            pipeline.addFirst("rssAdaptiveLength", decoder);
        } else {
            pipeline.addAfter(org.rx.net.EgressCodec.INNER_ANCHOR, "rssAdaptiveLength", decoder);
        }
        pipeline.addAfter("rssAdaptiveLength", "rssAdaptive",
                new AdaptiveTcpHandler(id, key, null, 0, 0, RssProfile.DAILY_ID,
                        false, false, null, frameLimit, null, true, serverRole));
    }

    public int profile() {
        return profile;
    }

    public PathState pathState() {
        return stream == null ? PathState.CLOSED : stream.pathState();
    }

    public TransportPathManager pathManager() {
        return stream == null ? null : stream.pathManager();
    }

    private AdaptiveTcpHandler(long id, byte[] key, AdaptiveUdpPort port, int primaryPort, int aliasPort, int profile,
                               boolean udpHop, boolean udp2raw, InetSocketAddress udpTarget, int frameLimit,
                               Consumer<Boolean> udpHealthListener, boolean deferredUdp, boolean serverRole) {
        this.udpFrameLimit = frameLimit;
        this.profile = profile;
        this.primaryPort = primaryPort;
        this.aliasPort = aliasPort;
        this.udpHop = udpHop;
        this.udp2raw = udp2raw;
        this.udpTarget = udpTarget;
        this.udpHealthListener = udpHealthListener;
        this.id = id;
        this.key = key;
        this.port = port;
        this.deferredUdp = deferredUdp;
        this.server = serverRole;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        UdpCarrierMode carrier = UdpCarrierMode.resolve(false, udpHop, udp2raw);
        this.stream = new AdaptiveTcpStream(
                ctx.alloc(),
                this::writeTcp,
                this::isPhysicalTcpWritable,
                null,
                this::writeUdp,
                this::deliverInbound,
                null,
                profile,
                udpFrameLimit,
                server,
                id,
                key,
                carrier,
                deferredUdp,
                null,
                RecoveryMemoryBudget.GLOBAL,
                this::onStreamWritabilityChanged,
                this::onPathStateChanged,
                this::onStreamRemoteFin,
                this::onStreamReset,
                this::onStreamFatalError
        );
        this.stream.setBudgetWakeup(() -> {
            ChannelHandlerContext c = this.ctx;
            if (c != null && !closing && c.channel().isActive()) {
                c.executor().execute(this::onBudgetWakeup);
            }
        });
        this.udpReady = stream.usingUdp();
        if (deferredUdp) {
            return;
        }
        resolveAndAttachUdp(false);
        schedule();
    }

    private void resolveAndAttachUdp(boolean rebuilding) {
        if (closing || ctx == null || !ctx.channel().isActive() || stream == null) {
            return;
        }
        if (!server && !udpHop && udpTarget != null && udpTarget.isUnresolved()) {
            org.rx.net.Sockets.resolveUdpEndpointAsync(udpTarget, null).whenCompleteAsync((endpoint, error) -> {
                if (closing || !ctx.channel().isActive() || stream == null) {
                    return;
                }
                if (error != null) {
                    handleUdpAttachFailure("udp-dns-failed", error, false);
                    return;
                }
                attachUdp(endpoint, rebuilding);
                schedule();
            }, ctx.executor());
            return;
        }
        attachUdp(udpHop ? null : udpTarget, rebuilding);
    }

    private static boolean isDeterministicUdpError(Throwable error) {
        return error instanceof UnsupportedOperationException
                || error instanceof SecurityException
                || error instanceof IllegalArgumentException;
    }

    private void handleUdpAttachFailure(String reason, Throwable error, boolean forceDeterministic) {
        DiagnosticMetrics.record("rss.tcp.adaptive.udpUnavailable", 1);
        notifyUdpHealth(false);
        if (stream == null || ctx == null || !ctx.channel().isActive()) {
            return;
        }
        if (forceDeterministic || isDeterministicUdpError(error)) {
            if (!server) {
                stream.onDeterministicUdpUnavailable(reason);
                ctx.flush();
                schedule();
            }
            return;
        }
        if (!server) {
            stream.onTransientUdpCarrierFailure(reason);
            ctx.flush();
            scheduleUdpRebuild();
            schedule();
        }
    }

    private void scheduleUdpRebuild() {
        if (server || deferredUdp || closing || ctx == null || !ctx.channel().isActive() || udpRebuildTimer != null) {
            return;
        }
        long delay = udpRebuildBackoffMillis;
        udpRebuildBackoffMillis = Math.min(UDP_REBUILD_MAX_BACKOFF_MILLIS, udpRebuildBackoffMillis * 2L);
        udpRebuildTimer = ctx.executor().schedule(() -> {
            udpRebuildTimer = null;
            if (closing || ctx == null || !ctx.channel().isActive() || stream == null) {
                return;
            }
            resolveAndAttachUdp(true);
            schedule();
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void cancelUdpRebuildTimer() {
        ScheduledFuture<?> t = udpRebuildTimer;
        if (t != null) {
            udpRebuildTimer = null;
            t.cancel(false);
        }
    }

    private void attachUdp(InetSocketAddress endpoint, boolean rebuilding) {
        if (rebuilding && port != null) {
            AdaptiveUdpPort stale = port;
            boolean wasOwned = ownsPort;
            port = null;
            ownsPort = false;
            stale.unregister(id);
            if (wasOwned) {
                stale.close();
            }
        }
        try {
            if (server) {
                port.register(id, key, ctx.channel(), udpHop, udpFrameLimit, this::receiveUdp);
                ownsPort = false;
            } else {
                port = AdaptiveUdpPort.client(id, key, ctx.channel(), primaryPort, aliasPort,
                        endpoint, udpFrameLimit, this::receiveUdp);
                ownsPort = true;
                AdaptiveUdpPort boundPort = port;
                boundPort.whenReady(ctx.channel(), () -> {
                    if (stream == null || port != boundPort || !ctx.channel().isActive()) {
                        return;
                    }
                    udpRebuildBackoffMillis = UDP_REBUILD_INITIAL_BACKOFF_MILLIS;
                    cancelUdpRebuildTimer();
                    if (rebuilding) {
                        stream.onUdpPathAttached();
                        stream.tick();
                    } else {
                        stream.sendInitialUdpProbe();
                        stream.flush();
                    }
                    ctx.flush();
                    schedule();
                }, cause -> {
                    if (stream == null || port != boundPort || !ctx.channel().isActive()) {
                        return;
                    }
                    port = null;
                    ownsPort = false;
                    boundPort.close();
                    handleUdpAttachFailure("udp-bind-failed", cause, false);
                });
            }
        } catch (RuntimeException unavailable) {
            port = null;
            ownsPort = false;
            handleUdpAttachFailure("udp-attach-failed", unavailable, false);
        }
    }

    /**
     * Attaches a bidirectionally verified peer UDP path (direct or NAT-punched) to this handler,
     * triggering 2-challenge authenticated promotion from deferred {@code TCP_ACTIVE} to {@code UDP_ACTIVE}.
     * Safe to call from any thread (executes on the channel's EventLoop).
     */
    public void attachVerifiedUdpPath(AdaptiveUdpPort sharedPort, InetSocketAddress verifiedPeer) {
        if (sharedPort == null || verifiedPeer == null || verifiedPeer.isUnresolved()
                || verifiedPeer.getAddress() == null || verifiedPeer.getPort() <= 0) {
            throw new IllegalArgumentException("Verified UDP path requires sharedPort and resolved peer with port > 0");
        }
        ChannelHandlerContext currentCtx = this.ctx;
        if (currentCtx == null || !currentCtx.channel().isActive()) {
            return;
        }
        Runnable task = () -> {
            if (closing || !currentCtx.channel().isActive() || stream == null) {
                return;
            }
            AdaptiveUdpPort oldPort = this.port;
            boolean oldOwned = this.ownsPort;
            if (oldPort != null) {
                oldPort.unregister(id);
                if (oldOwned && oldPort != sharedPort) {
                    oldPort.close();
                }
            }
            try {
                sharedPort.registerVerifiedPeer(id, key, currentCtx.channel(), verifiedPeer,
                        server, udpFrameLimit, this::receiveUdp);
                this.port = sharedPort;
                this.ownsPort = false;
                stream.onUdpPathAttached();
                stream.tick();
                currentCtx.flush();
                schedule();
            } catch (RuntimeException unavailable) {
                this.port = null;
                this.ownsPort = false;
                DiagnosticMetrics.record("rss.tcp.adaptive.udpUnavailable", 1);
                notifyUdpHealth(false);
            }
        };
        if (currentCtx.executor().inEventLoop()) {
            task.run();
        } else {
            currentCtx.executor().execute(task);
        }
    }

    private void onPathStateChanged(PathState next) {
        boolean ready = next.isUdpDataPath();
        if (ready != udpReady) {
            udpReady = ready;
            DiagnosticMetrics.record("rss.tcp.adaptive.transition", 1, ready ? "path=udp" : "path=tcp");
            notifyUdpHealth(ready);
        }
        drainPendingWrites();
        checkCloseDrained();
    }

    private void onStreamWritabilityChanged() {
        drainPendingWrites();
        updateChannelWritability();
    }

    private boolean isPhysicalTcpWritable() {
        ChannelHandlerContext c = this.ctx;
        if (c == null || !c.channel().isActive()) {
            return false;
        }
        ChannelOutboundBuffer ob = c.channel().unsafe().outboundBuffer();
        return ob == null || ob.totalPendingWriteBytes() < c.channel().config().getWriteBufferHighWaterMark();
    }

    private void updateChannelWritability() {
        if (ctx == null || stream == null) {
            return;
        }
        boolean writable = !closing && stream.isWritable() && pendingWriteBytes < MAX_PENDING_WRITE_BYTES / 2;
        if (writable != streamWritability) {
            streamWritability = writable;
            ChannelOutboundBuffer ob = ctx.channel().unsafe().outboundBuffer();
            if (ob != null) {
                ob.setUserDefinedWritability(USER_WRITABILITY_INDEX, writable);
            }
        }
    }

    private void notifyUdpHealth(boolean healthy) {
        if (udpHealthListener != null) {
            udpHealthListener.accept(healthy);
        }
    }

    private void onStreamRemoteFin() {
        if (remoteFinReceived || ctx == null || !ctx.channel().isActive()) {
            return;
        }
        remoteFinReceived = true;
        if (!pausedInbound.isEmpty()) {
            pendingRemoteFinEvent = true;
            return;
        }
        fireRemoteFinEvents();
    }

    private void fireRemoteFinEvents() {
        pendingRemoteFinEvent = false;
        if (ctx == null || !ctx.channel().isActive()) {
            return;
        }
        ctx.fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        ctx.fireUserEventTriggered(ChannelInputShutdownReadComplete.INSTANCE);
    }

    private void onStreamReset(int reasonCode) {
        IOException err = new IOException("Adaptive stream reset by peer: code=" + reasonCode);
        failAndCloseFatal(err);
    }

    private void onStreamFatalError(Throwable cause) {
        Throwable err = cause != null ? cause : new IOException("Adaptive stream fatal transport error");
        failAndCloseFatal(err);
    }

    private void failAndCloseFatal(Throwable cause) {
        if (ctx == null) {
            return;
        }
        failPendingWritesWith(cause);
        if (ctx.channel().isActive()) {
            ctx.fireExceptionCaught(cause);
        }
        finishClose(ctx);
    }

    private void onBudgetWakeup() {
        if (closing || ctx == null || !ctx.channel().isActive() || stream == null) {
            return;
        }
        stream.onBudgetAvailable();
        drainPendingWrites();
        syncInboundPauseState();
        ctx.flush();
        schedule();
    }

    private void syncInboundPauseState() {
        if (ctx == null || stream == null || closing) {
            return;
        }
        boolean shouldPause = !ctx.channel().config().isAutoRead() || pausedInboundBytes >= MAX_PAUSED_INBOUND_BYTES;
        stream.setInboundPaused(shouldPause);
    }

    private void deliverInbound(ByteBuf data) {
        if (ctx == null || closing || !ctx.channel().isActive()) {
            data.release();
            return;
        }
        if (!ctx.channel().config().isAutoRead() || !pausedInbound.isEmpty()) {
            int len = data.readableBytes();
            if (stream != null && (stream.memorySlice().tryReserve(len) || stream.memorySlice().tryReserveControl(len))) {
                pausedInboundChargedBytes += len;
            }
            pausedInbound.addLast(data);
            pausedInboundBytes += len;
            if (stream != null) {
                stream.setInboundPaused(true);
            }
            return;
        }
        appDeliveredOffset += data.readableBytes();
        ctx.fireChannelRead(data);
        if (!ctx.channel().config().isAutoRead() && stream != null) {
            stream.setInboundPaused(true);
        }
    }

    @Override
    public void read(ChannelHandlerContext ctx) throws Exception {
        if (!pausedInbound.isEmpty()) {
            while (!pausedInbound.isEmpty() && !closing && ctx.channel().isActive()) {
                ByteBuf buf = pausedInbound.pollFirst();
                int len = buf.readableBytes();
                pausedInboundBytes = Math.max(0, pausedInboundBytes - len);
                if (pausedInboundChargedBytes > 0 && stream != null) {
                    int releaseLen = Math.min(pausedInboundChargedBytes, len);
                    pausedInboundChargedBytes -= releaseLen;
                    stream.memorySlice().release(releaseLen);
                }
                appDeliveredOffset += len;
                ctx.fireChannelRead(buf);
                if (!ctx.channel().config().isAutoRead()) {
                    break;
                }
            }
            ctx.fireChannelReadComplete();
            if (pendingRemoteFinEvent && pausedInbound.isEmpty() && !closing && ctx.channel().isActive()) {
                fireRemoteFinEvents();
            }
        }
        if (stream != null && !closing && ctx.channel().isActive()) {
            boolean shouldPause = !ctx.channel().config().isAutoRead() || pausedInboundBytes >= MAX_PAUSED_INBOUND_BYTES;
            stream.setInboundPaused(shouldPause);
            if (!shouldPause) {
                ctx.flush();
                schedule();
            }
        }
        super.read(ctx);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (stream != null && !closing) {
            stream.onTcpWritabilityChanged();
            drainPendingWrites();
            updateChannelWritability();
        }
        super.channelWritabilityChanged(ctx);
    }

    private void writeUdp(ByteBuf frame) {
        if (port == null) {
            frame.release();
            return;
        }
        udpTxFrames++;
        udpTxBytes += frame.readableBytes();
        port.send(id, frame);
    }

    private void writeTcp(ByteBuf frame) {
        if (ctx == null || !ctx.channel().isActive()) {
            frame.release();
            return;
        }
        tcpTxFrames++;
        tcpTxBytes += frame.readableBytes();
        ctx.write(ctx.alloc().buffer(2, 2).writeShort(frame.readableBytes()), ctx.voidPromise());
        ctx.write(frame, ctx.voidPromise());
    }

    private void receiveUdp(ByteBuf frame) {
        try {
            udpRxFrames++;
            udpRxBytes += frame.readableBytes();
            if (stream == null || ctx == null || !ctx.channel().isActive()) {
                return;
            }
            syncInboundPauseState();
            stream.udp(frame);
            drainPendingWrites();
            if (!closing) {
                ctx.fireChannelReadComplete();
            }
            ctx.flush();
            checkCloseDrained();
            schedule();
        } catch (RuntimeException e) {
            ctx.fireExceptionCaught(e);
            ctx.close();
        } finally {
            frame.release();
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf frame = (ByteBuf) msg;
        try {
            tcpRxFrames++;
            tcpRxBytes += frame.readableBytes();
            if (stream == null) {
                return;
            }
            syncInboundPauseState();
            stream.tcp(frame);
            drainPendingWrites();
            ctx.flush();
            checkCloseDrained();
            schedule();
        } catch (RuntimeException e) {
            ctx.close();
            throw e;
        } finally {
            frame.release();
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof ByteBuf)) {
            ctx.write(msg, promise);
            return;
        }
        ByteBuf bytes = (ByteBuf) msg;
        if (closing || stream == null) {
            bytes.release();
            promise.tryFailure(new ClosedChannelException());
            return;
        }
        boolean queued = false;
        try {
            if (!bytes.isReadable()) {
                bytes.release();
                // Under UDP-first, empty ByteBuf is an ordered delivery barrier (used before TCP half-close/close)
                // — NEVER drains to TCP. Complete only after peer confirms delivery up to this stream offset.
                if (pendingWrites.isEmpty()) {
                    stream.flush();
                    long targetOffset = stream.txNextOffset();
                    if (stream.txConfirmedOffset() >= targetOffset) {
                        ctx.write(Unpooled.EMPTY_BUFFER, promise);
                    } else if (isLocalUdpDead()) {
                        promise.tryFailure(new ClosedChannelException());
                    } else {
                        flushBarriers.addLast(new FlushBarrier(targetOffset, promise,
                                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushBarrierTimeoutMillis())));
                    }
                } else {
                    pendingWrites.addLast(new PendingWrite(Unpooled.EMPTY_BUFFER, promise));
                }
                schedule();
                return;
            }

            int len = bytes.readableBytes();
            if ((long) pendingWriteBytes + len > MAX_PENDING_WRITE_BYTES
                    || !stream.memorySlice().tryReserve(len)) {
                budgetRejectedWrites++;
                bytes.release();
                updateChannelWritability();
                promise.tryFailure(new IOException("Recovery memory budget exhausted"));
                return;
            }
            pendingWriteBytes += len;
            pendingWrites.addLast(new PendingWrite(bytes, promise));
            queued = true;
            drainPendingWrites();
            updateChannelWritability();
            schedule();
        } catch (RuntimeException e) {
            if (!queued && bytes.refCnt() > 0) {
                bytes.release();
            }
            promise.tryFailure(e);
            ctx.close();
        }
    }

    @Override
    public void flush(ChannelHandlerContext ctx) {
        if (stream != null) {
            drainPendingWrites();
            stream.flush();
            schedule();
        }
        ctx.flush();
    }

    private void drainPendingWrites() {
        if (stream == null) {
            return;
        }
        while (!pendingWrites.isEmpty()) {
            PendingWrite head = pendingWrites.peekFirst();
            if (!head.buf.isReadable()) {
                pendingWrites.pollFirst();
                head.buf.release();
                stream.flush();
                long targetOffset = stream.txNextOffset();
                if (stream.txConfirmedOffset() >= targetOffset) {
                    head.promise.trySuccess();
                } else if (isLocalUdpDead()) {
                    head.promise.tryFailure(new ClosedChannelException());
                } else {
                    flushBarriers.addLast(new FlushBarrier(targetOffset, head.promise,
                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushBarrierTimeoutMillis())));
                }
                continue;
            }
            int before = head.buf.readableBytes();
            int accepted = stream.writePreReserved(head.buf);
            if (accepted <= 0) {
                break;
            }
            pendingWriteBytes -= (before - head.buf.readableBytes());
            if (!head.buf.isReadable()) {
                pendingWrites.pollFirst();
                head.buf.release();
                head.promise.trySuccess();
            } else {
                break;
            }
        }
        completeSatisfiedFlushBarriers();
        if (closing && pendingWrites.isEmpty() && !localFinSent) {
            localFinSent = true;
            stream.shutdownOutput();
        }
        updateChannelWritability();
    }

    private boolean isLocalUdpDead() {
        return stream != null && stream.usingUdp() && (port == null || port.isClosed())
                && (closing || !ownsPort || stream.pathManager().health().isDeterministicLocalUdpFailure());
    }

    private void completeSatisfiedFlushBarriers() {
        if (stream == null || flushBarriers.isEmpty()) {
            return;
        }
        long confirmed = stream.txConfirmedOffset();
        while (!flushBarriers.isEmpty() && flushBarriers.peekFirst().targetOffset <= confirmed) {
            flushBarriers.pollFirst().promise.trySuccess();
        }
        if (flushBarriers.isEmpty()) {
            return;
        }
        boolean udpDead = isLocalUdpDead();
        long nowNanos = System.nanoTime();
        while (!flushBarriers.isEmpty()) {
            FlushBarrier head = flushBarriers.peekFirst();
            if (udpDead || nowNanos - head.deadlineNanos >= 0L) {
                flushBarriers.pollFirst().promise.tryFailure(new ClosedChannelException());
            } else {
                break;
            }
        }
    }

    private void schedule() {
        if (stream == null || ctx == null || !ctx.channel().isActive()) {
            return;
        }
        long delay = stream.nextDelayMillis();
        if (!flushBarriers.isEmpty()) {
            long remMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(
                    flushBarriers.peekFirst().deadlineNanos - System.nanoTime()));
            delay = delay < 0 ? remMs : Math.min(delay, remMs);
        }
        if (delay < 0) {
            if (timer != null) {
                timer.cancel(false);
                timer = null;
            }
            return;
        }
        if (timer != null && timer.getDelay(TimeUnit.MILLISECONDS) <= delay) {
            return;
        }
        if (timer != null) {
            timer.cancel(false);
        }
        timer = ctx.executor().schedule(() -> {
            timer = null;
            if (stream == null || !ctx.channel().isActive()) {
                return;
            }
            stream.tick();
            drainPendingWrites();
            ctx.flush();
            checkCloseDrained();
            schedule();
        }, delay, TimeUnit.MILLISECONDS);
    }

    public boolean usingUdp() {
        return stream != null && stream.usingUdp();
    }

    public boolean isUdpHopping() {
        return port != null && port.isHopping();
    }

    public InetSocketAddress udpPeerAddress() {
        return port == null ? null : port.peerAddress(id);
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
        if (closing || !ctx.channel().isActive() || stream == null) {
            cancelCloseDrainTimer();
            ChannelPromise pending = closePromise;
            closePromise = null;
            if (pending != null && pending != promise) {
                promise.addListener(f -> {
                    if (f.isSuccess()) pending.trySuccess();
                    else pending.tryFailure(f.cause());
                });
            }
            ctx.close(promise);
            return;
        }
        boolean alreadyDrainedBeforeClose = pendingWrites.isEmpty() && !stream.hasPendingOutbound();
        closing = true;
        closePromise = promise;
        if (alreadyDrainedBeforeClose || isLocalUdpDead()) {
            // Idle, already fully acknowledged, or local UDP port already closed: close immediately.
            finishClose(ctx);
            return;
        }
        drainPendingWrites();
        if ((pendingWrites.isEmpty() && !stream.hasPendingOutbound()) || isLocalUdpDead()) {
            finishClose(ctx);
            return;
        }
        if (pendingWrites.isEmpty() && !localFinSent) {
            localFinSent = true;
            stream.shutdownOutput();
        }
        ctx.flush();
        schedule();
        if (pendingWrites.isEmpty() && stream.isOutputDrained()) {
            finishClose(ctx);
            return;
        }
        long timeoutMs = closeDrainTimeoutMillis();
        closeDrainTimer = ctx.executor().schedule(() -> {
            closeDrainTimer = null;
            finishClose(ctx);
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void checkCloseDrained() {
        if (closing && ctx != null && stream != null
                && ((pendingWrites.isEmpty() && stream.isOutputDrained()) || isLocalUdpDead())) {
            finishClose(ctx);
        }
    }

    private void finishClose(ChannelHandlerContext ctx) {
        cancelCloseDrainTimer();
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
        ChannelPromise pending = closePromise;
        closePromise = null;
        if (ctx.channel().isOpen()) {
            ctx.close(pending != null ? pending : ctx.newPromise());
        } else if (pending != null) {
            pending.trySuccess();
        }
    }

    private void cancelCloseDrainTimer() {
        ScheduledFuture<?> t = closeDrainTimer;
        if (t != null) {
            closeDrainTimer = null;
            t.cancel(false);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        releaseResources();
        super.channelInactive(ctx);
    }

    public int pausedInboundBytes() {
        return pausedInboundBytes;
    }

    public int pendingWriteBytes() {
        return pendingWriteBytes;
    }

    public long appDeliveredOffset() {
        return appDeliveredOffset;
    }

    public long budgetRejectedWrites() {
        return budgetRejectedWrites;
    }

    private void failPendingWrites() {
        failPendingWritesWith(new ClosedChannelException());
    }

    private void failPendingWritesWith(Throwable err) {
        while (!pendingWrites.isEmpty()) {
            PendingWrite pw = pendingWrites.pollFirst();
            pw.buf.release();
            pw.promise.tryFailure(err);
        }
        while (!flushBarriers.isEmpty()) {
            flushBarriers.pollFirst().promise.tryFailure(err);
        }
        if (pendingWriteBytes > 0 && stream != null) {
            stream.memorySlice().release(pendingWriteBytes);
        }
        pendingWriteBytes = 0;
    }

    private void releasePausedInbound() {
        while (!pausedInbound.isEmpty()) {
            pausedInbound.pollFirst().release();
        }
        if (pausedInboundChargedBytes > 0 && stream != null) {
            stream.memorySlice().release(pausedInboundChargedBytes);
        }
        pausedInboundChargedBytes = 0;
        pausedInboundBytes = 0;
    }

    private static void recordFrames(String path, long txFrames, long txBytes, long rxFrames, long rxBytes) {
        DiagnosticMetrics.record("rss.tcp.adaptive.tx.frames", txFrames, path);
        DiagnosticMetrics.record("rss.tcp.adaptive.tx.frameBytes", txBytes, path);
        DiagnosticMetrics.record("rss.tcp.adaptive.rx.frames", rxFrames, path);
        DiagnosticMetrics.record("rss.tcp.adaptive.rx.frameBytes", rxBytes, path);
    }

    private void releaseResources() {
        closing = true;
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
        cancelCloseDrainTimer();
        cancelUdpRebuildTimer();
        failPendingWrites();
        releasePausedInbound();
        ChannelPromise pending = closePromise;
        closePromise = null;
        if (pending != null) {
            pending.trySuccess();
        }
        if (stream != null) {
            stream.close();
            stream = null;
        }
        if (!diagnosticsRecorded && DiagnosticMetrics.isEnabled()) {
            diagnosticsRecorded = true;
            recordFrames("path=tcp", tcpTxFrames, tcpTxBytes, tcpRxFrames, tcpRxBytes);
            recordFrames("path=udp", udpTxFrames, udpTxBytes, udpRxFrames, udpRxBytes);
            DiagnosticMetrics.record("rss.tcp.adaptive.tx.transportBytes", tcpTxBytes + 2 * tcpTxFrames, "path=tcp");
            DiagnosticMetrics.record("rss.tcp.adaptive.rx.transportBytes", tcpRxBytes + 2 * tcpRxFrames, "path=tcp");
        }
        if (port != null) {
            AdaptiveUdpPort p = port;
            port = null;
            p.unregister(id);
            if (ownsPort) {
                p.close();
            }
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        releaseResources();
    }
}
