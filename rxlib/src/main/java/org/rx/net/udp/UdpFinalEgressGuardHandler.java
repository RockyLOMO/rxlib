package org.rx.net.udp;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.Attribute;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.NetworkFlowControl;
import org.rx.net.NetworkTrafficConfig;
import org.rx.net.NetworkFlowDiagnostics;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;

import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * UDP 最终出口 guard，必须位于所有自定义 UDP header handler 之后。
 */
@Slf4j
public final class UdpFinalEgressGuardHandler extends ChannelDuplexHandler {
    private final SocketConfig config;
    private final boolean forceBackpressure;
    // Cached per-channel Attribute slots eliminate 5 linear DefaultAttributeMap scans per UDP packet.
    private Attribute<SocketConfig> attrConf;
    private Attribute<Integer> attrLimitBytes;
    private Attribute<Integer> attrLimitPackets;
    private Attribute<AtomicInteger> attrPendingBytes;
    private Attribute<AtomicInteger> attrPendingPackets;
    // EventLoop-confined coalesced accounting for voidPromise resolved-recipient writes (0 promise/listener allocs!).
    private int batchedVoidBytes;
    private int batchedVoidPackets;
    private int batchedVoidLimitPackets;
    private AtomicInteger batchedVoidPendingBytes;
    private AtomicInteger batchedVoidPendingPackets;

    public UdpFinalEgressGuardHandler(SocketConfig config, boolean forceBackpressure) {
        this.config = config;
        this.forceBackpressure = forceBackpressure;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        Channel ch = ctx.channel();
        this.attrConf = ch.attr(SocketConfig.ATTR_CONF);
        this.attrLimitBytes = ch.attr(Sockets.ATTR_UDP_WRITE_LIMIT_BYTES);
        this.attrLimitPackets = ch.attr(Sockets.ATTR_UDP_WRITE_LIMIT_PACKETS);
        this.attrPendingBytes = ch.attr(Sockets.ATTR_UDP_PENDING_WRITE_BYTES);
        this.attrPendingPackets = ch.attr(Sockets.ATTR_UDP_PENDING_WRITE_PACKETS);
    }

    @Override
    public void flush(ChannelHandlerContext ctx) {
        ctx.flush();
        reconcileBatchedVoidWrites(ctx.channel());
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        reconcileBatchedVoidWrites(ctx.channel());
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        releaseAllBatchedVoidWrites();
        ctx.fireChannelInactive();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        releaseAllBatchedVoidWrites();
    }

    private void reconcileBatchedVoidWrites(Channel channel) {
        if (batchedVoidBytes <= 0 && batchedVoidPackets <= 0) {
            return;
        }
        ChannelOutboundBuffer outBuf = channel.unsafe() != null ? channel.unsafe().outboundBuffer() : null;
        long stillPending = outBuf == null ? 0L : outBuf.totalPendingWriteBytes();
        if (stillPending <= 0L) {
            releaseAllBatchedVoidWrites();
            return;
        }
        if (stillPending < batchedVoidBytes) {
            int drained = batchedVoidBytes - (int) stillPending;
            batchedVoidBytes -= drained;
            if (batchedVoidPendingBytes != null) {
                batchedVoidPendingBytes.addAndGet(-drained);
            }
        }
    }

    private void releaseAllBatchedVoidWrites() {
        int b = batchedVoidBytes;
        int p = batchedVoidPackets;
        batchedVoidBytes = 0;
        batchedVoidPackets = 0;
        if (b > 0 && batchedVoidPendingBytes != null) {
            batchedVoidPendingBytes.addAndGet(-b);
        }
        if (p > 0 && batchedVoidLimitPackets > 0 && batchedVoidPendingPackets != null) {
            batchedVoidPendingPackets.addAndGet(-p);
        }
    }

    private SocketConfig effectiveConfigFast(Channel channel) {
        SocketConfig conf = attrConf != null ? attrConf.get() : null;
        return conf != null ? conf : (config != null ? config : Sockets.udpEffectiveConfig(channel, null));
    }

    private AtomicInteger pendingBytesStateFast(Channel channel) {
        if (attrPendingBytes != null) {
            AtomicInteger s = attrPendingBytes.get();
            if (s != null) {
                return s;
            }
        }
        return Sockets.udpPendingWriteBytesState(channel);
    }

    private AtomicInteger pendingPacketsStateFast(Channel channel) {
        if (attrPendingPackets != null) {
            AtomicInteger s = attrPendingPackets.get();
            if (s != null) {
                return s;
            }
        }
        return Sockets.udpPendingWritePacketsState(channel);
    }

    private int writeLimitBytesFast(Channel channel, SocketConfig effectiveConfig, UdpBackpressurePolicy udpPolicy) {
        Integer override = attrLimitBytes != null ? attrLimitBytes.get() : null;
        int limit = override != null && override > 0 ? override : 0;
        if (limit <= 0 && effectiveConfig != null && effectiveConfig.getUdpWriteLimitBytes() > 0) {
            limit = effectiveConfig.getUdpWriteLimitBytes();
        }
        if (limit <= 0) {
            limit = Sockets.udpWriteLimitBytesByWatermark(channel);
        }
        int globalLimit = NetworkFlowControl.DEFAULT.config().getUdpMaxPendingBytes();
        return globalLimit > 0 ? Math.min(limit, globalLimit) : limit;
    }

    private int writeLimitPacketsFast() {
        Integer override = attrLimitPackets != null ? attrLimitPackets.get() : null;
        if (override != null && override > 0) {
            return override;
        }
        return NetworkFlowControl.DEFAULT.config().getUdpMaxPendingPackets();
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof DatagramPacket)) {
            ctx.write(msg, promise);
            return;
        }

        writeDatagram(ctx, (DatagramPacket) msg, promise, false);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof DatagramPacket)) {
            ctx.fireChannelRead(msg);
            return;
        }

        DatagramPacket packet = (DatagramPacket) msg;
        InetSocketAddress sender = packet.sender();
        if (sender == null || !sender.isUnresolved()) {
            ctx.fireChannelRead(msg);
            return;
        }

        SocketConfig effectiveConfig = Sockets.udpEffectiveConfig(ctx.channel(), config);
        Sockets.resolveUdpEndpointAsync(sender, effectiveConfig)
                .whenComplete((resolved, error) -> executeResolvedRead(ctx, packet, sender, resolved, error));
    }

    private void writeDatagram(ChannelHandlerContext ctx, DatagramPacket packet, ChannelPromise promise, boolean forceFlush) {
        Channel channel = ctx.channel();
        SocketConfig effectiveConfig = effectiveConfigFast(channel);
        String metricPrefix = Sockets.udpFinalMetricPrefix(effectiveConfig);
        String tags = "path=final-egress";
        int bytes = packet.content().readableBytes();

        if (!channel.isActive()) {
            Sockets.releaseUdpPacket(packet, metricPrefix, tags, "final-inactive", 0, 0);
            debugDrop(channel, packet, "final-inactive", bytes, 0, 0, 0, 0, effectiveConfig);
            completeDroppedWrite(promise);
            return;
        }

        InetSocketAddress recipient = packet.recipient();
        UdpBackpressurePolicy udpPolicy = NetworkFlowControl.DEFAULT.udpBackpressurePolicy();
        int limitBytes = writeLimitBytesFast(channel, effectiveConfig, udpPolicy);
        int udpMtu = effectiveConfig != null ? Math.max(0, effectiveConfig.getUdpMtu()) : 0;
        if (!(packet instanceof UdpMtuProbeDatagramPacket) && udpMtu > 0 && bytes > udpMtu) {
            Sockets.releaseUdpPacketByMtu(packet, metricPrefix, tags, bytes, udpMtu);
            debugDrop(channel, packet, "mtu-exceeded", bytes, bytes, udpMtu, 0, 0, effectiveConfig);
            completeDroppedWrite(promise);
            return;
        }

        boolean unresolved = recipient != null && recipient.isUnresolved();
        boolean trackBackpressure = unresolved || udpPolicy.isEnabled()
                && (forceBackpressure || udpMtu > 0 || udpPolicy.hasConfiguredPendingLimit());
        if (!trackBackpressure) {
            writeToTransport(ctx, packet, promise, forceFlush);
            return;
        }

        AtomicInteger pendingBytes = pendingBytesStateFast(channel);
        AtomicInteger pendingPackets = pendingPacketsStateFast(channel);
        int limitPackets = writeLimitPacketsFast();
        UdpBackpressureDecision decision = udpPolicy.reserve(channel, bytes, pendingBytes, pendingPackets,
                limitBytes, limitPackets, "final-");
        if (!decision.accepted) {
            Sockets.releaseUdpPacket(packet, metricPrefix, tags, decision.reason, decision.queuedBytes,
                    decision.limitBytes, decision.queuedPackets, decision.limitPackets);
            debugDrop(channel, packet, decision.reason, bytes, decision.queuedBytes,
                    decision.limitBytes, decision.queuedPackets, decision.limitPackets, effectiveConfig);
            completeDroppedWrite(promise);
            return;
        }

        NetworkTrafficConfig limits = NetworkFlowControl.DEFAULT.config();
        UdpBackpressureDecision process = udpPolicy.reserveProcess(channel, bytes, limits);
        if (!process.accepted) {
            if (decision.tracked) {
                udpPolicy.release(bytes, pendingBytes, pendingPackets, limitPackets);
            }
            Sockets.releaseUdpPacket(packet, metricPrefix, tags, process.reason, process.queuedBytes,
                    process.limitBytes, process.queuedPackets, process.limitPackets);
            completeDroppedWrite(promise);
            return;
        }

        if (!unresolved && !decision.tracked && !process.tracked && promise.isVoid()) {
            writeToTransport(ctx, packet, promise, forceFlush);
            return;
        }

        // Fast path for resolved voidPromise writes without process-wide limit: coalesce per-channel
        // pending release across write()..flush() with zero DefaultChannelPromise or listener allocation.
        if (!unresolved && !process.tracked && promise.isVoid()) {
            if (decision.tracked) {
                batchedVoidPendingBytes = pendingBytes;
                batchedVoidPendingPackets = pendingPackets;
                batchedVoidLimitPackets = limitPackets;
                batchedVoidBytes += bytes;
                batchedVoidPackets++;
            }
            try {
                writeToTransport(ctx, packet, promise, forceFlush);
                if (forceFlush) {
                    reconcileBatchedVoidWrites(channel);
                }
            } catch (Throwable e) {
                if (decision.tracked) {
                    batchedVoidBytes -= bytes;
                    batchedVoidPackets--;
                    udpPolicy.release(bytes, pendingBytes, pendingPackets, limitPackets);
                }
                ReferenceCountUtil.release(packet);
                Sockets.recordUdpMetric(metricPrefix, "drop.count",
                        Sockets.appendUdpMetricTags(tags,
                                "reason=final-write-throw,limitBucket=" + Sockets.udpLimitBucket(limitBytes)));
                log.warn("UDP final write throw channel={} recipient={}", channel, packet.recipient(), e);
            }
            return;
        }

        ChannelPromise writePromise = promise.isVoid() ? ctx.newPromise() : promise;
        if (!writePromise.setUncancellable()) {
            if (process.tracked) {
                udpPolicy.releaseProcess(bytes, limits);
            }
            if (decision.tracked) {
                udpPolicy.release(bytes, pendingBytes, pendingPackets, limitPackets);
            }
            ReferenceCountUtil.release(packet);
            return;
        }
        writePromise.addListener(new WriteReleaseListener(
                udpPolicy, limits, decision.tracked, process.tracked,
                bytes, pendingBytes, pendingPackets, limitPackets,
                channel, packet.recipient(), metricPrefix, tags, limitBytes));
        try {
            if (unresolved) {
                Sockets.resolveUdpEndpointAsync(recipient, effectiveConfig)
                        .whenComplete((resolved, error) -> executeResolvedWrite(ctx, packet,
                                recipient, resolved, error, writePromise, metricPrefix, tags, limitBytes));
            } else {
                writeToTransport(ctx, packet, writePromise, forceFlush);
            }
        } catch (Throwable e) {
            ReferenceCountUtil.release(packet);
            writePromise.tryFailure(e);
            Sockets.recordUdpMetric(metricPrefix, "drop.count",
                    Sockets.appendUdpMetricTags(tags,
                            "reason=final-write-throw,limitBucket=" + Sockets.udpLimitBucket(limitBytes)));
            log.warn("UDP final write throw channel={} recipient={}", channel, packet.recipient(), e);
        }
    }

    private void executeResolvedWrite(ChannelHandlerContext ctx, DatagramPacket packet,
                                      InetSocketAddress originalRecipient, InetSocketAddress resolved,
                                      Throwable error, ChannelPromise promise,
                                      String metricPrefix, String tags, int limitBytes) {
        try {
            ctx.executor().execute(() -> completeResolvedWrite(ctx, packet, originalRecipient, resolved, error,
                    promise, metricPrefix, tags, limitBytes));
        } catch (Throwable e) {
            Sockets.releaseUdpPacket(packet, metricPrefix, tags, "final-unresolved-recipient", 0, limitBytes);
            debugDrop(ctx.channel(), packet, "final-unresolved-recipient", 0, 0, limitBytes, 0, 0,
                    Sockets.udpEffectiveConfig(ctx.channel(), config));
            failPromise(promise, e);
        }
    }

    private void completeResolvedWrite(ChannelHandlerContext ctx, DatagramPacket packet,
                                       InetSocketAddress originalRecipient, InetSocketAddress resolved,
                                       Throwable error, ChannelPromise promise,
                                       String metricPrefix, String tags, int limitBytes) {
        if (error != null || resolved == null || resolved.isUnresolved()) {
            Sockets.releaseUdpPacket(packet, metricPrefix, tags, "final-unresolved-recipient", 0, limitBytes);
            log.warn("UDP final resolve recipient fail channel={} recipient={}",
                    ctx.channel(), originalRecipient, resolveError(originalRecipient, error));
            debugDrop(ctx.channel(), packet, "final-unresolved-recipient", 0, 0, limitBytes, 0, 0,
                    Sockets.udpEffectiveConfig(ctx.channel(), config));
            completeDroppedWrite(promise);
            return;
        }

        DatagramPacket next = packet.sender() == null
                ? new DatagramPacket(packet.content().retain(), resolved)
                : new DatagramPacket(packet.content().retain(), resolved, packet.sender());
        ReferenceCountUtil.release(packet);
        if (!ctx.channel().isActive()) {
            ReferenceCountUtil.release(next);
            completeDroppedWrite(promise);
            return;
        }
        try {
            writeToTransport(ctx, next, promise, true);
        } catch (Throwable cause) {
            ReferenceCountUtil.release(next);
            failPromise(promise, cause);
        }
    }

    private void executeResolvedRead(ChannelHandlerContext ctx, DatagramPacket packet,
                                     InetSocketAddress originalSender, InetSocketAddress resolved,
                                     Throwable error) {
        try {
            ctx.executor().execute(() -> completeResolvedRead(ctx, packet, originalSender, resolved, error));
        } catch (Throwable e) {
            ReferenceCountUtil.release(packet);
            ctx.fireExceptionCaught(e);
        }
    }

    private void completeResolvedRead(ChannelHandlerContext ctx, DatagramPacket packet,
                                      InetSocketAddress originalSender, InetSocketAddress resolved,
                                      Throwable error) {
        if (error != null || resolved == null || resolved.isUnresolved()) {
            ReferenceCountUtil.release(packet);
            ctx.fireExceptionCaught(resolveError(originalSender, error));
            return;
        }

        DatagramPacket next = packet.recipient() == null
                ? new DatagramPacket(packet.content().retain(), resolved)
                : new DatagramPacket(packet.content().retain(), packet.recipient(), resolved);
        ReferenceCountUtil.release(packet);
        ctx.fireChannelRead(next);
    }

    private static void writeToTransport(ChannelHandlerContext ctx, DatagramPacket packet,
                                         ChannelPromise promise, boolean forceFlush) {
        if (forceFlush) {
            ctx.writeAndFlush(packet, promise);
        } else {
            ctx.write(packet, promise);
        }
    }

    private static Throwable resolveError(InetSocketAddress endpoint, Throwable error) {
        if (error != null) {
            return error;
        }
        return new UnknownHostException(endpoint == null ? null : endpoint.getHostString());
    }

    private static void failPromise(ChannelPromise promise, Throwable error) {
        if (promise != null && !promise.isVoid()) {
            promise.tryFailure(error);
        }
    }

    private static void completeDroppedWrite(ChannelPromise promise) {
        // Final egress drops are metrics-observable; write futures stay successful so UDP callers
        // that only use completion for pending cleanup are not forced onto an exception path.
        if (!promise.isVoid()) {
            promise.trySuccess();
        }
    }

    private static void debugDrop(Channel channel, DatagramPacket packet, String reason, int bytes,
                                  int queuedBytes, int limitBytes, int queuedPackets, int limitPackets,
                                  SocketConfig effectiveConfig) {
        boolean flowDebug = NetworkFlowDiagnostics.isUdpDropDebugEnabled();
        if (!flowDebug && (effectiveConfig == null || !effectiveConfig.isDebug())) {
            return;
        }
        if (log.isInfoEnabled()) {
            log.info("UDP final egress drop reason={} channel={} recipient={} bytes={} queuedBytes={} limitBytes={} queuedPackets={} limitPackets={} writable={} active={}",
                    reason, channel, packet == null ? null : packet.recipient(), bytes, queuedBytes, limitBytes,
                    queuedPackets, limitPackets, channel != null && channel.isWritable(), channel != null && channel.isActive());
        }
    }

    private static final class WriteReleaseListener implements ChannelFutureListener {
        private final UdpBackpressurePolicy udpPolicy;
        private final NetworkTrafficConfig limits;
        private final boolean decisionTracked;
        private final boolean processTracked;
        private final int bytes;
        private final AtomicInteger pendingBytes;
        private final AtomicInteger pendingPackets;
        private final int limitPackets;
        private final Channel channel;
        private final InetSocketAddress recipient;
        private final String metricPrefix;
        private final String tags;
        private final int limitBytes;

        WriteReleaseListener(UdpBackpressurePolicy udpPolicy, NetworkTrafficConfig limits,
                             boolean decisionTracked, boolean processTracked,
                             int bytes, AtomicInteger pendingBytes, AtomicInteger pendingPackets,
                             int limitPackets, Channel channel, InetSocketAddress recipient,
                             String metricPrefix, String tags, int limitBytes) {
            this.udpPolicy = udpPolicy;
            this.limits = limits;
            this.decisionTracked = decisionTracked;
            this.processTracked = processTracked;
            this.bytes = bytes;
            this.pendingBytes = pendingBytes;
            this.pendingPackets = pendingPackets;
            this.limitPackets = limitPackets;
            this.channel = channel;
            this.recipient = recipient;
            this.metricPrefix = metricPrefix;
            this.tags = tags;
            this.limitBytes = limitBytes;
        }

        @Override
        public void operationComplete(io.netty.channel.ChannelFuture f) {
            if (processTracked) {
                udpPolicy.releaseProcess(bytes, limits);
            }
            if (decisionTracked) {
                udpPolicy.release(bytes, pendingBytes, pendingPackets, limitPackets);
            }
            if (!f.isSuccess()) {
                Sockets.recordUdpMetric(metricPrefix, "drop.count",
                        Sockets.appendUdpMetricTags(tags,
                                "reason=final-write-fail,limitBucket=" + Sockets.udpLimitBucket(limitBytes)));
                log.warn("UDP final write fail channel={} recipient={}", channel, recipient, f.cause());
            }
        }
    }
}
