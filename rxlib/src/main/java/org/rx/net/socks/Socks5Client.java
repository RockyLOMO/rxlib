package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.socksx.v5.Socks5CommandType;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Delegate;
import org.rx.core.Disposable;
import org.rx.core.EventPublisher;
import org.rx.core.NEventArgs;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;
import org.rx.net.support.EndpointTracer;
import java.net.InetSocketAddress;
import org.rx.util.function.BiAction;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;

/**
 * SOCKS5 client that supports both CONNECT (TCP proxy) and UDP_ASSOCIATE (UDP relay) commands.
 *
 * <p>Usage – CONNECT:
 * <pre>{@code
 * Socks5Client client = new Socks5Client(AuthenticEndpoint.valueOf("user:pass@proxy:1080"));
 * client.connect(org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 80))
 *       .addListener(f -> {
 *           Channel ch = (Channel) ((Future<?>) f).getNow();
 *           ch.writeAndFlush(Unpooled.copiedBuffer("GET / HTTP/1.0\r\n\r\n", CharsetUtil.UTF_8));
 *       });
 * }</pre>
 *
 * <p>Usage – UDP_ASSOCIATE:
 * <pre>{@code
 * client.udpAssociateAsync().thenAccept(session -> {
 *     session.onReceive.add((s, e) -> {
 *         DatagramPacket pkt = e.getValue();
 *         // pkt.sender() is the decoded SOCKS5 source; pkt.content() is the payload (must be released)
 *     });
 *     session.send(org.rx.net.Sockets.newUnresolvedEndpoint("8.8.8.8", 53), dnsQueryBuf);
 * });
 * }</pre>
 */
@Slf4j
public class Socks5Client extends Disposable {

    // -------------------------------------------------------------------------
    // Socks5UdpSession
    // -------------------------------------------------------------------------

    /**
     * Active UDP relay session returned by {@link #udpAssociateAsync()}.
     *
     * <p>Wraps:
     * <ul>
     *   <li>{@code tcpControl} – the TCP channel kept alive so the proxy maintains the relay</li>
     *   <li>{@code udpRelay}   – the local UDP channel used to send/receive datagrams; never {@code null}</li>
     * </ul>
     *
     * <p>The two channels share a lifecycle: closing either one closes the other.
     * Call {@link #close()} to tear down both.
     */
    public static class Socks5UdpSession extends Disposable implements EventPublisher<Socks5UdpSession> {

        static final AttributeKey<Socks5UdpSession> ATTR = AttributeKey.valueOf("socks5UdpSession");

        @Getter
        final Channel tcpControl;
        /** Local UDP channel for send/receive – always non-null. */
        @Getter
        final Channel udpRelay;
        /** The address of the SOCKS5 proxy's UDP relay endpoint (resolved from the proxy response). */
        @Getter
        final InetSocketAddress relayAddress;
        final boolean closeUdpRelayOnDispose;

        /**
         * Fired asynchronously. Each listener owns one reference and must release it even on failure.
         * The {@link DatagramPacket} value has:
         * <ul>
         *   <li>{@code sender()} – the decoded SOCKS5 source address (original sender)</li>
         *   <li>{@code content()} – the application payload (caller must {@code release()} it)</li>
         * </ul>
         */
        public final Delegate<Socks5UdpSession, NEventArgs<DatagramPacket>> onReceive = Delegate.create();

        Socks5UdpSession(Channel tcpControl, @NonNull Channel udpRelay, InetSocketAddress relayAddress, boolean closeUdpRelayOnDispose) {
            this.tcpControl = tcpControl;
            this.udpRelay = udpRelay;
            this.relayAddress = relayAddress;
            this.closeUdpRelayOnDispose = closeUdpRelayOnDispose;
        }

        /**
         * Sends a UDP datagram to {@code destination} via the SOCKS5 relay.
         * A SOCKS5 UDP header is prepended automatically. The {@code payload} reference
         * count is transferred to the datagram; do not use it after this call.
         */
        public ChannelFuture send(@NonNull InetSocketAddress destination, @NonNull ByteBuf payload) {
            CompositeByteBuf packet = UdpManager.socks5Encode(payload, destination);
            return udpRelay.writeAndFlush(new DatagramPacket(packet, relayAddress));
        }

        @Override
        public @NonNull org.rx.core.ThreadPool asyncScheduler() {
            return Sockets.scheduler();
        }

        @Override
        protected void dispose() {
            Sockets.closeOnFlushed(tcpControl);
            if (closeUdpRelayOnDispose) {
                Sockets.closeOnFlushed(udpRelay);
            }
        }
    }

    public static class Socks5UdpLease extends Disposable {
        @Getter
        final Channel tcpControl;
        @Getter
        final InetSocketAddress relayAddress;
        @Getter
        final int relayPort;
        private volatile long lastActiveAtMillis;

        Socks5UdpLease(Channel tcpControl, InetSocketAddress relayAddress) {
            this.tcpControl = tcpControl;
            this.relayAddress = relayAddress;
            this.relayPort = relayAddress.getPort();
            this.lastActiveAtMillis = System.currentTimeMillis();
        }

        public long getLastActiveAtMillis() {
            return lastActiveAtMillis;
        }

        public void touch() {
            this.lastActiveAtMillis = System.currentTimeMillis();
        }

        @Override
        protected void dispose() {
            Sockets.closeOnFlushed(tcpControl);
        }
    }

    // -------------------------------------------------------------------------
    // UdpResponseHandler – sharable inbound handler for the local UDP channel
    // -------------------------------------------------------------------------

    @ChannelHandler.Sharable
    static class UdpResponseHandler extends SimpleChannelInboundHandler<DatagramPacket> {

        static final UdpResponseHandler DEFAULT = new UdpResponseHandler();

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
            Socks5UdpSession session = ctx.channel().attr(Socks5UdpSession.ATTR).get();
            if (session == null || session.onReceive.isEmpty()) {
                return;
            }
            ByteBuf content = msg.content();
            InetSocketAddress src = UdpManager.socks5Decode(content);
            InetSocketAddress recipient = msg.recipient();
            content.retain();
            try {
                session.asyncScheduler().tryRunAsync(() -> session.onReceive.invokeEach(session,
                        () -> new NEventArgs<>(new DatagramPacket(content.retainedDuplicate(), recipient, src))))
                        .whenComplete((v, error) -> {
                            content.release();
                            if (error != null) {
                                log.warn("socks5 UDP receive callback failed", error);
                            }
                        });
            } catch (Throwable error) {
                content.release();
                throw error;
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warn("socks5 UDP response error", cause);
        }
    }

    // -------------------------------------------------------------------------
    // Socks5Client
    // -------------------------------------------------------------------------

    private final AuthenticEndpoint proxyServer;
    private final SocketConfig config;

    public Socks5Client(@NonNull AuthenticEndpoint proxyServer) {
        this(proxyServer, null);
    }

    public Socks5Client(@NonNull AuthenticEndpoint proxyServer, SocketConfig config) {
        this.proxyServer = proxyServer;
        this.config = config != null ? config : SocketConfig.EMPTY;
    }

    /**
     * Establishes a TCP tunnel through the SOCKS5 proxy using the CONNECT command.
     *
     * @param destination the host/port to connect to through the proxy
     * @return a future that completes (with the ready {@link Channel}) after the SOCKS5 handshake
     */
    public Future<Channel> connect(@NonNull InetSocketAddress destination) {
        return connect(destination, null);
    }

    /**
     * Establishes a TCP tunnel through the SOCKS5 proxy.
     * {@code initChannel} is invoked on the channel before the proxy handshake begins,
     * allowing additional handlers to be appended to the pipeline.
     *
     * @param destination  the host/port to tunnel to
     * @param initChannel  optional extra pipeline setup (may be {@code null})
     * @return a future that completes with the ready {@link Channel} after the SOCKS5 handshake
     */
    public Future<Channel> connect(@NonNull InetSocketAddress destination, BiAction<Channel> initChannel) {
        checkNotClosed();
        Socks5ClientHandler handler = createHandler(Socks5CommandType.CONNECT);
        Sockets.bootstrap(config, proxyServer.getConnectEndpoint(), ch -> {
            Sockets.addTcpClientHandler(ch, config, proxyServer.getInetEndpoint());
            ch.pipeline().addLast(handler);
            if (initChannel != null) {
                initChannel.accept(ch);
            }
        }).connect(destination);
        return handler.connectFuture();
    }

    public CompletableFuture<Socks5UdpLease> udpAssociateLeaseAsync(InetSocketAddress source) {
        return udpAssociateLeaseAsync(source, null, 0L);
    }

    public CompletableFuture<Socks5UdpLease> udpAssociateLeaseAsync(InetSocketAddress source, long timeoutMillis) {
        return udpAssociateLeaseAsync(source, null, timeoutMillis);
    }

    public CompletableFuture<Socks5UdpLease> udpAssociateLeaseAsync() {
        return udpAssociateLeaseAsync(null, null, 0L);
    }

    public CompletableFuture<Socks5UdpLease> udpAssociateLeaseAsync(long timeoutMillis) {
        return udpAssociateLeaseAsync(null, null, timeoutMillis);
    }

    /**
     * Sends a UDP_ASSOCIATE request to the SOCKS5 proxy and automatically creates a
     * local UDP channel.  Returns a session object that can send/receive UDP datagrams
     * through the relay.
     *
     * <p>The returned future completes once the proxy has acknowledged the association
     * and the local UDP channel is bound.  The caller should set up
     * {@link Socks5UdpSession#onReceive} listeners before or immediately after receiving
     * the session.
     *
     * @return a future resolving to a live {@link Socks5UdpSession}
     */
    public CompletableFuture<Socks5UdpSession> udpAssociateAsync() {
        return udpAssociateAsync((Channel) null);
    }

    /**
     * Sends a UDP_ASSOCIATE request to the SOCKS5 proxy using a caller-supplied UDP channel.
     *
     * <p>Use this overload when the caller already owns a bound UDP channel (e.g. the local
     * relay channel in {@code SocksUdpUpstream}) and wishes to reuse it.  The supplied
     * {@code udpChannel} is stored directly in {@link Socks5UdpSession#udpRelay} so the
     * session is always non-null — no internal channel is created.
     *
     * <p>Lifecycle note: the caller is responsible for the {@code udpChannel}; the session
     * will still close the TCP control channel when disposed, but will NOT close the
     * externally-supplied UDP channel automatically.
     *
     * @param udpChannel an already-bound UDP {@link Channel} to use for sending/receiving,
     *                   or {@code null} to let the session create one internally
     * @return a future resolving to a live {@link Socks5UdpSession}
     */
    public CompletableFuture<Socks5UdpSession> udpAssociateAsync(Channel udpChannel) {
        checkNotClosed();
        InetSocketAddress srcAddress = udpChannel != null ? (InetSocketAddress) udpChannel.localAddress() : null;
        InetSocketAddress originRemoteAddress = udpChannel != null ? udpChannel.attr(UdpRelayAttributes.ATTR_CLIENT_ORIGIN_ADDR).get() : null;
        CompletableFuture<Socks5UdpLease> leaseFuture = udpAssociateLeaseAsync(srcAddress, originRemoteAddress, 0L);
        CompletableFuture<Socks5UdpSession> result = new CompletableFuture<Socks5UdpSession>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    leaseFuture.cancel(mayInterruptIfRunning);
                }
                return cancelled;
            }
        };
        leaseFuture.whenComplete((lease, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            if (result.isDone()) {
                lease.close();
                return;
            }
            try {
                if (udpChannel != null) {
                    Socks5UdpSession session = new Socks5UdpSession(lease.getTcpControl(), udpChannel, lease.getRelayAddress(), false);
                    if (!result.complete(session)) {
                        session.close();
                        return;
                    }
                    udpChannel.attr(Socks5UdpSession.ATTR).set(session);
                    lease.getTcpControl().closeFuture().addListener(x -> session.close());
                    return;
                }

                Sockets.udpBootstrap(config, udpCh -> udpCh.pipeline().addLast(UdpResponseHandler.DEFAULT))
                        .bind(0).addListener((ChannelFutureListener) f -> {
                            if (!f.isSuccess()) {
                                result.completeExceptionally(f.cause());
                                lease.close();
                                return;
                            }
                            Channel newUdpRelay = f.channel();
                            if (result.isDone()) {
                                Sockets.closeOnFlushed(newUdpRelay);
                                lease.close();
                                return;
                            }
                            Socks5UdpSession session = new Socks5UdpSession(lease.getTcpControl(), newUdpRelay, lease.getRelayAddress(), true);
                            if (!result.complete(session)) {
                                session.close();
                                return;
                            }
                            newUdpRelay.attr(Socks5UdpSession.ATTR).set(session);
                            lease.getTcpControl().closeFuture().addListener(x -> {
                                if (newUdpRelay.isOpen()) {
                                    newUdpRelay.close();
                                }
                            });
                            newUdpRelay.closeFuture().addListener(x -> {
                                if (lease.getTcpControl().isOpen()) {
                                    lease.getTcpControl().close();
                                }
                            });
                        });
            } catch (Throwable t) {
                lease.close();
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private CompletableFuture<Socks5UdpLease> udpAssociateLeaseAsync(InetSocketAddress srcAddress,
                                                                     InetSocketAddress originRemoteAddress,
                                                                     long timeoutMillis) {
        checkNotClosed();
        final java.util.concurrent.atomic.AtomicReference<Channel> channelRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<ChannelFuture> connectFutureRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean aborted = new java.util.concurrent.atomic.AtomicBoolean();

        final Runnable abortConnect = () -> {
            if (aborted.compareAndSet(false, true)) {
                ChannelFuture cf = connectFutureRef.get();
                if (cf != null) {
                    cf.cancel(false);
                    Channel ch = cf.channel();
                    if (ch != null && ch.isOpen()) {
                        // Direct close(): ProxyHandler buffers writeAndFlush(EMPTY_BUFFER) during an in-flight handshake.
                        ch.close();
                    }
                }
                Channel ch = channelRef.get();
                if (ch != null && ch.isOpen()) {
                    ch.close();
                }
            }
        };

        final CompletableFuture<Socks5UdpLease> result = new CompletableFuture<Socks5UdpLease>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    abortConnect.run();
                }
                return cancelled;
            }
        };
        Socks5ClientHandler handler = createHandler(Socks5CommandType.UDP_ASSOCIATE);
        if (timeoutMillis > 0L) {
            handler.setConnectTimeoutMillis(timeoutMillis);
        }

        // When a caller-supplied channel is provided, tell the handler the source address
        // (the channel's local address) so the proxy can register the correct client endpoint.
        if (srcAddress != null) {
            handler.setSrcAddress(srcAddress);
        }

        // Set callback BEFORE connect() so there is no race with the handshake.
        handler.setHandshakeCallback(() -> {
            Channel tcpControl = handler.getChannel();
            if (tcpControl == null) {
                tcpControl = channelRef.get();
            }
            try {
                if (aborted.get() || result.isCompletedExceptionally()) {
                    if (tcpControl != null && tcpControl.isOpen()) {
                        tcpControl.close();
                    }
                    return;
                }
                InetSocketAddress bindAddr = handler.getBindAddress();
                InetSocketAddress relayAddr = validateRelayAddress(resolveRelayAddress(bindAddr, tcpControl.remoteAddress()));
                log.debug("socks5 UDP_ASSOCIATE relay address: {}", relayAddr);
                Socks5UdpLease lease = new Socks5UdpLease(tcpControl, relayAddr);
                // Ownership boundary: producer confirms handoff via complete(lease); only destroy if rejected.
                if (!result.complete(lease)) {
                    lease.close();
                }
            } catch (Throwable t) {
                if (tcpControl != null && tcpControl.isOpen() && (aborted.get() || result.completeExceptionally(t) || result.isCompletedExceptionally())) {
                    tcpControl.close();
                } else {
                    result.completeExceptionally(t);
                }
            }
        });

        // For UDP_ASSOCIATE the actual SOCKS5 command destination is 0.0.0.0:0 (set inside
        // sendCommand()).  We pass the proxy address as the bootstrap "destination" so
        // ProxyHandler connects to the right server; the destination value is ignored by
        // sendCommand() when commandType == UDP_ASSOCIATE.
        ChannelFuture cf = Sockets.bootstrap(config, proxyServer.getConnectEndpoint(), ch -> {
            channelRef.set(ch);
            if (aborted.get() || result.isCompletedExceptionally()) {
                if (ch.isOpen()) {
                    ch.close();
                }
                return;
            }
            Sockets.addTcpClientHandler(ch, config, proxyServer.getInetEndpoint());
            String trafficUser = proxyServer.getParameters().get(SocksConnectionTagRegistry.PARAM_NAME);
            if (trafficUser != null) {
                // 仅用于内部 RSS 链路的统计身份回绑。
                SocksConnectionTagRegistry.bindOnActive(ch, trafficUser);
            }
            if (originRemoteAddress != null) {
                ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelActive(ChannelHandlerContext ctx) throws Exception {
                        Sockets.setOriginRemoteAddress(ctx.channel(), originRemoteAddress);
                        EndpointTracer.TCP.link(originRemoteAddress, ctx.channel());
                        ctx.pipeline().remove(this);
                        super.channelActive(ctx);
                    }
                });
            }
            ch.pipeline().addLast(handler);
        }).connect(proxyServer.getConnectEndpoint());
        connectFutureRef.set(cf);
        if (aborted.get() || result.isCompletedExceptionally()) {
            cf.cancel(false);
            if (cf.channel() != null && cf.channel().isOpen()) {
                cf.channel().close();
            }
        }
        cf.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                if (aborted.get() || result.completeExceptionally(f.cause()) || result.isCompletedExceptionally()) {
                    if (f.channel() != null && f.channel().isOpen()) {
                        f.channel().close();
                    }
                }
            } else if (aborted.get() || result.isCompletedExceptionally()) {
                // Only close on abort/cancel/failure — NEVER close if handshake already succeeded normally!
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
            }
        });
        handler.connectFuture().addListener(f -> {
            if (!f.isSuccess()) {
                if (aborted.get() || result.completeExceptionally(f.cause()) || result.isCompletedExceptionally()) {
                    Channel ch = handler.getChannel();
                    if (ch == null) {
                        ch = channelRef.get();
                    }
                    if (ch != null && ch.isOpen()) {
                        ch.close();
                    }
                }
            }
        });

        return result;
    }

    @Override
    protected void dispose() {
        // The client itself holds no channels; each connect()/udpAssociateAsync() call
        // creates independent channels that are managed by their futures / sessions.
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private Socks5ClientHandler createHandler(Socks5CommandType commandType) {
        return new Socks5ClientHandler(
                proxyServer.getConnectEndpoint(),
                proxyServer.getUsername(),
                proxyServer.getPassword(),
                commandType);
    }

    /**
     * If the proxy replied with a wildcard bind address (e.g. {@code 0.0.0.0}), use the
     * proxy server's own IP together with the returned port; otherwise use the address as-is.
     */
    InetSocketAddress resolveRelayAddress(InetSocketAddress bindAddr, SocketAddress connectedRemoteAddress) {
        if (bindAddr == null) {
            return null;
        }

        if (bindAddr.getAddress() != null && bindAddr.getAddress().isAnyLocalAddress()) {
            InetSocketAddress actualRemote = connectedRemoteAddress instanceof InetSocketAddress
                    ? (InetSocketAddress) connectedRemoteAddress : null;
            if (actualRemote != null && actualRemote.getAddress() != null) {
                return new InetSocketAddress(actualRemote.getAddress(), bindAddr.getPort());
            }

            InetSocketAddress proxyAddress = proxyServer.getInetEndpoint();
            if (proxyAddress != null && proxyAddress.getAddress() != null) {
                return new InetSocketAddress(proxyAddress.getAddress(), bindAddr.getPort());
            }
        }
        return bindAddr;
    }

    private InetSocketAddress validateRelayAddress(InetSocketAddress relayAddr) {
        if (relayAddr == null) {
            throw new IllegalStateException("SOCKS5 UDP relay address is null");
        }
        if (relayAddr.getPort() <= 0) {
            throw new IllegalStateException("SOCKS5 UDP relay port invalid: " + relayAddr);
        }
        if (relayAddr.getAddress() == null || relayAddr.getAddress().isAnyLocalAddress()) {
            throw new IllegalStateException("SOCKS5 UDP relay address unresolved or wildcard: " + relayAddr);
        }
        return relayAddr;
    }
}
