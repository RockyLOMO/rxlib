package org.rx.net.socks;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.cache.MemoryCache;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.Sockets;
import org.rx.net.dns.DnsQueryUpstream;
import org.rx.net.rss.tcp.RssUdpFirstSession;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.transport.core.path.UdpFirstProtocol;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Server-side native UDP exit relay for enhanced UDP-first normal UDP sessions
 * ({@link RssUdpFirstSession} with {@code isDatagramOnly() == true}, Item 04).
 *
 * <p>Decodes RFC1928 SOCKS5 UDP datagrams arriving over the UDP-first session (whether currently in
 * {@code UDP_ACTIVE} or {@code TCP_ACTIVE} UDP-over-TCP fallback), sends native UDP datagrams to target
 * endpoints with zero KCP/ARQ retransmission, and wraps replies back into RFC1928 frames sent over
 * {@link RssUdpFirstSession#sendNativeDatagram(ByteBuf, int)}.</p>
 */
@Slf4j
final class RssUdpFirstDatagramRelay {
    private static final int MAX_PENDING_BEFORE_BIND = 32;
    private static final int DEFAULT_IDLE_SECONDS = 120;

    private final SocksProxyServer server;
    private final SocksConfig config;
    private final RssUdpFirstSession session;
    private final EventLoop loop;
    private final int ttlMillis;
    private final boolean encrypted;
    private final long idleTimeoutNanos;

    private final ConcurrentMap<InetSocketAddress, SocksContext> routeMap =
            MemoryCache.<InetSocketAddress, SocksContext>rootBuilder().maximumSize(256).build().asMap();
    private final ConcurrentMap<InetSocketAddress, InetSocketAddress> resolvedTargets =
            MemoryCache.<InetSocketAddress, InetSocketAddress>rootBuilder().maximumSize(256).build().asMap();
    private final ConcurrentMap<InetSocketAddress, SocksContext> responseCtxMap =
            MemoryCache.<InetSocketAddress, SocksContext>rootBuilder().maximumSize(256).build().asMap();
    private final Deque<ByteBuf> pendingBeforeBind = new ArrayDeque<>();

    private Channel outboundChannel;
    private ScheduledFuture<?> idleTimer;
    private long lastActivityNanos = System.nanoTime();
    private boolean closed;

    RssUdpFirstDatagramRelay(SocksProxyServer server, RssUdpFirstSession session) {
        this.server = server;
        this.config = server.getConfig();
        this.session = session;
        this.loop = session.eventLoop();
        this.ttlMillis = RssUdpFirstSession.defaultDatagramTtlMillis(session.profile());
        this.encrypted = (session.securityFlags() & UdpFirstProtocol.FLAG_AEAD) != 0;
        int cfgIdle = config.getUdpReadTimeoutSeconds();
        int idleSec = (cfgIdle <= 0 || cfgIdle == SocksConfig.DEF_UDP_READ_TIMEOUT_SECONDS)
                ? DEFAULT_IDLE_SECONDS : cfgIdle;
        this.idleTimeoutNanos = TimeUnit.SECONDS.toNanos(idleSec);

        session.setNativeDatagramListener(this::onClientDatagram);
        session.channel().closeFuture().addListener(f -> closeOnLoop());

        bindOutboundSocket();
        long checkSec = Math.max(1L, Math.min(15L, idleSec / 2L));
        this.idleTimer = loop.scheduleAtFixedRate(this::checkIdle, checkSec, checkSec, TimeUnit.SECONDS);
    }

    private void bindOutboundSocket() {
        Bootstrap b = new Bootstrap()
                .group(loop)
                .channel(Sockets.udpChannelClass())
                .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65536))
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new NativeOutboundResponseHandler());
                    }
                });
        b.bind(0).addListener((ChannelFutureListener) f -> {
            if (closed) {
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
                return;
            }
            if (!f.isSuccess()) {
                log.warn("socks5[{}] UDP-first datagram relay outbound bind failed for session={}",
                        config.getListenPort(), session.sessionId(), f.cause());
                session.close();
                return;
            }
            this.outboundChannel = f.channel();
            flushPendingBeforeBind();
        });
    }

    private void checkIdle() {
        if (closed) {
            return;
        }
        if (System.nanoTime() - lastActivityNanos >= idleTimeoutNanos) {
            session.close();
        }
    }

    private void flushPendingBeforeBind() {
        ByteBuf buf;
        while ((buf = pendingBeforeBind.pollFirst()) != null) {
            if (closed) {
                buf.release();
                continue;
            }
            processClientDatagram(buf);
        }
    }

    /** Called on {@code session.eventLoop()}; takes ownership of {@code inBuf}. */
    private void onClientDatagram(ByteBuf inBuf) {
        if (closed || inBuf == null) {
            if (inBuf != null) {
                inBuf.release();
            }
            return;
        }
        lastActivityNanos = System.nanoTime();
        if (outboundChannel == null) {
            if (pendingBeforeBind.size() >= MAX_PENDING_BEFORE_BIND) {
                inBuf.release();
                DiagnosticMetrics.record("socks.udp.drop.count", 1D, "reason=bind-pending-overflow,path=udp-first");
                return;
            }
            pendingBeforeBind.addLast(inBuf);
            return;
        }
        processClientDatagram(inBuf);
    }

    private void processClientDatagram(ByteBuf inBuf) {
        try {
            if (closed || !UdpManager.isValidSocks5UdpPacket(inBuf)) {
                DiagnosticMetrics.record("socks.udp.drop.count", 1D, "reason=invalid-header,path=udp-first");
                return;
            }
            InetSocketAddress dstEp = UdpManager.socks5Decode(inBuf);
            if (config.requiresUdpCipher(dstEp.getPort()) && !encrypted) {
                DiagnosticMetrics.record("socks.udp.drop.count", 1D, "reason=cipher-required,path=udp-first");
                return;
            }
            SocksContext cached = routeMap.get(dstEp);
            if (cached != null) {
                forwardToRoute(cached, dstEp, inBuf);
                return;
            }
            InetSocketAddress clientOrigin = session.primaryUdpPeer();
            if (clientOrigin == null) {
                clientOrigin = session.channel().remoteAddress() instanceof InetSocketAddress
                        ? (InetSocketAddress) session.channel().remoteAddress()
                        : new InetSocketAddress("127.0.0.1", 0);
            }
            final SocksContext routeCtx = SocksContext.getCtx(clientOrigin, dstEp);
            SocksUserTraffic.attachFromChannel(routeCtx, session.channel());
            final ByteBuf payloadCopy = inBuf.retainedSlice();
            boolean submitted = Sockets.scheduler().tryExecute(() -> {
                Throwable err = null;
                try {
                    server.publishEvent(server.onUdpRoute, routeCtx);
                } catch (Throwable ex) {
                    err = ex;
                }
                final Throwable finalErr = err;
                loop.execute(() -> {
                    try {
                        if (closed || finalErr != null || routeCtx.getUpstream() == null) {
                            return;
                        }
                        SocksContext existing = routeMap.putIfAbsent(dstEp, routeCtx);
                        SocksContext effective = existing != null ? existing : routeCtx;
                        forwardToRoute(effective, dstEp, payloadCopy);
                    } finally {
                        payloadCopy.release();
                    }
                });
            });
            if (!submitted) {
                payloadCopy.release();
            }
        } catch (Throwable ex) {
            log.debug("socks5[{}] UDP-first datagram relay drop malformed packet: {}",
                    config.getListenPort(), ex.toString());
        } finally {
            inBuf.release();
        }
    }

    private void forwardToRoute(SocksContext sc, InetSocketAddress dstEp, ByteBuf payload) {
        if (closed || outboundChannel == null || !outboundChannel.isActive()) {
            return;
        }
        Upstream upstream = sc.getUpstream();
        if (upstream == null) {
            return;
        }
        int payloadLen = payload.readableBytes();
        if (upstream instanceof DnsQueryUpstream) {
            SocksUserTraffic.recordWrite(session.channel(), sc, payloadLen, 1L);
            ((DnsQueryUpstream) upstream).query(outboundChannel, payload, false, reply -> {
                if (closed) {
                    reply.release();
                    return;
                }
                ByteBuf encoded = UdpManager.socks5Encode(reply, dstEp);
                try {
                    SocksUserTraffic.recordRead(session.channel(), sc, encoded.readableBytes(), 1L);
                    session.sendNativeDatagram(encoded, ttlMillis);
                } finally {
                    encoded.release();
                }
            });
            return;
        }

        InetSocketAddress target = upstream.getDestination();
        if (target == null) {
            return;
        }
        if (!target.isUnresolved()) {
            sendNativeOutbound(sc, target, payload);
            return;
        }
        InetSocketAddress cachedResolved = resolvedTargets.get(target);
        if (cachedResolved != null) {
            sendNativeOutbound(sc, cachedResolved, payload);
            return;
        }
        final ByteBuf copy = payload.retainedSlice();
        Sockets.resolveUdpEndpointAsync(target, config).whenCompleteAsync((resolved, error) -> {
            try {
                if (closed || error != null || resolved == null || resolved.isUnresolved()) {
                    return;
                }
                resolvedTargets.putIfAbsent(target, resolved);
                sendNativeOutbound(sc, resolved, copy);
            } finally {
                copy.release();
            }
        }, loop);
    }

    private void sendNativeOutbound(SocksContext sc, InetSocketAddress target, ByteBuf payload) {
        Channel out = outboundChannel;
        if (closed || out == null || !out.isActive()) {
            return;
        }
        responseCtxMap.putIfAbsent(target, sc);
        int len = payload.readableBytes();
        SocksUserTraffic.recordWrite(session.channel(), sc, len, 1L);
        out.writeAndFlush(new DatagramPacket(payload.retainedSlice(), target));
    }

    private void closeOnLoop() {
        if (loop.inEventLoop()) {
            closeInternal();
        } else {
            try {
                loop.execute(this::closeInternal);
            } catch (RuntimeException ignored) {
                closeInternal();
            }
        }
    }

    private void closeInternal() {
        if (closed) {
            return;
        }
        closed = true;
        ScheduledFuture<?> t = idleTimer;
        idleTimer = null;
        if (t != null) {
            t.cancel(false);
        }
        ByteBuf pending;
        while ((pending = pendingBeforeBind.pollFirst()) != null) {
            pending.release();
        }
        Channel out = outboundChannel;
        outboundChannel = null;
        if (out != null && out.isOpen()) {
            out.close();
        }
        routeMap.clear();
        resolvedTargets.clear();
        responseCtxMap.clear();
    }

    private final class NativeOutboundResponseHandler extends SimpleChannelInboundHandler<DatagramPacket> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket in) {
            if (closed || session.isClosed()) {
                return;
            }
            lastActivityNanos = System.nanoTime();
            InetSocketAddress sender = in.sender();
            if (sender == null) {
                return;
            }
            SocksContext sc = responseCtxMap.get(sender);
            ByteBuf encoded = UdpManager.socks5Encode(in.content().retain(), sender);
            try {
                SocksUserTraffic.recordRead(session.channel(), sc, encoded.readableBytes(), 1L);
                session.sendNativeDatagram(encoded, ttlMillis);
            } finally {
                encoded.release();
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("socks5[{}] UDP-first outbound relay error: {}", config.getListenPort(), cause.toString());
        }
    }
}
