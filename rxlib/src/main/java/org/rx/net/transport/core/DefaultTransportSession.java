package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DuplexChannel;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.NtpClock;
import org.rx.net.EgressCodec;
import org.rx.net.Sockets;
import org.rx.net.rss.tcp.AdaptiveTcpHandler;
import org.rx.net.transport.ClientDisconnectedException;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

@Slf4j
final class DefaultTransportSession implements TransportSession {
    private final long sessionId;
    private final String localPeerId;
    private final String remotePeerId;
    private final Channel channel;
    private final MultiplexStreamChannel nativeStreamChannel;
    private final FrameMemoryBudget outboundBudget;
    private final InetSocketAddress localEndpoint;
    private final InetSocketAddress remoteEndpoint;
    private final int maxFrameBytes;
    private final AdaptiveTcpHandler adaptiveHandler;
    private final byte[] adaptiveUdpKey;
    private final boolean authenticated;
    private final boolean encrypted;
    private final boolean compressed;
    private final EgressCodec egressCodec;
    private final Map<Object, Object> attrs = new ConcurrentHashMap<Object, Object>();
    private final AtomicInteger localAwaitingResponses = new AtomicInteger();

    private volatile boolean connected = true;
    private volatile long lastHeartbeatMillis;
    private volatile long lastValidRxNanos = System.nanoTime();
    private volatile long heartbeatRttMillis = -1L;
    private volatile BiConsumer<TransportSession, ByteBuf> receiveHandler;

    DefaultTransportSession(long sessionId, String localPeerId, String remotePeerId, Channel channel,
                            MultiplexStreamChannel nativeStreamChannel, FrameMemoryBudget outboundBudget,
                            InetSocketAddress localEndpointOverride, InetSocketAddress remoteEndpointOverride,
                            int maxFrameBytes, byte[] adaptiveUdpKey, boolean authenticated,
                            boolean encrypted, boolean compressed, EgressCodec egressCodec) {
        this.sessionId = sessionId;
        this.localPeerId = localPeerId;
        this.remotePeerId = remotePeerId;
        this.channel = channel;
        this.nativeStreamChannel = nativeStreamChannel;
        this.outboundBudget = outboundBudget;
        this.localEndpoint = localEndpointOverride != null ? localEndpointOverride
                : (channel.localAddress() instanceof InetSocketAddress ? (InetSocketAddress) channel.localAddress() : null);
        this.remoteEndpoint = remoteEndpointOverride != null ? remoteEndpointOverride
                : (channel.remoteAddress() instanceof InetSocketAddress ? (InetSocketAddress) channel.remoteAddress() : null);
        this.maxFrameBytes = maxFrameBytes;
        this.adaptiveHandler = adaptiveUdpKey == null ? null : channel.pipeline().get(AdaptiveTcpHandler.class);
        this.adaptiveUdpKey = adaptiveUdpKey;
        this.authenticated = authenticated;
        this.encrypted = encrypted;
        this.compressed = compressed;
        this.egressCodec = egressCodec == null ? EgressCodec.NONE : egressCodec;
    }

    @Override
    public long sessionId() {
        return nativeStreamChannel != null ? nativeStreamChannel.openId() : sessionId;
    }

    @Override
    public String localPeerId() {
        return localPeerId;
    }

    @Override
    public String remotePeerId() {
        return remotePeerId;
    }

    @Override
    public boolean isConnected() {
        return connected && channel.isActive();
    }

    @Override
    public boolean isWritable() {
        return isConnected() && channel.isWritable();
    }

    @Override
    public boolean isUsingUdp() {
        if (nativeStreamChannel != null) {
            return nativeStreamChannel.usingUdp();
        }
        return adaptiveHandler != null && adaptiveHandler.usingUdp();
    }

    @Override
    public boolean isAdaptiveUdpNegotiated() {
        return adaptiveUdpKey != null;
    }

    @Override
    public boolean isAuthenticated() {
        return authenticated;
    }

    @Override
    public boolean isEncrypted() {
        return encrypted;
    }

    @Override
    public boolean isCompressed() {
        return compressed;
    }

    @Override
    public EgressCodec egressCodec() {
        return egressCodec;
    }

    @Override
    public AdaptiveTcpHandler adaptiveHandler() {
        return adaptiveHandler;
    }

    @Override
    public byte[] adaptiveUdpKey() {
        return adaptiveUdpKey == null ? null : adaptiveUdpKey.clone();
    }

    @Override
    public InetSocketAddress remoteEndpoint() {
        return remoteEndpoint;
    }

    @Override
    public InetSocketAddress localEndpoint() {
        return localEndpoint;
    }

    @Override
    public long lastHeartbeatMillis() {
        return lastHeartbeatMillis;
    }

    @Override
    public long heartbeatRttMillis() {
        return heartbeatRttMillis;
    }

    @Override
    public Channel channel() {
        return channel;
    }

    @Override
    public ByteBufAllocator allocator() {
        return channel.alloc();
    }

    @Override
    public long lastValidRxNanos() {
        return lastValidRxNanos;
    }

    void recordValidRx() {
        lastValidRxNanos = System.nanoTime();
    }

    @Override
    public void beginAwaitingResponse() {
        if (nativeStreamChannel == null || nativeStreamChannel.session() == null || !connected) {
            return;
        }
        localAwaitingResponses.incrementAndGet();
        nativeStreamChannel.session().incrementAwaitingPeerResponse();
    }

    @Override
    public void endAwaitingResponse() {
        if (nativeStreamChannel == null || nativeStreamChannel.session() == null) {
            return;
        }
        for (;;) {
            int cur = localAwaitingResponses.get();
            if (cur <= 0) {
                return;
            }
            if (localAwaitingResponses.compareAndSet(cur, cur - 1)) {
                nativeStreamChannel.session().decrementAwaitingPeerResponse();
                return;
            }
        }
    }

    @Override
    public void send(ByteBuf payload) {
        if (payload == null) {
            throw new IllegalArgumentException("payload is null");
        }
        if (!isConnected()) {
            payload.release();
            throw new ClientDisconnectedException(remoteEndpoint);
        }
        int payloadBytes = payload.readableBytes();
        if (payloadBytes > maxFrameBytes) {
            payload.release();
            throw new IllegalArgumentException("Transport frame exceeds maxFrameBytes: " + payloadBytes + " > " + maxFrameBytes);
        }
        long totalBytes = FrameMemoryBudget.FRAME_HEADER_BYTES + payloadBytes;
        if (outboundBudget != null && !outboundBudget.tryReserve(totalBytes)) {
            payload.release();
            throw new IllegalStateException("Outbound frame memory budget exceeded: " + totalBytes);
        }
        writeFrame(TransportProtocol.FRAME_DATA, payload, channel.newPromise(), 0L, outboundBudget != null ? totalBytes : 0L);
    }

    @Override
    public ChannelFuture sendAsync(ByteBuf payload) {
        return sendAsync(payload, 0L);
    }

    @Override
    public ChannelFuture sendAsync(ByteBuf payload, long deadlineNanos) {
        if (payload == null) {
            return channel.newFailedFuture(new IllegalArgumentException("payload is null"));
        }
        if (deadlineNanos != 0L && deadlineNanos - System.nanoTime() <= 0L) {
            payload.release();
            return channel.newFailedFuture(new TimeoutException("Transport send deadline exceeded"));
        }
        if (!isConnected()) {
            payload.release();
            return channel.newFailedFuture(new ClientDisconnectedException(remoteEndpoint));
        }
        int payloadBytes = payload.readableBytes();
        if (payloadBytes > maxFrameBytes) {
            payload.release();
            return channel.newFailedFuture(new IllegalArgumentException(
                    "Transport frame exceeds maxFrameBytes: " + payloadBytes + " > " + maxFrameBytes));
        }
        long totalBytes = FrameMemoryBudget.FRAME_HEADER_BYTES + payloadBytes;
        if (outboundBudget != null && !outboundBudget.tryReserve(totalBytes)) {
            payload.release();
            return channel.newFailedFuture(new IOException("Outbound frame memory budget exceeded: " + totalBytes));
        }
        ChannelPromise promise = channel.newPromise();
        writeFrame(TransportProtocol.FRAME_DATA, payload, promise, deadlineNanos, outboundBudget != null ? totalBytes : 0L);
        return promise;
    }

    void sendControlFrame(byte frameType, long value, boolean hasLong) {
        if (!channel.isActive()) {
            return;
        }
        Runnable task = () -> {
            if (!channel.isActive()) {
                return;
            }
            int bodyLen = hasLong ? 9 : 1;
            ByteBuf frame = channel.alloc().ioBuffer(4 + bodyLen, 4 + bodyLen);
            frame.writeInt(bodyLen);
            frame.writeByte(frameType);
            if (hasLong) {
                frame.writeLong(value);
            }
            channel.writeAndFlush(frame, channel.voidPromise());
        };
        if (channel.eventLoop().inEventLoop()) {
            task.run();
        } else {
            channel.eventLoop().execute(task);
        }
    }

    void sendPing() {
        sendControlFrame(TransportProtocol.FRAME_PING, NtpClock.UTC.millis(), true);
    }

    void handlePing(long timestamp) {
        long now = NtpClock.UTC.millis();
        lastHeartbeatMillis = now;
        long rtt = (now - timestamp) << 1;
        heartbeatRttMillis = rtt < 0 ? 0 : rtt;
        sendControlFrame(TransportProtocol.FRAME_PONG, timestamp, true);
    }

    void handlePong(long timestamp) {
        long now = NtpClock.UTC.millis();
        lastHeartbeatMillis = now;
        long rtt = now - timestamp;
        heartbeatRttMillis = rtt < 0 ? 0 : rtt;
    }

    private void writeFrame(byte frameType, ByteBuf payload, ChannelPromise promise,
                            long deadlineNanos, long reservedBytes) {
        final AtomicBoolean budgetReleased = reservedBytes > 0L ? new AtomicBoolean(false) : null;
        final Runnable releaseBudget = budgetReleased == null ? null : () -> {
            if (budgetReleased.compareAndSet(false, true) && outboundBudget != null) {
                outboundBudget.release(reservedBytes);
            }
        };
        Runnable task = () -> {
            if (deadlineNanos != 0L && deadlineNanos - System.nanoTime() <= 0L) {
                payload.release();
                if (releaseBudget != null) {
                    releaseBudget.run();
                }
                promise.tryFailure(new TimeoutException("Transport send deadline exceeded before EventLoop write"));
                return;
            }
            if (!channel.isActive()) {
                payload.release();
                if (releaseBudget != null) {
                    releaseBudget.run();
                }
                promise.tryFailure(new ClientDisconnectedException(remoteEndpoint));
                return;
            }
            int bodyLen = 1 + payload.readableBytes();
            ByteBuf header = channel.alloc().ioBuffer(5, 5);
            header.writeInt(bodyLen);
            header.writeByte(frameType);
            final AtomicInteger remaining = new AtomicInteger(2);
            final AtomicBoolean failed = new AtomicBoolean(false);
            ChannelFutureListener partListener = f -> {
                if (!f.isSuccess() && failed.compareAndSet(false, true)) {
                    if (releaseBudget != null) {
                        releaseBudget.run();
                    }
                    Throwable cause = f.cause() != null ? f.cause() : new IOException("Transport frame write failed");
                    promise.tryFailure(cause);
                    Sockets.closeOnFlushed(channel);
                    return;
                }
                if (remaining.decrementAndGet() == 0 && !failed.get()) {
                    if (releaseBudget != null) {
                        releaseBudget.run();
                    }
                    promise.trySuccess();
                }
            };
            ChannelPromise hdrPromise = channel.newPromise();
            hdrPromise.addListener(partListener);
            ChannelPromise bodyPromise = channel.newPromise();
            bodyPromise.addListener(partListener);
            channel.write(header, hdrPromise);
            channel.writeAndFlush(payload, bodyPromise);
        };
        if (channel.eventLoop().inEventLoop()) {
            task.run();
        } else {
            try {
                channel.eventLoop().execute(task);
            } catch (RuntimeException rejected) {
                payload.release();
                if (releaseBudget != null) {
                    releaseBudget.run();
                }
                promise.tryFailure(rejected);
            }
        }
    }

    @Override
    public ChannelFuture shutdownOutput() {
        if (channel instanceof DuplexChannel) {
            return ((DuplexChannel) channel).shutdownOutput();
        }
        return channel.close();
    }

    @Override
    public void setReceiveHandler(BiConsumer<TransportSession, ByteBuf> handler) {
        this.receiveHandler = handler;
    }

    // Resume after the physical egress handlers, at the first negotiated record decoder.
    void forwardLeftover(ByteBuf leftover) {
        if (leftover == null) {
            return;
        }
        ChannelPipeline pipeline = channel.pipeline();
        String first = isAdaptiveUdpNegotiated() ? "rssAdaptiveLength"
                : encrypted ? TransportPipeline.CORE_AEAD
                : compressed ? TransportPipeline.CORE_ZIP_DECODER : "coreFrameDecoder";
        String previous = null;
        for (String name : pipeline.names()) {
            if (first.equals(name)) {
                break;
            }
            previous = name;
        }
        ChannelHandlerContext ctx = previous == null ? null : pipeline.context(previous);
        if (ctx != null) {
            ctx.fireChannelRead(leftover);
        } else {
            pipeline.fireChannelRead(leftover);
        }
    }

    abstract static class InboundHandler extends SimpleChannelInboundHandler<ByteBuf> {
        final DefaultTransportSession session;

        InboundHandler(DefaultTransportSession session) {
            super(ByteBuf.class, false);
            this.session = session;
        }

        // Clients are ready before receiving frames. Servers publish readiness on the first known frame.
        void ensureReady() {
        }

        abstract BiConsumer<TransportSession, ByteBuf> fallbackHandler();

        @Override
        protected final void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
            if (!frame.isReadable()) {
                frame.release();
                return;
            }
            session.recordValidRx();
            byte type = frame.readByte();
            switch (type) {
                case TransportProtocol.FRAME_READY:
                    frame.release();
                    ensureReady();
                    break;
                case TransportProtocol.FRAME_DATA:
                    try {
                        ensureReady();
                        BiConsumer<TransportSession, ByteBuf> fallback = fallbackHandler();
                        BiConsumer<TransportSession, ByteBuf> handler = session.receiveHandler;
                        if (handler == null) {
                            handler = fallback;
                        }
                        if (handler != null) {
                            handler.accept(session, frame);
                        }
                    } finally {
                        ReferenceCountUtil.safeRelease(frame);
                    }
                    break;
                case TransportProtocol.FRAME_PING:
                case TransportProtocol.FRAME_PONG:
                    try {
                        ensureReady();
                        if (frame.readableBytes() >= 8) {
                            if (type == TransportProtocol.FRAME_PING) {
                                session.handlePing(frame.readLong());
                            } else {
                                session.handlePong(frame.readLong());
                            }
                        }
                    } finally {
                        frame.release();
                    }
                    break;
                default:
                    frame.release();
            }
        }
    }

    void markDisconnected() {
        connected = false;
        int leftover = localAwaitingResponses.getAndSet(0);
        if (leftover > 0 && nativeStreamChannel != null && nativeStreamChannel.session() != null) {
            for (int i = 0; i < leftover; i++) {
                nativeStreamChannel.session().decrementAwaitingPeerResponse();
            }
        }
    }

    @Override
    public <T> boolean hasAttr(AttributeKey<T> key) {
        return key != null && attrs.containsKey(key.name());
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T attr(AttributeKey<T> key) {
        return key == null ? null : (T) attrs.get(key.name());
    }

    @Override
    public <T> void attr(AttributeKey<T> key, T val) {
        if (key == null) {
            return;
        }
        if (val == null) {
            attrs.remove(key.name());
        } else {
            attrs.put(key.name(), val);
        }
    }

    @Override
    public void close() {
        markDisconnected();
        Sockets.closeOnFlushed(channel);
    }
}
