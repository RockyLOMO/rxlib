package org.rx.net.socks;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.socksx.v5.Socks5CommandRequestDecoder;
import io.netty.handler.codec.socksx.v5.Socks5ServerEncoder;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.EgressCodec;
import org.rx.net.Sockets;
import org.rx.net.rss.tcp.AdaptiveUdpPort;
import org.rx.net.rss.tcp.RssUdpFirstChannel;
import org.rx.net.rss.tcp.RssUdpFirstSession;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * Server-side UDP-first session demultiplexer and on-demand TCP fallback attach hub owned by {@link SocksProxyServer}.
 *
 * <p>Intercepts {@code RXU3} (Wire v3) datagrams directly on {@link AdaptiveUdpPort}, {@link RssFixedUdpEntry}
 * (for {@code udp2raw}), and an optional auxiliary UDP listener on {@code listenPort} (when {@code dailyPortFirst}
 * differs from {@code listenPort}), creating independent {@link RssUdpFirstSession} instances with zero TCP sockets
 * while UDP is healthy.</p>
 */
@Slf4j
final class RssUdpFirstHub implements AutoCloseable {
    static final String TCP_ATTACH_HANDLER = "rxRssUdpFirstTcpAttach";
    private static final int MAX_SESSIONS = Math.max(64, Integer.getInteger("app.rss.udpfirst.maxSessions", 16_384));

    private final SocksProxyServer server;
    private final SocksConfig config;
    private final ConcurrentMap<Long, RssUdpFirstSession> sessions = new ConcurrentHashMap<>();
    private final Channel auxiliaryUdpChannel;
    private volatile Consumer<RssUdpFirstSession> datagramSessionHandler;
    private volatile boolean closed;

    private static final class AuthLookupResult {
        final byte[] secret;
        final AuthResult authResult;

        AuthLookupResult(byte[] secret, AuthResult authResult) {
            this.secret = secret;
            this.authResult = authResult;
        }
    }

    RssUdpFirstHub(SocksProxyServer server) {
        this.server = server;
        this.config = server.getConfig();

        AdaptiveUdpPort adaptivePort = server.getAdaptivePort();
        if (adaptivePort != null) {
            adaptivePort.setRawPacketInterceptor(this::onAdaptiveUdpPacket);
            adaptivePort.setRawReadCompleteListener(ch -> onIngressReadComplete());
        }
        UdpRelayGroupManager groupMgr = server.getUdpRelayGroupManager();
        if (groupMgr != null && groupMgr.getFixedChannel() != null) {
            groupMgr.getFixedEntry().setUdpFirstInterceptor(this::onFixedUdpPacket);
            groupMgr.getFixedEntry().setUdpFirstReadCompleteListener(ctx -> onIngressReadComplete());
        }

        Channel aux = null;
        if (server.tcpChannels != null && !server.tcpChannels.isEmpty()
                && server.tcpChannels.get(0).localAddress() instanceof InetSocketAddress) {
            InetSocketAddress listen = (InetSocketAddress) server.tcpChannels.get(0).localAddress();
            int listenPort = listen.getPort();
            boolean coveredByAdaptive = adaptivePort != null
                    && (adaptivePort.port() == listenPort || adaptivePort.aliasPort() == listenPort);
            boolean coveredByFixed = groupMgr != null && groupMgr.getFixedChannel() != null
                    && config.getFixedUdpPort() == listenPort;
            if (!coveredByAdaptive && !coveredByFixed && listenPort > 0) {
                try {
                    Bootstrap b = Sockets.configureUdpRecvBatching(new Bootstrap()
                            .group(Sockets.reactor(Sockets.ReactorNames.SHARED_UDP, false))
                            .channel(Sockets.udpChannelClass())
                            .option(ChannelOption.SO_REUSEADDR, false)
                            .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                            .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024), 2048)
                            .handler(new ChannelInitializer<Channel>() {
                                @Override
                                protected void initChannel(Channel ch) {
                                    ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                                            onAdaptiveUdpPacket(ctx.channel(), packet);
                                        }

                                        @Override
                                        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
                                            onIngressReadComplete();
                                            super.channelReadComplete(ctx);
                                        }

                                        @Override
                                        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                            onIngressReadComplete();
                                            super.channelInactive(ctx);
                                        }
                                    });
                                }
                            });
                    aux = b.bind(listen).syncUninterruptibly().channel();
                } catch (Throwable e) {
                    log.debug("socks5[{}] auxiliary UDP-first listener on {} unavailable: {}",
                            listenPort, listen, e.toString());
                }
            }
        }
        this.auxiliaryUdpChannel = aux;
    }

    void setDatagramSessionHandler(Consumer<RssUdpFirstSession> handler) {
        this.datagramSessionHandler = handler;
    }

    int activeSessionCount() {
        return sessions.size();
    }

    RssUdpFirstSession findSession(long sessionId) {
        return sessions.get(sessionId);
    }

    void installTcpFallbackAttachHandler(Channel tcpChannel) {
        if (closed) {
            return;
        }
        ChannelPipeline p = tcpChannel.pipeline();
        if (p.get(TCP_ATTACH_HANDLER) != null) {
            return;
        }
        TcpFallbackAttachHandler handler = new TcpFallbackAttachHandler();
        if (p.context(TransportCoreCarrier.HANDLER_NAME) != null) {
            p.addBefore(TransportCoreCarrier.HANDLER_NAME, TCP_ATTACH_HANDLER, handler);
        } else if (p.context(EgressCodec.INNER_ANCHOR) != null) {
            p.addAfter(EgressCodec.INNER_ANCHOR, TCP_ATTACH_HANDLER, handler);
        } else if (p.context(EgressCodec.AUTO_DETECTOR_NAME) != null) {
            p.addAfter(EgressCodec.AUTO_DETECTOR_NAME, TCP_ATTACH_HANDLER, handler);
        } else {
            p.addLast(TCP_ATTACH_HANDLER, handler);
        }
    }

    // ---- UDP ingress hooks ----

    /**
     * Hook for {@link AdaptiveUdpPort} and {@code auxiliaryUdpChannel} (caller uses SimpleChannelInboundHandler
     * and auto-releases {@code packet}; NEVER release {@code packet} here).
     */
    private boolean onAdaptiveUdpPacket(Channel ingressChannel, DatagramPacket packet) {
        if (closed) {
            return false;
        }
        return dispatchUdpDatagram(ingressChannel, packet);
    }

    /**
     * Hook for {@link RssFixedUdpEntry} (ChannelInboundHandlerAdapter does NOT auto-release {@code packet}:
     * release {@code packet} strictly when returning {@code true}).
     */
    private boolean onFixedUdpPacket(ChannelHandlerContext ctx, DatagramPacket packet) {
        if (closed) {
            return false;
        }
        boolean consumed = dispatchUdpDatagram(ctx.channel(), packet);
        if (consumed) {
            packet.release();
        }
        return consumed;
    }

    private void onIngressReadComplete() {
        RssNativeHub nativeHub = server.getNativeHub();
        if (nativeHub != null) {
            nativeHub.onIngressReadComplete();
        }
    }

    private boolean dispatchUdpDatagram(Channel ingressChannel, DatagramPacket packet) {
        RssNativeHub nativeHub = server.getNativeHub();
        if (nativeHub != null && nativeHub.dispatchUdpDatagram(ingressChannel, packet, true)) {
            return true;
        }
        ByteBuf data = packet.content();
        int readable = data.readableBytes();
        if (readable < 6) {
            return false;
        }
        int pos = data.readerIndex();
        int first4 = data.getInt(pos);
        if (first4 == UdpFirstProtocol.MAGIC
                && data.getUnsignedByte(pos + 4) == UdpFirstProtocol.VERSION
                && data.getUnsignedByte(pos + 5) == UdpFirstProtocol.PKT_HELLO) {
            handleUdpHello(ingressChannel, packet.sender(), data);
            return true;
        }
        int ver = (data.getUnsignedByte(pos) >>> 4) & 0x0F;
        if (ver == UdpFirstProtocol.VERSION && readable >= UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES) {
            long sessionId = data.getLong(pos + 2);
            RssUdpFirstSession session = sessions.get(sessionId);
            if (session != null) {
                session.onServerUdpPacket(ingressChannel, packet.sender(), data.retain());
                return true;
            }
        }
        return false;
    }

    private void handleUdpHello(Channel ingressChannel, InetSocketAddress sender, ByteBuf packet) {
        if (closed || sender == null) {
            return;
        }
        int incomingBytes = packet.readableBytes();
        final AuthLookupResult[] resolved = new AuthLookupResult[1];
        UdpFirstProtocol.Hello hello = decodeHelloWithAuth(packet, resolved);
        if (hello == null || resolved[0] == null || !validateServerPolicy(hello)) {
            return;
        }
        RssUdpFirstSession existing = sessions.get(hello.sessionId);
        if (existing != null) {
            if (!existing.isClosed() && !existing.isClientConfirmed()
                    && existing.matchesPendingHello(hello)) {
                ByteBuf ack = existing.encodeServerHelloAck(ingressChannel.alloc());
                if (existing.tryConsumeUnconfirmedHelloAckBudget(incomingBytes, ack.readableBytes())) {
                    ingressChannel.writeAndFlush(new DatagramPacket(ack, sender));
                } else {
                    ack.release();
                }
            }
            return;
        }
        if (sessions.size() >= MAX_SESSIONS) {
            return;
        }
        if (!server.getCoreReplayCache().recordIfAbsent(hello.clientNonce)) {
            return;
        }

        int primaryPort = resolvePrimaryServerUdpPort(hello.carrierMode, ingressChannel);
        int aliasPort = resolveAliasServerUdpPort(hello.carrierMode, primaryPort);
        EventLoop loop = ingressChannel.eventLoop();
        AuthLookupResult authInfo = resolved[0];

        Runnable createTask = () -> {
            if (closed) {
                return;
            }
            RssUdpFirstSession raceExisting = sessions.get(hello.sessionId);
            if (raceExisting != null) {
                if (!raceExisting.isClosed() && !raceExisting.isClientConfirmed()
                        && raceExisting.matchesPendingHello(hello)) {
                    ByteBuf ack = raceExisting.encodeServerHelloAck(ingressChannel.alloc());
                    if (raceExisting.tryConsumeUnconfirmedHelloAckBudget(incomingBytes, ack.readableBytes())) {
                        ingressChannel.writeAndFlush(new DatagramPacket(ack, sender));
                    } else {
                        ack.release();
                    }
                }
                return;
            }
            RssUdpFirstSession session = createServerSession(loop, hello, authInfo, ingressChannel, sender,
                    primaryPort, aliasPort, null);
            if (session == null) {
                return;
            }
            ByteBuf ack = session.encodeServerHelloAck(ingressChannel.alloc());
            if (session.tryConsumeUnconfirmedHelloAckBudget(incomingBytes, ack.readableBytes())) {
                ingressChannel.writeAndFlush(new DatagramPacket(ack, sender));
            } else {
                ack.release();
            }
        };
        if (loop.inEventLoop()) {
            createTask.run();
        } else {
            loop.execute(createTask);
        }
    }

    /**
     * T03 server-side policy gate executed strictly BEFORE allocating session/KCP/FEC buffers.
     */
    private boolean validateServerPolicy(UdpFirstProtocol.Hello hello) {
        if (hello == null) {
            return false;
        }
        boolean aead = (hello.securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0;
        boolean protectedPsk = config.getTransportFlags() != null
                && config.getTransportFlags().has(org.rx.net.TransportFlags.RSS_PSK_AES);
        if ((protectedPsk || config.effectiveSecurityMode() == org.rx.net.SecurityMode.FAST) && !aead) {
            log.debug("rss-udp-first rejecting non-AEAD HELLO under FAST/protected server policy peer={}", hello.peerId);
            return false;
        }
        return true;
    }

    private RssUdpFirstSession createServerSession(EventLoop loop,
                                                   UdpFirstProtocol.Hello hello,
                                                   AuthLookupResult authInfo,
                                                   Channel initialUdpChannel,
                                                   InetSocketAddress clientUdpAddr,
                                                   int primaryPort,
                                                   int aliasPort,
                                                   Channel initialFallbackTcp) {
        boolean datagramOnly = (hello.securityFlags & UdpFirstProtocol.FLAG_DATAGRAM_ONLY) != 0;
        boolean aead = (hello.securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0;
        final ProxyManageHandler[] manageRef = new ProxyManageHandler[1];

        RssUdpFirstSession session = RssUdpFirstSession.createServer(
                loop,
                config,
                hello,
                authInfo.secret,
                initialUdpChannel,
                clientUdpAddr,
                primaryPort,
                aliasPort,
                initialFallbackTcp,
                RecoveryMemoryBudget.GLOBAL,
                ch -> configureServerLogicalChannel(ch, aead, datagramOnly, manageRef),
                () -> sessions.remove(hello.sessionId)
        );
        RssUdpFirstSession prev = sessions.putIfAbsent(hello.sessionId, session);
        if (prev != null) {
            session.close();
            return prev;
        }
        RssUdpFirstChannel ch = session.channel();
        if (manageRef[0] != null && authInfo.authResult != null) {
            ChannelHandlerContext mctx = ch.pipeline().context(manageRef[0]);
            if (mctx != null) {
                manageRef[0].setUser(authInfo.authResult.getUser(), authInfo.authResult.getTrafficUser(), mctx);
            }
        }
        server.activeChannels.incrementAndGet();
        ch.closeFuture().addListener(f -> server.activeChannels.updateAndGet(v -> v > 0 ? v - 1 : 0));

        if (datagramOnly) {
            Consumer<RssUdpFirstSession> dgHandler = datagramSessionHandler;
            if (dgHandler != null) {
                dgHandler.accept(session);
            } else {
                new RssUdpFirstDatagramRelay(server, session);
            }
        }
        return session;
    }

    private void configureServerLogicalChannel(RssUdpFirstChannel ch,
                                               boolean aead,
                                               boolean datagramOnly,
                                               ProxyManageHandler[] manageRef) {
        ch.attr(SocksContext.SOCKS_SVR).set(server);
        if (aead) {
            ch.attr(TransportCoreCarrier.ATTR_AEAD_AUTHENTICATED).set(Boolean.TRUE);
        }
        ChannelPipeline pipeline = ch.pipeline();
        if (server.isTrafficBindingEnabled()) {
            ProxyManageHandler manage = new ProxyManageHandler(config.getTrafficShapingInterval());
            manageRef[0] = manage;
            pipeline.addLast(ProxyManageHandler.class.getSimpleName(), manage);
        }
        if (!datagramOnly) {
            if (config.getReadTimeoutSeconds() > 0 || config.getWriteTimeoutSeconds() > 0
                    || config.getTcpIdleTimeoutSeconds() > 0) {
                pipeline.addLast(ProxyChannelIdleHandler.class.getSimpleName(), new ProxyChannelIdleHandler(
                        config.getReadTimeoutSeconds(), config.getWriteTimeoutSeconds(), config.getTcpIdleTimeoutSeconds()));
            }
            pipeline.addLast(Socks5ServerEncoder.DEFAULT)
                    .addLast(Socks5CommandRequestDecoder.class.getSimpleName(), new Socks5CommandRequestDecoder())
                    .addLast(Socks5CommandRequestHandler.class.getSimpleName(), Socks5CommandRequestHandler.DEFAULT);
        }
    }

    private int resolvePrimaryServerUdpPort(UdpCarrierMode mode, Channel ingressChannel) {
        if (mode == UdpCarrierMode.UDP2RAW) {
            Channel fixed = server.getUdpRelayGroupManager() != null
                    ? server.getUdpRelayGroupManager().getFixedChannel() : null;
            if (fixed != null && fixed.localAddress() instanceof InetSocketAddress) {
                return ((InetSocketAddress) fixed.localAddress()).getPort();
            }
        }
        AdaptiveUdpPort ap = server.getAdaptivePort();
        if (ap != null && ap.port() > 0) {
            return ap.port();
        }
        if (ingressChannel != null && ingressChannel.localAddress() instanceof InetSocketAddress) {
            return ((InetSocketAddress) ingressChannel.localAddress()).getPort();
        }
        if (auxiliaryUdpChannel != null && auxiliaryUdpChannel.localAddress() instanceof InetSocketAddress) {
            return ((InetSocketAddress) auxiliaryUdpChannel.localAddress()).getPort();
        }
        return config.getListenPort();
    }

    private int resolveAliasServerUdpPort(UdpCarrierMode mode, int primaryPort) {
        if (mode == UdpCarrierMode.UDP_HOP) {
            AdaptiveUdpPort ap = server.getAdaptivePort();
            if (ap != null && ap.aliasPort() > 0) {
                return ap.aliasPort();
            }
        }
        return primaryPort;
    }

    private Channel defaultServerUdpChannel() {
        AdaptiveUdpPort ap = server.getAdaptivePort();
        if (ap != null && ap.primaryChannel() != null) {
            return ap.primaryChannel();
        }
        if (auxiliaryUdpChannel != null) {
            return auxiliaryUdpChannel;
        }
        UdpRelayGroupManager gm = server.getUdpRelayGroupManager();
        return gm != null ? gm.getFixedChannel() : null;
    }

    // ---- Fail-closed secret lookup ----

    private UdpFirstProtocol.Hello decodeHelloWithAuth(ByteBuf packet, AuthLookupResult[] outAuth) {
        // First try user Authenticator secret / rssCoreAuthSecret.
        UdpFirstProtocol.Hello hello = UdpFirstProtocol.decodeAndVerifyHello(packet, peerId -> {
            AuthLookupResult res = lookupUserAuth(peerId);
            if (res != null) {
                outAuth[0] = res;
                return res.secret;
            }
            return null;
        });
        if (hello != null) {
            return hello;
        }
        // Fallback to configured PSK (for protected RSS_PSK_AES links).
        byte[] psk = config.getRssTcpPsk() != null ? config.getRssTcpPsk() : TransportCoreCarrier.configuredRssTcpPsk();
        if (psk != null && psk.length > 0) {
            outAuth[0] = null;
            hello = UdpFirstProtocol.decodeAndVerifyHello(packet, peerId -> psk);
            if (hello != null) {
                AuthResult userRes = resolveUserForPsk(hello.peerId);
                if (userRes != null) {
                    outAuth[0] = new AuthLookupResult(psk, userRes);
                    return hello;
                }
            }
        }
        outAuth[0] = null;
        return null;
    }

    private AuthLookupResult lookupUserAuth(String peerId) {
        Authenticator auth = server.getAuthenticator();
        String secret = auth != null ? auth.lookupSecret(peerId) : null;
        if ((secret == null || secret.isEmpty()) && config.getRssCoreAuthSecret() != null
                && !config.getRssCoreAuthSecret().isEmpty()) {
            secret = config.getRssCoreAuthSecret();
        }
        byte[] secretBytes = (secret == null || secret.isEmpty())
                ? null : secret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (secretBytes == null || secretBytes.length == 0) {
            return null;
        }
        if (auth == null) {
            return new AuthLookupResult(secretBytes, new AuthResult(SocksUser.ANONYMOUS, null));
        }
        AuthResult result = auth.loginResult(peerId, secret);
        if (result == null || result.getUser() == null
                || (auth != Authenticator.NON_AUTH && result.getUser().isAnonymous())) {
            return null;
        }
        return new AuthLookupResult(secretBytes, result);
    }

    private AuthResult resolveUserForPsk(String peerId) {
        Authenticator auth = server.getAuthenticator();
        if (auth == null || auth == Authenticator.NON_AUTH) {
            return new AuthResult(SocksUser.ANONYMOUS, null);
        }
        if (peerId == null || peerId.isEmpty()) {
            return null;
        }
        String pwd = auth.lookupSecret(peerId);
        if (pwd != null && !pwd.isEmpty()) {
            AuthResult res = auth.loginResult(peerId, pwd);
            if (res != null && res.getUser() != null && !res.getUser().isAnonymous()) {
                return res;
            }
        }
        // T03: fail-closed when an explicit Authenticator is active — never fabricate an unknown SocksUser!
        return null;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        AdaptiveUdpPort ap = server.getAdaptivePort();
        if (ap != null) {
            ap.setRawPacketInterceptor(null);
        }
        UdpRelayGroupManager gm = server.getUdpRelayGroupManager();
        if (gm != null && gm.getFixedEntry() != null) {
            gm.getFixedEntry().setUdpFirstInterceptor(null);
        }
        if (auxiliaryUdpChannel != null && auxiliaryUdpChannel.isOpen()) {
            auxiliaryUdpChannel.close();
        }
        for (RssUdpFirstSession session : sessions.values().toArray(new RssUdpFirstSession[0])) {
            session.closeAndWait(2_000L);
        }
        sessions.clear();
    }

    // ---- Server-side on-demand TCP fallback preface detector ----

    /**
     * Peeks the first 4 bytes after physical {@link EgressCodec}. If not {@code "RXU3"}, removes itself
     * immediately with zero impact on plain SOCKS5 or {@code RXTC}. Otherwise authenticates {@code PKT_TCP_BIND}
     * or initial-fallback {@code PKT_HELLO} and binds the raw TCP socket onto the target {@link RssUdpFirstSession}.
     */
    private final class TcpFallbackAttachHandler extends ByteToMessageDecoder {
        private static final int HELLO_FIXED_BEFORE_PEER = 44; // 4+1+1+1+1+1+1+2+8+4+20
        private static final int BIND_FIXED_BEFORE_PEER = UdpFirstProtocol.TCP_BIND_FIXED_BEFORE_PEER; // 4+1+1+8+4+20+16

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            int readable = in.readableBytes();
            if (readable == 0) {
                return;
            }
            int pos = in.readerIndex();
            if (in.getByte(pos) != 'R') {
                ctx.pipeline().remove(this);
                return;
            }
            if (readable < 6) {
                return;
            }
            if (in.getInt(pos) != UdpFirstProtocol.MAGIC || in.getUnsignedByte(pos + 4) != UdpFirstProtocol.VERSION) {
                ctx.pipeline().remove(this);
                return;
            }
            int pktType = in.getUnsignedByte(pos + 5);
            int peerLenOffset;
            if (pktType == UdpFirstProtocol.PKT_TCP_BIND) {
                peerLenOffset = BIND_FIXED_BEFORE_PEER;
            } else if (pktType == UdpFirstProtocol.PKT_HELLO) {
                peerLenOffset = HELLO_FIXED_BEFORE_PEER;
            } else {
                ctx.close();
                return;
            }
            if (readable < peerLenOffset + 1) {
                return;
            }
            int peerLen = in.getUnsignedByte(pos + peerLenOffset);
            if (peerLen > UdpFirstProtocol.MAX_PEER_ID_BYTES) {
                ctx.close();
                return;
            }
            int totalLen = peerLenOffset + 1 + peerLen + UdpFirstProtocol.AUTH_TAG_BYTES;
            if (readable < totalLen) {
                return;
            }

            ByteBuf preface = in.readSlice(totalLen);
            if (pktType == UdpFirstProtocol.PKT_TCP_BIND) {
                handleTcpBind(ctx, preface);
            } else {
                handleInitialTcpHello(ctx, preface);
            }
        }

        private void handleTcpBind(ChannelHandlerContext ctx, ByteBuf preface) {
            UdpFirstProtocol.TcpBind bind = UdpFirstProtocol.decodeTcpBindUnverified(preface);
            if (bind == null) {
                ctx.close();
                return;
            }
            RssUdpFirstSession session = sessions.get(bind.sessionId);
            if (session == null || session.isClosed()
                    || !session.peerId().equals(bind.peerId)
                    || !session.matchesClientNonce(bind.clientNonce)
                    || !session.verifyTcpBindMac(preface)
                    || bind.epoch < session.currentEpoch()) {
                ctx.close();
                return;
            }
            Channel tcp = ctx.channel();
            // T01: pause autoRead until sessionLoop verifies replay/epoch staging, installs handlers, and sends TCP_BIND_ACK.
            tcp.config().setAutoRead(false);
            stripNonEgressHandlers(tcp.pipeline(), this);
            tcp.pipeline().remove(this);
            session.stageAndVerifyServerFallbackTcp(tcp, bind.epoch, bind.bindChallenge);
        }

        private void handleInitialTcpHello(ChannelHandlerContext ctx, ByteBuf preface) {
            final AuthLookupResult[] resolved = new AuthLookupResult[1];
            UdpFirstProtocol.Hello hello = decodeHelloWithAuth(preface, resolved);
            if (hello == null || resolved[0] == null || !validateServerPolicy(hello)) {
                ctx.close();
                return;
            }
            // T02: if UDP HELLO already created a half-open server session whose UDP HELLO_ACK never reached client,
            // recover that SAME session onto TCP instead of rejecting or creating a duplicate logical session!
            RssUdpFirstSession existing = sessions.get(hello.sessionId);
            if (existing != null) {
                if (!existing.isClosed() && !existing.isClientConfirmed() && existing.matchesPendingHello(hello)) {
                    Channel tcp = ctx.channel();
                    tcp.config().setAutoRead(false);
                    stripNonEgressHandlers(tcp.pipeline(), this);
                    tcp.pipeline().remove(this);
                    existing.promoteHalfOpenToInitialTcp(tcp);
                    return;
                }
                // Already confirmed active session -> reject replayed HELLO!
                ctx.close();
                return;
            }
            if (sessions.size() >= MAX_SESSIONS) {
                ctx.close();
                return;
            }
            if (!server.getCoreReplayCache().recordIfAbsent(hello.clientNonce)) {
                ctx.close();
                return;
            }
            Channel tcp = ctx.channel();
            stripNonEgressHandlers(tcp.pipeline(), this);

            Channel defaultUdp = defaultServerUdpChannel();
            int primaryPort = resolvePrimaryServerUdpPort(hello.carrierMode, defaultUdp);
            int aliasPort = resolveAliasServerUdpPort(hello.carrierMode, primaryPort);
            EventLoop sessionLoop = tcp.eventLoop();
            RssUdpFirstSession session = createServerSession(
                    sessionLoop, hello, resolved[0], defaultUdp, null, primaryPort, aliasPort, tcp);
            if (session == null) {
                ctx.close();
                return;
            }
            // Send 2-byte length-framed PKT_HELLO_ACK over fallback TCP.
            ByteBuf ack = session.encodeServerHelloAck(tcp.alloc());
            int len = ack.readableBytes();
            ByteBuf framed = tcp.alloc().ioBuffer(2 + len, 2 + len);
            framed.writeShort(len);
            framed.writeBytes(ack);
            ack.release();
            tcp.writeAndFlush(framed);
            tcp.pipeline().remove(this);
        }

        private void stripNonEgressHandlers(ChannelPipeline p, ChannelHandler keepSelf) {
            // Remove ProxyManageHandler / ProxyChannelIdleHandler (now owned by logical RssUdpFirstChannel)
            // and all downstream SOCKS5 / TransportCoreCarrier handlers, keeping physical EgressCodec & keepSelf.
            boolean pastSelf = false;
            java.util.List<String> toRemove = new java.util.ArrayList<>();
            for (Map.Entry<String, ChannelHandler> entry : p) {
                ChannelHandler h = entry.getValue();
                if (h == keepSelf) {
                    pastSelf = true;
                    continue;
                }
                if (pastSelf) {
                    toRemove.add(entry.getKey());
                } else if (h instanceof ProxyManageHandler || h instanceof ProxyChannelIdleHandler) {
                    toRemove.add(entry.getKey());
                }
            }
            for (String name : toRemove) {
                if (p.context(name) != null) {
                    p.remove(name);
                }
            }
        }
    }
}
