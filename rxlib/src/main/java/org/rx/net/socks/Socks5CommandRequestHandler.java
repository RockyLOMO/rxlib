package org.rx.net.socks;

import org.rx.net.transport.core.TransportCoreCarrier;
import io.netty.channel.*;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.codec.socksx.v5.*;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Tasks;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.*;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.support.EndpointTracer;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@ChannelHandler.Sharable
public class Socks5CommandRequestHandler extends SimpleChannelInboundHandler<DefaultSocks5CommandRequest> {
    public static final Socks5CommandRequestHandler DEFAULT = new Socks5CommandRequestHandler();
    static final DefaultSocks5CommandResponse SUCCESS_CONNECT =
            new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, Socks5AddressType.IPv4);
    static final ConcurrentMap<String, CompletableFuture<InetSocketAddress>> FAKE_RECOVERIES = new ConcurrentHashMap<>();

    @Override
    protected void channelRead0(ChannelHandlerContext inbound, DefaultSocks5CommandRequest msg) {
        ChannelPipeline pipeline = inbound.pipeline();
        Channel inCh = inbound.channel();
        pipeline.remove(Socks5CommandRequestDecoder.class.getSimpleName());
        pipeline.remove(this);
        SocksProxyServer server = Sockets.getAttr(inCh, SocksContext.SOCKS_SVR);
        SocksConfig config = server.config;
        // log.debug("socks5[{}] {} {}/{}:{}", server.getConfig().getListenPort(), msg.type(), msg.dstAddrType(), msg.dstAddr(), msg.dstPort());

        if (server.isAuthEnabled() && ProxyManageHandler.get(inbound).getUser().isAnonymous()) {
            inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FORBIDDEN, msg.dstAddrType())).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        Socks5CommandType commandType = msg.type();
        Socks5AddressType dstAddrType = msg.dstAddrType();
        InetSocketAddress dstEp = org.rx.net.Sockets.newUnresolvedEndpoint(msg.dstAddr(), msg.dstPort());
        String dstEpHost = dstEp.getHostString();
        if (dstEpHost.endsWith(SocksRpcContract.FAKE_HOST_SUFFIX) && !TransportCoreCarrier.isAeadAuthenticated(pipeline)) {
            boolean validFakeHost = SocksRpcContract.isFakeHost(dstEpHost);
            InetSocketAddress realEp = validFakeHost ? SocksRpcContract.fakeDict().get(dstEpHost) : null;
            if (realEp == null) {
                if (validFakeHost && server.getFakeEndpointResolver() != null && commandType == Socks5CommandType.CONNECT) {
                    log.debug("socks5[{}] recover dstEp {} miss, request client recovery", config.getListenPort(), dstEp);
                    recoverFakeEndpoint(inbound, server, config, commandType, dstAddrType, dstEp);
                    return;
                }
                if (commandType != Socks5CommandType.UDP_ASSOCIATE) {
                    failFakeEndpointRecovery(inbound, dstAddrType, config, dstEp);
                    return;
                }
                if (config.isDebug()) {
                    log.debug("socks5[{}] UDP_ASSOCIATE skip fake command dstEp recovery {}", config.getListenPort(), dstEp);
                }
            } else {
                if (config.isDebug()) {
                    log.info("socks5[{}] recover dstEp {}[{}]", config.getListenPort(), dstEp, realEp);
                }
                dstEp = realEp;
            }
        }

        handleCommand(inbound, server, config, commandType, dstAddrType, dstEp);
    }

    private void handleCommand(ChannelHandlerContext inbound, SocksProxyServer server, SocksConfig config,
                               Socks5CommandType commandType, Socks5AddressType dstAddrType, InetSocketAddress dstEp) {
        ChannelPipeline pipeline = inbound.pipeline();
        Channel inCh = inbound.channel();
        InetSocketAddress srcEp = Sockets.getOriginRemoteAddress(inCh);
        ProxyManageHandler manageHandler = ProxyManageHandler.get(inbound);
        if (!server.isAuthEnabled() && manageHandler != null && manageHandler.getUser().isAnonymous()
                && server.getConnectionTagResolver() != null) {
            String connectionTag = SocksConnectionTagRegistry.resolve(inCh);
            AuthResult result = connectionTag == null ? null : server.getConnectionTagResolver().apply(connectionTag);
            if (result != null) {
                manageHandler.setUser(result.getUser(), result.getTrafficUser(), inbound);
            }
        }
        TrafficUser user = manageHandler != null ? manageHandler.getTrafficUser() : TrafficUser.ANONYMOUS;
        TrafficLoginInfo loginInfo = manageHandler != null ? manageHandler.getInfo() : null;
        if (commandType == Socks5CommandType.CONNECT) {
            if (config.requiresTcpCipher(dstEp.getPort()) && !TransportCoreCarrier.isAeadAuthenticated(pipeline)) {
                inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FORBIDDEN, dstAddrType))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            SocksContext e = SocksContext.getCtx(srcEp, dstEp);
            SocksUserTraffic.attach(e, user, loginInfo);
            try {
                server.publishEvent(server.onTcpRoute, e);
                if (e.getUpstream() instanceof org.rx.net.dns.DnsQueryUpstream) {
                    inCh.writeAndFlush(SUCCESS_CONNECT).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                    ((org.rx.net.dns.DnsQueryUpstream) e.getUpstream()).installTcp(inCh);
                } else {
                    connect(inCh, dstAddrType, e, null);
                }
            } catch (Exception ex) {
                failTcpRoute(inbound, dstAddrType, config, e, ex);
            }
        } else if (commandType == Socks5CommandType.UDP_ASSOCIATE) {
            log.debug("socks5[{}] UDP_ASSOCIATE {}", config.getListenPort(), dstEp);
            String idleHandlerName = ProxyChannelIdleHandler.class.getSimpleName();
            if (pipeline.get(idleHandlerName) != null) {
                pipeline.remove(idleHandlerName);
            }

            // RFC 1928: create a dedicated per-client UDP relay channel
            final Channel tcpControl = inCh;
            final InetSocketAddress clientTcpAddr = Sockets.getOriginRemoteAddress(tcpControl);
            final InetSocketAddress tcpPeerAddr = Sockets.getRemoteAddress(tcpControl);
            final boolean udp2raw = config.isEnableUdp2raw();
            final boolean redundantClientPeer = shouldTrackRedundantClientPeer(config, clientTcpAddr, tcpPeerAddr, udp2raw);

            InetSocketAddress tcpLocalAddr = Sockets.getLocalAddress(tcpControl);
            SocketAddress udpBindAddr = resolveUdpRelayBindAddress(tcpLocalAddr);
            ChannelFuture udpFuture = Sockets.udpBootstrap(config, ch -> {
                ChannelPipeline p = ch.pipeline();
                if (config.getUdpReadTimeoutSeconds() > 0 || config.getUdpWriteTimeoutSeconds() > 0) {
                    p.addLast(new ProxyChannelIdleHandler(config.getUdpReadTimeoutSeconds(), config.getUdpWriteTimeoutSeconds()));
                }
                p.addLast(udp2raw ? Udp2rawHandler.DEFAULT : SocksUdpRelayHandler.DEFAULT);
            }).attr(SocksContext.SOCKS_SVR, server).bind(udpBindAddr);
            SocksUserTraffic.bind(udpFuture.channel(), user, loginInfo);

            // Pre-set client addr so first packet can be identified
            if (udp2raw) {
                udpFuture.channel().attr(Udp2rawHandler.ATTR_CLIENT_ADDR).set(clientTcpAddr);
            } else {
                udpFuture.channel().attr(SocksUdpRelayHandler.ATTR_CLIENT_ADDR).set(clientTcpAddr);
            }
            udpFuture.channel().attr(UdpRelayAttributes.ATTR_CLIENT_ORIGIN_ADDR).set(clientTcpAddr);
            udpFuture.channel().attr(UdpRelayAttributes.ATTR_CLIENT_LOCKED).set(Boolean.FALSE);
            if (redundantClientPeer) {
                UdpRelayAttributes.initRedundantPeers(udpFuture.channel());
            }
            udpFuture.channel().attr(UdpRelayAttributes.ATTR_REDUNDANT_CLIENT_PEER).set(redundantClientPeer);

            udpFuture.channel().closeFuture().addListener(f -> {
                if (tcpControl.isOpen()) {
                    log.debug("socks5[{}] UDP_ASSOCIATE control closing for {}", config.getListenPort(), clientTcpAddr);
                    tcpControl.close();
                }
            });
            // When TCP control connection closes → close the per-client UDP relay
            tcpControl.closeFuture().addListener(f -> {
                Channel udpRelay = udpFuture.channel();
                if (udpRelay.isOpen()) {
                    log.debug("socks5[{}] UDP_ASSOCIATE relay closing for {}", config.getListenPort(), clientTcpAddr);
                    udpRelay.close();
                }
            });

            // Reply with the UDP relay bind address
            udpFuture.addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    log.warn("socks5[{}] UDP_ASSOCIATE relay bind failed for {}", config.getListenPort(), clientTcpAddr, f.cause());
                    inbound.writeAndFlush(new DefaultSocks5CommandResponse(
                                    Socks5CommandStatus.FAILURE, dstAddrType))
                            .addListener(ChannelFutureListener.CLOSE);
                    return;
                }
                InetSocketAddress udpBindLocalAddr = (InetSocketAddress) f.channel().localAddress();
                InetSocketAddress udpAdvertiseAddr = resolveUdpRelayAdvertiseAddress(tcpLocalAddr, udpBindLocalAddr);
                server.registerUdpRelay(f.channel());
                log.debug("socks5[{}] UDP_ASSOCIATE relay bound {} advertised {} for {}",
                        config.getListenPort(), udpBindLocalAddr, udpAdvertiseAddr, clientTcpAddr);
                // 绑定到 any-local 时，仍向客户端通告 TCP 控制连接可达的本地地址。
                boolean isIpv6 = udpAdvertiseAddr.getAddress() instanceof java.net.Inet6Address;
                Socks5AddressType atyp = isIpv6 ? Socks5AddressType.IPv6 : Socks5AddressType.IPv4;
                inbound.writeAndFlush(new DefaultSocks5CommandResponse(
                        Socks5CommandStatus.SUCCESS, atyp, udpAdvertiseAddr.getAddress().getHostAddress(), udpAdvertiseAddr.getPort()));
            });
        } else {
            log.warn("Command {} not support", commandType);
            inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.COMMAND_UNSUPPORTED, dstAddrType)).addListener(ChannelFutureListener.CLOSE);
        }
    }

    private void recoverFakeEndpoint(ChannelHandlerContext inbound, SocksProxyServer server, SocksConfig config,
                                     Socks5CommandType commandType, Socks5AddressType dstAddrType,
                                     InetSocketAddress fakeEp) {
        CompletableFuture<InetSocketAddress> future = recoverFakeEndpointAsync(server, fakeEp.getHostString());
        AtomicBoolean completed = new AtomicBoolean();
        Channel channel = inbound.channel();
        channel.eventLoop().schedule(() -> {
            if (completed.compareAndSet(false, true)) {
                if (!channel.isOpen()) {
                    return;
                }
                failFakeEndpointRecovery(inbound, dstAddrType, config, fakeEp);
            }
        }, SocksRpcContract.fakeRecoverWaitMillis(), TimeUnit.MILLISECONDS);
        future.whenComplete((realEp, error) -> channel.eventLoop().execute(() -> {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            if (!channel.isOpen()) {
                return;
            }
            if (error != null || realEp == null) {
                failFakeEndpointRecovery(inbound, dstAddrType, config, fakeEp);
                return;
            }
            handleCommand(inbound, server, config, commandType, dstAddrType, realEp);
        }));
    }

    private CompletableFuture<InetSocketAddress> recoverFakeEndpointAsync(SocksProxyServer server, String fakeHost) {
        CompletableFuture<InetSocketAddress> current = FAKE_RECOVERIES.get(fakeHost);
        if (current != null) {
            return current;
        }
        CompletableFuture<InetSocketAddress> created = Sockets.scheduler().tryRunAsync(() -> {
            InetSocketAddress recovered = server.recoverFakeEndpoint(fakeHost);
            if (recovered != null) {
                DiagnosticMetrics.record("socks.fake.endpoint.recover.success.count", 1D, "port=" + server.getConfig().getListenPort());
            }
            return recovered;
        });
        CompletableFuture<InetSocketAddress> previous = FAKE_RECOVERIES.putIfAbsent(fakeHost, created);
        if (previous != null) {
            return previous;
        }
        created.whenComplete((r, e) -> FAKE_RECOVERIES.remove(fakeHost, created));
        return created;
    }

    private void failFakeEndpointRecovery(ChannelHandlerContext inbound, Socks5AddressType dstAddrType,
                                          SocksConfig config, InetSocketAddress fakeEp) {
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("socks.fake.endpoint.recover.failure.count", 1D, "port=" + config.getListenPort());
        }
        log.warn("socks5[{}] recover dstEp {} fail", config.getListenPort(), fakeEp);
        if (!inbound.channel().isOpen()) {
            return;
        }
        inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void failTcpRoute(ChannelHandlerContext inbound, Socks5AddressType dstAddrType, SocksConfig config,
                              SocksContext e, Exception ex) {
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("socks.tcp.route.failure.count", 1D, "port=" + config.getListenPort());
        }
        log.warn("socks5[{}] TCP route {} => {} fail: {}",
                config.getListenPort(), e.getSource(), e.getFirstDestination(), ex.toString());
        inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType))
                .addListener(ChannelFutureListener.CLOSE);
    }

    public static SocketAddress resolveUdpRelayBindAddress(InetSocketAddress tcpLocalAddr) {
        if (tcpLocalAddr == null) {
            return Sockets.newAnyEndpoint(0);
        }

        InetAddress address = tcpLocalAddr.getAddress();
        if (address == null || address.isAnyLocalAddress() || address.isLoopbackAddress()) {
            // 绑定 loopback 后无法向公网目的地发包，Linux 会直接返回 EINVAL。
            return Sockets.newAnyEndpoint(0);
        }
        return new InetSocketAddress(address, 0);
    }

    public static InetSocketAddress resolveUdpRelayAdvertiseAddress(InetSocketAddress tcpLocalAddr, InetSocketAddress udpBindLocalAddr) {
        if (udpBindLocalAddr == null) {
            return null;
        }

        InetAddress bindAddr = udpBindLocalAddr.getAddress();
        if (bindAddr != null && !bindAddr.isAnyLocalAddress()) {
            return udpBindLocalAddr;
        }

        InetAddress tcpAddr = tcpLocalAddr != null ? tcpLocalAddr.getAddress() : null;
        if (tcpAddr != null && !tcpAddr.isAnyLocalAddress()) {
            return new InetSocketAddress(tcpAddr, udpBindLocalAddr.getPort());
        }
        return udpBindLocalAddr;
    }

    public static boolean shouldTrackRedundantClientPeer(SocksConfig config,
            InetSocketAddress clientTcpAddr, InetSocketAddress tcpPeerAddr) {
        return shouldTrackRedundantClientPeer(config, clientTcpAddr, tcpPeerAddr, false);
    }

    public static boolean shouldTrackRedundantClientPeer(SocksConfig config,
            InetSocketAddress clientTcpAddr, InetSocketAddress tcpPeerAddr, boolean udp2raw) {
        return UdpRelayAttributes.shouldTrackClientAsRedundantPeer(config, udp2raw);
    }

    private void connect(Channel inbound, Socks5AddressType dstAddrType, SocksContext e, short[] reconnectionAttempts) {
        if (e.getUpstream() instanceof SocksTcpUpstream) {
            CompletableFuture<Boolean> registration =
                    ((SocksTcpUpstream) e.getUpstream()).prepareDestinationRegistration();
            if (!registration.isDone()) {
                awaitFakeEndpointRegistration(inbound, dstAddrType, e, reconnectionAttempts, registration);
                return;
            }
            try {
                if (!Boolean.TRUE.equals(registration.getNow(Boolean.FALSE))) {
                    failFakeEndpointRegistration(inbound, dstAddrType, e);
                    return;
                }
            } catch (RuntimeException error) {
                failFakeEndpointRegistration(inbound, dstAddrType, e);
                return;
            }
        }
        connectPrepared(inbound, dstAddrType, e, reconnectionAttempts);
    }

    private void awaitFakeEndpointRegistration(Channel inbound, Socks5AddressType dstAddrType, SocksContext e,
            short[] reconnectionAttempts, CompletableFuture<Boolean> registration) {
        AtomicBoolean resumed = new AtomicBoolean();
        Sockets.pauseRead(inbound, Sockets.READ_PAUSE_CONNECT_PENDING);
        ScheduledFuture<?> timeoutTask = inbound.eventLoop().schedule(() -> {
            if (!resumed.compareAndSet(false, true)) {
                return;
            }
            if (DiagnosticMetrics.isEnabled()) {
                DiagnosticMetrics.record("socks.fake.endpoint.register.wait.timeout.count", 1D,
                        "port=" + Sockets.getAttr(inbound, SocksContext.SOCKS_SVR).getConfig().getListenPort());
            }
            log.warn("Fake endpoint registration wait timeout, continue connect dst={}", e.getFirstDestination());
            resumePreparedConnect(inbound, dstAddrType, e, reconnectionAttempts);
        }, SocksRpcContract.fakeRegisterWaitMillis(), TimeUnit.MILLISECONDS);

        registration.whenComplete((registered, error) -> inbound.eventLoop().execute(() -> {
            if (!resumed.compareAndSet(false, true)) {
                return;
            }
            timeoutTask.cancel(false);
            if (error != null || !Boolean.TRUE.equals(registered)) {
                failFakeEndpointRegistration(inbound, dstAddrType, e);
                return;
            }
            resumePreparedConnect(inbound, dstAddrType, e, reconnectionAttempts);
        }));
    }

    private void failFakeEndpointRegistration(Channel inbound, Socks5AddressType dstAddrType, SocksContext e) {
        log.warn("Fake endpoint registration failed dst={}", e.getFirstDestination());
        if (!inbound.isOpen()) {
            return;
        }
        inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void resumePreparedConnect(Channel inbound, Socks5AddressType dstAddrType, SocksContext e,
            short[] reconnectionAttempts) {
        if (!inbound.isOpen()) {
            return;
        }
        try {
            connectPrepared(inbound, dstAddrType, e, reconnectionAttempts);
        } catch (Throwable error) {
            log.warn("Resume fake endpoint connect failed dst={}", e.getFirstDestination(), error);
            Sockets.closeOnFlushed(inbound);
        } finally {
            if (inbound.isOpen()) {
                Sockets.resumeRead(inbound, Sockets.READ_PAUSE_CONNECT_PENDING);
            }
        }
    }

    private void connectPrepared(Channel inbound, Socks5AddressType dstAddrType, SocksContext e,
            short[] reconnectionAttempts) {
        if (e.getUpstream() instanceof SocksTcpUpstream) {
            SocksTcpUpstream tcpUpstream = (SocksTcpUpstream) e.getUpstream();
            if (tryConnectUdpFirst(inbound, dstAddrType, e, tcpUpstream, reconnectionAttempts)) {
                return;
            }
            if (reconnectionAttempts == null && tryWarmConnect(inbound, dstAddrType, e)) {
                return;
            }
        }
        connectSlow(inbound, dstAddrType, e, reconnectionAttempts);
    }

    private boolean tryConnectUdpFirst(Channel inbound, Socks5AddressType dstAddrType, SocksContext e,
                                       SocksTcpUpstream tcpUpstream, short[] reconnectionAttempts) {
        SocketConfig upConf = tcpUpstream.getConfig();
        if (!(upConf instanceof SocksConfig) || !((SocksConfig) upConf).isAdaptiveTcp()) {
            return false;
        }
        if (tcpUpstream.connectAddressHint() instanceof LocalAddress) {
            return false;
        }
        SocksConfig sc = (SocksConfig) upConf;
        AuthenticEndpoint svrEp = tcpUpstream.getServerEndpoint();
        if (svrEp == null) {
            return false;
        }
        boolean wantPsk = sc.getTransportFlags() != null && sc.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
        boolean hasSecret = wantPsk
                ? (sc.getRssTcpPsk() != null || TransportCoreCarrier.isRssTcpPskConfigured())
                : ((svrEp.getPassword() != null && !svrEp.getPassword().isEmpty())
                || (sc.getRssCoreAuthSecret() != null && !sc.getRssCoreAuthSecret().isEmpty()));
        if (!hasSecret) {
            return false;
        }

        SocksProxyServer server = Sockets.getAttr(inbound, SocksContext.SOCKS_SVR);
        SocksConfig config = server.config;
        EventLoop sessionLoop = inbound instanceof LocalChannel
                ? Sockets.reactor(Sockets.ReactorNames.SHARED_TCP, true).next()
                : inbound.eventLoop();

        // Z2: Protocol selection (N2): auto (default, prefers Native v4), native (forced fail-closed), socks5 (legacy v3).
        String protoMode = sc.getNativeProtocolMode();
        boolean forceLegacySocks5 = "socks5".equalsIgnoreCase(protoMode);
        boolean forceNative = "native".equalsIgnoreCase(protoMode);
        org.rx.net.support.UpstreamSupport upSupport = tcpUpstream.getUpstreamSupport();
        SocksRpcCapabilities caps = upSupport != null ? upSupport.getCachedCapabilities() : null;
        if (caps == null && upSupport != null && upSupport.getFacade() != null) {
            SocksRpcCapabilitiesCache cache = SocksRpcCapabilitiesCache.forFacade(upSupport.getFacade());
            if (cache != null) {
                caps = cache.peek(SocksRpcContract.rpcToken());
            }
        }
        if (forceNative && caps != null && caps.getFlags() != 0 && !caps.has(SocksRpcCapabilities.NATIVE_V4)) {
            log.warn("socks5[{}] forced protocol=native rejected by peer capabilities {}",
                    config.getListenPort(), svrEp.getEndpoint());
            inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType))
                    .addListener(ChannelFutureListener.CLOSE);
            return true;
        }
        boolean peerExplicitlyNoNative = caps != null && caps.getFlags() != 0
                && !caps.has(SocksRpcCapabilities.NATIVE_V4);
        boolean useNativeV4 = !forceLegacySocks5 && !peerExplicitlyNoNative && sc.getSocksCarrierProxy() == null;

        ChannelFuture outboundFuture;
        if (useNativeV4) {
            outboundFuture = connectNativeMultiplex(inbound, server, sc, svrEp, upSupport,
                    tcpUpstream, sessionLoop, e, wantPsk);
        } else {
            outboundFuture = org.rx.net.rss.tcp.RssUdpFirstSession.connectClient(
                    sessionLoop,
                    sc,
                    svrEp,
                    upSupport,
                    tcpUpstream.getDestination(),
                    false,
                    outbound -> {
                        outbound.attr(SocksContext.SOCKS_SVR).set(server);
                        server.trackClientUdpFirstSession(outbound.session());
                        tcpUpstream.bindActiveConnection(outbound);
                        ensureFrontendHandlers(inbound, outbound);
                    },
                    outbound -> {
                        if (server.cipherRoute(e.getFirstDestination())) {
                            onBackendConnected(inbound, outbound, e);
                        }
                    }
            );
        }
        SocksContext.markCtx(inbound, outboundFuture, e);
        inbound.closeFuture().addListener(cf -> {
            if (!outboundFuture.isDone()) {
                outboundFuture.channel().close();
            }
        });
        outboundFuture.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                if (!inbound.isActive()) {
                    return;
                }
                if (!server.onReconnecting.isEmpty()) {
                    server.publishEvent(server.onReconnecting, e);
                    short[] attempts = reconnectionAttempts;
                    if (attempts == null) {
                        attempts = new short[]{0};
                    }
                    if (!e.isCancel() && attempts[0] < 16) {
                        attempts[0]++;
                        connect(inbound, dstAddrType, e, attempts);
                        return;
                    }
                }
                log.warn("socks5[{}] UDP-first connect {}[{}] fail: {}",
                        config.getListenPort(), e.getUpstream().getDestination(), e.getFirstDestination(),
                        f.cause() == null ? "unknown" : f.cause().toString());
                inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            Channel outbound = f.channel();
            if (!inbound.isActive()) {
                outbound.close();
                return;
            }
            EndpointTracer.TCP.link(Sockets.getOriginRemoteAddress(inbound), outbound);
            relay(inbound, outbound, dstAddrType, e);
        });
        return true;
    }

    private ChannelFuture connectNativeMultiplex(Channel inbound,
                                                 SocksProxyServer server,
                                                 SocksConfig sc,
                                                 AuthenticEndpoint svrEp,
                                                 org.rx.net.support.UpstreamSupport upSupport,
                                                 SocksTcpUpstream tcpUpstream,
                                                 EventLoop sessionLoop,
                                                 SocksContext e,
                                                 boolean wantPsk) {
        String rawUser = svrEp.getUsername() == null ? "" : svrEp.getUsername();
        String rawPwd = svrEp.getPassword() != null ? svrEp.getPassword() : sc.getRssCoreAuthSecret();
        byte[] secret = wantPsk
                ? (sc.getRssTcpPsk() != null ? sc.getRssTcpPsk() : TransportCoreCarrier.configuredRssTcpPsk())
                : (rawPwd == null || rawPwd.isEmpty() ? null : rawPwd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.rx.net.rss.profile.RssProfile profile = org.rx.net.rss.profile.RssProfile.negotiated(
                sc.getAdaptiveProfile() == 0 ? org.rx.net.rss.profile.RssProfile.DAILY_ID : sc.getAdaptiveProfile());
        org.rx.net.transport.core.path.UdpCarrierMode carrier =
                org.rx.net.transport.core.path.UdpCarrierMode.resolve(false, sc.isUdpHop(), sc.isUdp2raw());
        boolean useAead = wantPsk || sc.effectiveSecurityMode() != org.rx.net.SecurityMode.NONE;
        boolean wantCompress = sc.getTransportFlags() != null
                && (sc.getTransportFlags().has(TransportFlags.COMPRESS_READ)
                || sc.getTransportFlags().has(TransportFlags.COMPRESS_WRITE));
        int compLevel = wantCompress
                ? Math.max(1, Math.min(9, sc.getTcpCompressionLevel() > 0 ? sc.getTcpCompressionLevel() : 3)) : 0;
        int rawMtu = sc.resolveDailyUdpMtu() > 0 ? sc.resolveDailyUdpMtu() : SocksConfig.DEFAULT_DAILY_UDP_MTU;
        InetSocketAddress explicitUdp = upSupport == null ? null
                : (upSupport.getAdaptiveUdpClient() != null ? upSupport.getAdaptiveUdpClient() : upSupport.getUdpClient());
        boolean fixedUdp = (carrier == org.rx.net.transport.core.path.UdpCarrierMode.UDP2RAW
                || (!sc.isUdpHop() && explicitUdp != null)) && explicitUdp != null;
        int hopFirst = (carrier == org.rx.net.transport.core.path.UdpCarrierMode.UDP_HOP && upSupport != null)
                ? upSupport.getHopPortFirst() : 0;
        int hopLast = (carrier == org.rx.net.transport.core.path.UdpCarrierMode.UDP_HOP && upSupport != null)
                ? upSupport.getHopPortLast() : 0;
        InetSocketAddress udpTarget;
        if (fixedUdp) {
            udpTarget = explicitUdp;
        } else if (hopFirst > 0 && hopLast > hopFirst) {
            InetSocketAddress base = svrEp.requireEndpoint();
            udpTarget = base.isUnresolved()
                    ? InetSocketAddress.createUnresolved(base.getHostString(), hopFirst)
                    : new InetSocketAddress(base.getAddress(), hopFirst);
        } else if (upSupport != null && upSupport.getUdpPort() > 0) {
            InetSocketAddress base = svrEp.requireEndpoint();
            udpTarget = base.isUnresolved()
                    ? InetSocketAddress.createUnresolved(base.getHostString(), upSupport.getUdpPort())
                    : new InetSocketAddress(base.getAddress(), upSupport.getUdpPort());
        } else {
            udpTarget = svrEp.requireEndpoint();
        }
        int maxInflate = sc.getMaxBusinessInflateBytes() > 0
                ? sc.getMaxBusinessInflateBytes() : SocksConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES;
        org.rx.net.transport.core.multiplex.MultiplexSessionConfig mCfg =
                new org.rx.net.transport.core.multiplex.MultiplexSessionConfig(
                        svrEp.requireEndpoint(),
                        udpTarget,
                        fixedUdp,
                        rawUser,
                        secret,
                        upSupport != null ? upSupport.getRouteId() : "",
                        upSupport != null ? upSupport.getConfigGeneration() : 0L,
                        profile.adaptiveId,
                        profile.configName,
                        carrier,
                        rawMtu,
                        sc.effectiveSecurityMode(),
                        useAead,
                        compLevel,
                        maxInflate,
                        sc.effectiveClientEgressConfig(),
                        sc.getNativeMaxStreamsPerSession(),
                        sc.getNativeMaxFlowsPerSession(),
                        org.rx.net.transport.core.multiplex.MultiplexSessionPool.DEFAULT_IDLE_TIMEOUT_MILLIS,
                        sc.getConnectTimeoutMillis(),
                        sc.isNativeZeroRtt());
        if (hopFirst > 0 && hopLast > hopFirst) {
            mCfg = mCfg.withUdpHopRange(hopFirst, hopLast, 0L);
        }
        byte[] meta = RssNativeHub.encodeTargetMetadata(tcpUpstream.getDestination());
        return server.getNativeSessionPool().openStream(
                sessionLoop,
                mCfg,
                sc,
                upSupport == null ? null : upSupport::peekValidNativeGrant,
                upSupport == null ? null : () -> upSupport.updateNativeGrant(null),
                meta,
                null,
                false,
                outbound -> {
                    outbound.attr(SocksContext.SOCKS_SVR).set(server);
                    tcpUpstream.bindActiveConnection(outbound);
                    ensureFrontendHandlers(inbound, outbound);
                }
        );
    }

    private boolean tryWarmConnect(Channel inbound, Socks5AddressType dstAddrType, SocksContext e) {
        SocksProxyServer server = Sockets.getAttr(inbound, SocksContext.SOCKS_SVR);
        SocksConfig config = server.config;
        SocksTcpUpstream upstream = (SocksTcpUpstream) e.getUpstream();
        Channel outbound = Socks5UpstreamPoolManager.INSTANCE.borrowWarmChannel(upstream);
        if (outbound == null) {
            return false;
        }
        upstream.bindActiveConnection(outbound);

        ensureFrontendHandlers(inbound, outbound);
        EndpointTracer.TCP.link(Sockets.getOriginRemoteAddress(inbound), outbound);

        Socks5WarmupHandler warmupHandler = outbound.pipeline().get(Socks5WarmupHandler.class);
        if (warmupHandler == null) {
            Sockets.closeOnFlushed(outbound);
            return false;
        }
        warmupHandler.setConnectedCallback(() -> onBackendConnected(inbound, outbound, e));
        ChannelFuture connectFuture = warmupHandler.connect(upstream.getDestination());
        SocksContext.markCtx(inbound, connectFuture, e);
        connectFuture.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                if (DiagnosticMetrics.isEnabled()) {
                    DiagnosticMetrics.record("socks.tcp.warm.fallback.count", 1D, "key=" + upstream.warmPoolKey());
                }
                Sockets.closeOnFlushed(outbound);
                if (inbound.isActive()) {
                    connectSlow(inbound, dstAddrType, e, null);
                }
                return;
            }
            upstream.getUpstreamSupport().recordSuccess(org.rx.net.support.UpstreamSupport.Capability.TCP);
            relay(inbound, outbound, dstAddrType, e);
        });
        return true;
    }

    private void connectSlow(Channel inbound, Socks5AddressType dstAddrType, SocksContext e, short[] reconnectionAttempts) {
        SocksProxyServer server = Sockets.getAttr(inbound, SocksContext.SOCKS_SVR);
        SocksConfig config = server.config;
        SocketConfig effectiveConfig = e.getUpstream().getConfig();
        if (effectiveConfig == null) {
            effectiveConfig = config;
        }
        SocketAddress connectHint = e.getUpstream().connectAddressHint();
        EventLoopGroup connectGroup = inbound instanceof LocalChannel && !(connectHint instanceof LocalAddress) ? null : inbound.eventLoop();
        ChannelFuture outboundFuture = Sockets.bootstrap(connectGroup, effectiveConfig, connectHint, outbound -> {
            e.getUpstream().initChannel(outbound);
            ensureFrontendHandlers(inbound, outbound);
        }).attr(SocksContext.SOCKS_SVR, server).connect(e.getUpstream().getDestination()).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                if (e.getUpstream() instanceof SocksTcpUpstream) {
                    Channel failedOut = f.channel();
                    Socks5ClientHandler proxyHandler = failedOut == null ? null : failedOut.pipeline().get(Socks5ClientHandler.class);
                    if (proxyHandler == null || !proxyHandler.isDestinationCommandError()) {
                        ((SocksTcpUpstream) e.getUpstream()).getUpstreamSupport()
                                .recordFailure(org.rx.net.support.UpstreamSupport.Capability.TCP);
                    }
                }
                if (!inbound.isActive()) {
                    return;
                }
                if (!server.onReconnecting.isEmpty()) {
                    server.publishEvent(server.onReconnecting, e);
                    short[] attempts = reconnectionAttempts;
                    if (attempts == null) {
                        attempts = new short[]{0};
                    }
                    if (!e.isCancel() && attempts[0] < 16) {
                        attempts[0]++;
                        connect(inbound, dstAddrType, e, attempts);
                        return;
                    }
                }
                if (f.cause() instanceof ConnectTimeoutException) {
                    log.warn("socks5[{}] TCP connect {}[{}] fail\n{}", config.getListenPort(), e.getUpstream().getDestination(), e.getFirstDestination(), f.cause().getMessage());
                } else {
                    log.error("socks5[{}] TCP connect {}[{}] fail", config.getListenPort(), e.getUpstream().getDestination(), e.getFirstDestination(), f.cause());
                }
                inbound.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, dstAddrType)).addListener(ChannelFutureListener.CLOSE);
                return;
            }
            Channel outbound = f.channel();
            if (!inbound.isActive()) {
                outbound.close();
                return;
            }
            EndpointTracer.TCP.link(Sockets.getOriginRemoteAddress(inbound), outbound);
            Socks5ClientHandler proxyHandler;
            if (server.cipherRoute(e.getFirstDestination()) && (proxyHandler = outbound.pipeline().get(Socks5ClientHandler.class)) != null) {
                proxyHandler.setHandshakeCallback(() -> {
                    onBackendConnected(inbound, outbound, e);
                    relay(inbound, outbound, dstAddrType, e);
                });
                return;
            }

            relay(inbound, outbound, dstAddrType, e);
        });
        SocksContext.markCtx(inbound, outboundFuture, e);
    }

    private void ensureFrontendHandlers(Channel inbound, Channel outbound) {
        if (inbound.config() instanceof io.netty.channel.socket.SocketChannelConfig) {
            ((io.netty.channel.socket.SocketChannelConfig) inbound.config()).setAllowHalfClosure(true);
        }
        if (inbound.pipeline().get(SocksTcpFrontendRelayHandler.class) == null) {
            inbound.pipeline().addLast(SocksTcpFrontendRelayHandler.DEFAULT);
        }
        TcpBackpressureHandler.installPair(inbound, outbound);
    }

    private void onBackendConnected(Channel inbound, Channel outbound, SocksContext e) {
        SocksProxyServer server = Sockets.getAttr(inbound, SocksContext.SOCKS_SVR);
        SocksConfig config = server.config;
        SocketConfig upConf = e.getUpstream().getConfig();
        if (server.cipherRoute(e.getFirstDestination()) && upConf.getTransportFlags().has(TransportFlags.COMPRESS_BOTH)) {
            outbound.attr(SocketConfig.ATTR_CONF).set(upConf);
            Sockets.addBefore(outbound.pipeline(), Sockets.ZIP_DECODER, new CipherDecoder().channelHandlers());
            Sockets.addBefore(outbound.pipeline(), Sockets.ZIP_ENCODER, CipherEncoder.DEFAULT.channelHandlers());
            if (config.isDebug()) {
                log.info("socks5[{}] TCP {} => {} BACKEND_CIPHER", config.getListenPort(), inbound.localAddress(), outbound.remoteAddress());
            }
        }
    }

    private void relay(Channel inbound, Channel outbound, Socks5AddressType dstAddrType, SocksContext e) {
        // initChannel may change dstEp
        InetSocketAddress dstEp = e.getUpstream().getDestination();
        outbound.pipeline().addLast(SocksTcpBackendRelayHandler.DEFAULT);

        inbound.writeAndFlush(SUCCESS_CONNECT).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                Sockets.closeOnFlushed(f.channel());
                return;
            }

            SocksProxyServer server = Sockets.getAttr(inbound, SocksContext.SOCKS_SVR);
            SocksConfig config = server.getConfig();
            if (server.cipherRoute(e.getFirstDestination()) && config.getTransportFlags().has(TransportFlags.COMPRESS_BOTH)) {
                inbound.attr(SocketConfig.ATTR_CONF).set(config);
                Sockets.addBefore(inbound.pipeline(), Sockets.ZIP_DECODER, new CipherDecoder().channelHandlers());
                Sockets.addBefore(inbound.pipeline(), Sockets.ZIP_ENCODER, CipherEncoder.DEFAULT.channelHandlers());
                if (config.isDebug()) {
                    log.info("socks5[{}] TCP {} => {} FRONTEND_CIPHER", config.getListenPort(), inbound.localAddress(), outbound.remoteAddress());
                }
            }
            maybeBypassTcpCompression(inbound, outbound, e, config);
            log.debug("socks5[{}] TCP {} => {} connected, dstEp={}[{}]", config.getListenPort(), inbound.localAddress(), outbound.remoteAddress(), dstEp, e.getFirstDestination());
        });
    }

    private void maybeBypassTcpCompression(Channel inbound, Channel outbound, SocksContext e, SocksConfig config) {
        InetSocketAddress dstEp = e.getFirstDestination();
        if (!Sockets.shouldBypassTcpCompression(dstEp)) {
            return;
        }
        if (!Sockets.hasTcpCompressionHandlers(inbound) && !Sockets.hasTcpCompressionHandlers(outbound)) {
            return;
        }

        // The SOCKS command itself has already traversed this tunnel. Removing live zlib handlers here
        // would desync the peer's inflate state and corrupt the rest of the TCP stream.
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("socks.tcp.compress.bypass.deferred.count", 1D, "port=" + dstEp.getPort());
        }
        if (config.isDebug()) {
            log.info("socks5[{}] TCP {} => {} BYPASS_DEFERRED dstEp={} reason=live_zlib_stream",
                    config.getListenPort(), inbound.localAddress(), outbound.remoteAddress(), dstEp);
        }
    }
}
