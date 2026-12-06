package org.rx.net.socks;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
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
import io.netty.util.NetUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.EgressCodec;
import org.rx.net.SecurityMode;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.rss.tcp.AdaptiveUdpPort;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.rx.net.transport.core.wire.OpenClaimTable;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Server-side RSS Native v4 ("RXU4") hub implementing 0-RTT ticket issuance, atomic {@link OpenClaimTable}
 * deduplication, Scheme B multiplexed sessions, and RSS target routing without SOCKS5 framing on the wire (Z2).
 */
@Slf4j
public final class RssNativeHub implements AutoCloseable {
    static final String TCP_ATTACH_HANDLER = "rxRssNativeV4TcpAttach";
    private static final int MAX_SESSIONS = 4096;
    private static final long GRANT_TTL_SECONDS = 300L; // 5 min default (N3)
    private static final int GRANT_MAX_EARLY_BYTES = 4096;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static final class AuthLookupResult {
        final byte[] secret;
        final AuthResult authResult;

        AuthLookupResult(byte[] secret, AuthResult authResult) {
            this.secret = secret;
            this.authResult = authResult;
        }
    }

    private static final long SERVER_IDLE_REAPER_INTERVAL_MILLIS = 15_000L;
    private static final long DEFAULT_SERVER_SESSION_IDLE_MILLIS = 120_000L;
    private static final long DEFAULT_SERVER_FLOW_IDLE_MILLIS = 120_000L;
    private static final long DEFAULT_SERVER_DEAD_CARRIER_IDLE_MILLIS = 30_000L;

    private final SocksProxyServer server;
    private final SocksConfig config;
    private final long serverInstanceId;
    private final AtomicInteger serverGeneration = new AtomicInteger(1);
    private final AtomicLong ticketIdGen = new AtomicLong(1L);
    private final byte[] ticketSigningKey;
    private final OpenClaimTable claimTable;
    private final ConcurrentHashMap<Long, MultiplexTransportSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AuthLookupResult> sessionAuths = new ConcurrentHashMap<>();
    private final io.netty.util.concurrent.FastThreadLocal<java.util.ArrayList<MultiplexTransportSession>> activeReadBurstSessions =
            new io.netty.util.concurrent.FastThreadLocal<java.util.ArrayList<MultiplexTransportSession>>() {
                @Override
                protected java.util.ArrayList<MultiplexTransportSession> initialValue() {
                    return new java.util.ArrayList<>(8);
                }
            };
    private final Object reaperLock = new Object();
    private volatile java.util.concurrent.ScheduledFuture<?> reaperTask;
    private volatile boolean closed;

    RssNativeHub(SocksProxyServer server) {
        this.server = server;
        this.config = server.getConfig();
        long iid;
        do {
            iid = SECURE_RANDOM.nextLong();
        } while (iid == 0L);
        this.serverInstanceId = iid;
        this.ticketSigningKey = new byte[32];
        SECURE_RANDOM.nextBytes(this.ticketSigningKey);
        this.claimTable = new OpenClaimTable(
                OpenClaimTable.DEFAULT_MAX_ENTRIES,
                OpenClaimTable.DEFAULT_TOMBSTONE_TTL_MILLIS,
                RecoveryMemoryBudget.GLOBAL);
    }

    public long serverInstanceId() {
        return serverInstanceId;
    }

    public int serverGeneration() {
        return serverGeneration.get();
    }

    public int bumpGeneration() {
        return serverGeneration.incrementAndGet();
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    public OpenClaimTable claimTable() {
        return claimTable;
    }

    public MultiplexTransportSession findSession(long sessionId) {
        return sessions.get(sessionId);
    }

    /**
     * Issues a short-lived server-instance-bound {@link NativeProtocol.NativeGrant} for {@code peerId}.
     * Called strictly from authenticated FAST RPC ({@code RssRpcApp.issueNativeGrant}).
     */
    public NativeProtocol.NativeGrant issueNativeGrant(String peerId) {
        if (closed) {
            return null;
        }
        String effectivePeer = peerId == null ? "" : peerId;
        AuthLookupResult auth = lookupUserAuth(effectivePeer);
        if (auth == null) {
            byte[] psk = config.getRssTcpPsk() != null ? config.getRssTcpPsk() : TransportCoreCarrier.configuredRssTcpPsk();
            if (psk == null || psk.length == 0 || resolveUserForPsk(effectivePeer) == null) {
                return null;
            }
        }
        long nowSec = System.currentTimeMillis() / 1000L;
        long expSec = nowSec + GRANT_TTL_SECONDS;
        int gen = serverGeneration.get();
        long ticketId = ticketIdGen.getAndIncrement();
        int maxStreams = Math.max(1, config.getNativeMaxStreamsPerSession());
        int maxFlows = Math.max(1, config.getNativeMaxFlowsPerSession());
        int allowedProfilesMask = 0x0F; // all 4 enhanced profiles
        int allowedCarriersMask = (1 << UdpCarrierMode.DIRECT.wireId)
                | (1 << UdpCarrierMode.UDP_HOP.wireId)
                | (1 << UdpCarrierMode.UDP2RAW.wireId);
        int reqSecFlags = config.effectiveSecurityMode() == SecurityMode.FAST ? NativeProtocol.FLAG_AEAD : 0;

        byte[] earlySecret = NativeProtocol.deriveDeterministicEarlySecret(
                ticketSigningKey, serverInstanceId, gen, ticketId, effectivePeer);
        byte[] ticket = NativeProtocol.signGrantTicket(
                ticketSigningKey, serverInstanceId, gen, ticketId,
                nowSec, expSec, GRANT_MAX_EARLY_BYTES, maxStreams, maxFlows,
                allowedProfilesMask, allowedCarriersMask, reqSecFlags, effectivePeer, earlySecret);
        return new NativeProtocol.NativeGrant(
                serverInstanceId, gen, ticketId, nowSec, expSec,
                GRANT_MAX_EARLY_BYTES, maxStreams, maxFlows,
                allowedProfilesMask, allowedCarriersMask, reqSecFlags,
                effectivePeer, ticket, earlySecret);
    }

    // ---- Target Metadata Codec (opaque to Transport Core!) ----

    public static byte[] encodeTargetMetadata(InetSocketAddress target) {
        if (target == null) {
            return new byte[0];
        }
        String host = target.getHostString();
        int port = target.getPort();
        if (NetUtil.isValidIpV4Address(host)) {
            byte[] ip = NetUtil.createByteArrayFromIpAddressString(host);
            byte[] out = new byte[1 + 4 + 2];
            out[0] = 1;
            System.arraycopy(ip, 0, out, 1, 4);
            out[5] = (byte) (port >>> 8);
            out[6] = (byte) port;
            return out;
        }
        if (NetUtil.isValidIpV6Address(host)) {
            byte[] ip = NetUtil.createByteArrayFromIpAddressString(host);
            byte[] out = new byte[1 + 16 + 2];
            out[0] = 4;
            System.arraycopy(ip, 0, out, 1, 16);
            out[17] = (byte) (port >>> 8);
            out[18] = (byte) port;
            return out;
        }
        byte[] hb = host.getBytes(StandardCharsets.UTF_8);
        if (hb.length > 255) {
            throw new IllegalArgumentException("Host name exceeds 255 bytes");
        }
        byte[] out = new byte[1 + 1 + hb.length + 2];
        out[0] = 3;
        out[1] = (byte) hb.length;
        System.arraycopy(hb, 0, out, 2, hb.length);
        out[2 + hb.length] = (byte) (port >>> 8);
        out[3 + hb.length] = (byte) port;
        return out;
    }

    public static InetSocketAddress decodeTargetMetadata(byte[] meta) {
        if (meta == null || meta.length < 4) {
            return null;
        }
        int atyp = meta[0] & 0xFF;
        try {
            if (atyp == 1 && meta.length == 7) {
                byte[] ip = Arrays.copyOfRange(meta, 1, 5);
                int port = ((meta[5] & 0xFF) << 8) | (meta[6] & 0xFF);
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
            if (atyp == 4 && meta.length == 19) {
                byte[] ip = Arrays.copyOfRange(meta, 1, 17);
                int port = ((meta[17] & 0xFF) << 8) | (meta[18] & 0xFF);
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
            if (atyp == 3 && meta.length >= 4) {
                int len = meta[1] & 0xFF;
                if (meta.length != 2 + len + 2) {
                    return null;
                }
                String host = new String(meta, 2, len, StandardCharsets.UTF_8);
                int port = ((meta[2 + len] & 0xFF) << 8) | (meta[3 + len] & 0xFF);
                return InetSocketAddress.createUnresolved(host, port);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---- UDP & TCP Demux Hooks ----

    void installTcpFallbackAttachHandler(Channel tcpChannel) {
        if (closed) {
            return;
        }
        ChannelPipeline p = tcpChannel.pipeline();
        if (p.get(TCP_ATTACH_HANDLER) != null) {
            return;
        }
        NativeTcpAttachHandler handler = new NativeTcpAttachHandler();
        if (p.context(RssUdpFirstHub.TCP_ATTACH_HANDLER) != null) {
            p.addBefore(RssUdpFirstHub.TCP_ATTACH_HANDLER, TCP_ATTACH_HANDLER, handler);
        } else if (p.context(TransportCoreCarrier.HANDLER_NAME) != null) {
            p.addBefore(TransportCoreCarrier.HANDLER_NAME, TCP_ATTACH_HANDLER, handler);
        } else if (p.context(EgressCodec.INNER_ANCHOR) != null) {
            p.addAfter(EgressCodec.INNER_ANCHOR, TCP_ATTACH_HANDLER, handler);
        } else if (p.context(EgressCodec.AUTO_DETECTOR_NAME) != null) {
            p.addAfter(EgressCodec.AUTO_DETECTOR_NAME, TCP_ATTACH_HANDLER, handler);
        } else {
            p.addLast(TCP_ATTACH_HANDLER, handler);
        }
    }

    /**
     * Dispatches incoming UDP packets belonging to Native v4 ("RXU4" or envelope ver==4).
     * Returns {@code true} if consumed (caller handles packet release contract just like {@code RssUdpFirstHub}).
     */
    boolean dispatchUdpDatagram(Channel ingressChannel, DatagramPacket packet) {
        return dispatchUdpDatagram(ingressChannel, packet, false);
    }

    boolean dispatchUdpDatagram(Channel ingressChannel, DatagramPacket packet, boolean partOfReadBurst) {
        if (closed) {
            return false;
        }
        ByteBuf data = packet.content();
        int readable = data.readableBytes();
        if (readable < 6) {
            return false;
        }
        int pos = data.readerIndex();
        int first4 = data.getInt(pos);
        if (first4 == NativeProtocol.MAGIC
                && data.getUnsignedByte(pos + 4) == NativeProtocol.VERSION
                && data.getUnsignedByte(pos + 5) == NativeProtocol.PKT_SESSION_OPEN) {
            handleUdpSessionOpen(ingressChannel, packet.sender(), data);
            return true;
        }
        int ver = (data.getUnsignedByte(pos) >>> 4) & 0x0F;
        if (ver == NativeProtocol.VERSION && readable >= NativeProtocol.ENVELOPE_OVERHEAD_BYTES) {
            long sid = data.getLong(pos + 2);
            MultiplexTransportSession session = sessions.get(sid);
            if (session != null) {
                if (partOfReadBurst && session.eventLoop().inEventLoop()) {
                    if (session.markReadBurstQueued()) {
                        activeReadBurstSessions.get().add(session);
                    }
                    session.onServerUdpPacket(ingressChannel, packet.sender(), data.retain(), true);
                } else {
                    session.onServerUdpPacket(ingressChannel, packet.sender(), data.retain(), false);
                }
                return true;
            }
        }
        return false;
    }

    void onIngressReadComplete() {
        java.util.ArrayList<MultiplexTransportSession> touched = activeReadBurstSessions.getIfExists();
        if (touched == null || touched.isEmpty()) {
            return;
        }
        try {
            for (int i = 0, n = touched.size(); i < n; i++) {
                MultiplexTransportSession session = touched.get(i);
                session.onServerUdpReadComplete();
            }
        } finally {
            touched.clear();
        }
    }

    private void handleUdpSessionOpen(Channel ingressChannel, InetSocketAddress sender, ByteBuf packet) {
        if (closed || sender == null) {
            return;
        }
        int rxBytes = packet.readableBytes();
        final AuthLookupResult[] resolved = new AuthLookupResult[1];
        NativeProtocol.DecodedSessionOpen dec = decodeSessionOpenWithAuth(packet, resolved);
        if (dec == null || resolved[0] == null || !validateServerPolicy(dec.open)) {
            return;
        }
        MultiplexTransportSession existing = sessions.get(dec.open.sessionId);
        if (existing != null) {
            if (!existing.isClosed() && !existing.isClientConfirmed()
                    && existing.peerId().equals(dec.open.peerId)
                    && existing.matchesClientNonce(dec.open.clientNonce)) {
                int earlyDecision = dec.warmGrantRejected ? NativeProtocol.EARLY_REJECTED_NOT_EXECUTED
                        : (dec.earlyDecrypted ? NativeProtocol.EARLY_ACCEPTED_BUFFERED : NativeProtocol.EARLY_NONE);
                NativeProtocol.OpenResult cachedInitRes = existing.initialOpenResult();
                ByteBuf ack = existing.buildServerSessionAck(ingressChannel.alloc(), earlyDecision, cachedInitRes);
                if (existing.tryConsumeAntiAmp(rxBytes, ack.readableBytes())) {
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

        EventLoop loop = ingressChannel.eventLoop();
        AuthLookupResult authInfo = resolved[0];
        int primaryPort = resolvePrimaryServerUdpPort(dec.open.carrierMode, ingressChannel);
        int aliasPort = resolveAliasServerUdpPort(dec.open.carrierMode, primaryPort);

        Runnable createTask = () -> {
            if (closed) {
                return;
            }
            MultiplexTransportSession race = sessions.get(dec.open.sessionId);
            if (race != null) {
                if (!race.isClosed() && !race.isClientConfirmed()
                        && race.peerId().equals(dec.open.peerId)
                        && race.matchesClientNonce(dec.open.clientNonce)) {
                    int ed = dec.warmGrantRejected ? NativeProtocol.EARLY_REJECTED_NOT_EXECUTED
                            : (dec.earlyDecrypted ? NativeProtocol.EARLY_ACCEPTED_BUFFERED : NativeProtocol.EARLY_NONE);
                    ByteBuf ack = race.buildServerSessionAck(ingressChannel.alloc(), ed, race.initialOpenResult());
                    if (race.tryConsumeAntiAmp(rxBytes, ack.readableBytes())) {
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
            if (!server.getCoreReplayCache().recordIfAbsent(dec.open.clientNonce)) {
                return;
            }
            MultiplexTransportSession session = createServerSession(
                    loop, dec, authInfo, ingressChannel, sender, primaryPort, aliasPort, null);
            if (session == null) {
                return;
            }
            int earlyDecision;
            NativeProtocol.OpenResult initRes = null;
            if (dec.warmGrantRejected) {
                earlyDecision = NativeProtocol.EARLY_REJECTED_NOT_EXECUTED;
                if (dec.open.initialOpen != null) {
                    initRes = new NativeProtocol.OpenResult(
                            dec.open.initialOpen.targetId, dec.open.initialOpen.openId,
                            dec.open.initialOpen.isDatagram(), NativeProtocol.OPEN_STATUS_NOT_EXECUTED,
                            NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
                    session.recordInitialOpenResult(initRes);
                }
            } else if (dec.earlyDecrypted) {
                earlyDecision = NativeProtocol.EARLY_ACCEPTED_BUFFERED;
            } else {
                earlyDecision = NativeProtocol.EARLY_NONE;
            }

            if (!dec.warmGrantRejected && dec.open.initialOpen != null) {
                session.processServerInitialOpenSyncWindow(dec.open.initialOpen, dec.earlyDecrypted);
                initRes = session.finishInitialOpenSyncWindow();
            }

            ByteBuf ack = session.buildServerSessionAck(ingressChannel.alloc(), earlyDecision, initRes);
            if (session.tryConsumeAntiAmp(rxBytes, ack.readableBytes())) {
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

    private MultiplexTransportSession createServerSession(EventLoop loop,
                                                          NativeProtocol.DecodedSessionOpen dec,
                                                          AuthLookupResult authInfo,
                                                          Channel initialUdp,
                                                          InetSocketAddress clientUdpAddr,
                                                          int primaryPort,
                                                          int aliasPort,
                                                          Channel initialTcp) {
        long sid = dec.open.sessionId;
        // S08: Populate auth before publishing session and use conditional remove(sid, created) in close callback
        // so a losing putIfAbsent race calling session.close() NEVER removes the winning session or its auth!
        sessionAuths.putIfAbsent(sid, authInfo);
        final MultiplexTransportSession[] createdRef = new MultiplexTransportSession[1];
        MultiplexTransportSession session = MultiplexTransportSession.createServer(
                loop, config, dec, authInfo.secret, initialUdp, clientUdpAddr,
                primaryPort, aliasPort, initialTcp,
                serverInstanceId, serverGeneration.get(), claimTable,
                openHandler, RecoveryMemoryBudget.GLOBAL,
                () -> {
                    MultiplexTransportSession self = createdRef[0];
                    if (self != null && sessions.remove(sid, self)) {
                        sessionAuths.remove(sid, authInfo);
                    }
                });
        createdRef[0] = session;
        MultiplexTransportSession prev = sessions.putIfAbsent(sid, session);
        if (prev != null) {
            session.close();
            return prev;
        }
        sessionAuths.put(sid, authInfo);
        ensureReaperStarted();
        return session;
    }

    private void ensureReaperStarted() {
        if (reaperTask != null || closed) {
            return;
        }
        synchronized (reaperLock) {
            if (reaperTask == null && !closed) {
                reaperTask = org.rx.core.Tasks.schedulePeriod(this::reapIdleSessions, SERVER_IDLE_REAPER_INTERVAL_MILLIS);
            }
        }
    }

    void reapIdleSessions() {
        if (closed || sessions.isEmpty()) {
            return;
        }
        long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        long sessionIdleMs = Math.max(5_000L, Long.getLong("app.rss.native.serverIdleSessionTimeoutMillis", DEFAULT_SERVER_SESSION_IDLE_MILLIS));
        long flowIdleMs = Math.max(5_000L, Long.getLong("app.rss.native.datagramFlowIdleTimeoutMillis", DEFAULT_SERVER_FLOW_IDLE_MILLIS));
        for (Map.Entry<Long, MultiplexTransportSession> e : sessions.entrySet()) {
            MultiplexTransportSession s = e.getValue();
            if (s == null || s.isClosed()) {
                if (sessions.remove(e.getKey(), s)) {
                    sessionAuths.remove(e.getKey());
                }
                continue;
            }
            // S08: Never read non-thread-safe IntObjectHashMap (streams/flows) off-EventLoop;
            // schedule flow reaping + idle session re-verification strictly on session.eventLoop().
            s.reapIfIdle(now, sessionIdleMs, DEFAULT_SERVER_DEAD_CARRIER_IDLE_MILLIS, flowIdleMs);
        }
    }

    private boolean validateServerPolicy(NativeProtocol.SessionOpen open) {
        if (open == null) {
            return false;
        }
        boolean aead = (open.sessionFlags & NativeProtocol.FLAG_AEAD) != 0;
        boolean protectedPsk = config.getTransportFlags() != null
                && config.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
        if ((protectedPsk || config.effectiveSecurityMode() == SecurityMode.FAST) && !aead) {
            return false;
        }
        return true;
    }

    // ---- Server Business Adapter (RSS target connect & UDP relay; ZERO SOCKS5 wire bytes!) ----

    private final MultiplexTransportSession.ServerOpenHandler openHandler = new MultiplexTransportSession.ServerOpenHandler() {
        @Override
        public void onOpenStream(MultiplexTransportSession session,
                                 MultiplexStreamChannel streamChannel,
                                 NativeProtocol.OpenRequest request,
                                 OpenClaimTable.ClaimRecord claimRecord,
                                 Consumer<NativeProtocol.OpenResult> resultCallback) {
            InetSocketAddress target = decodeTargetMetadata(request.metadata);
            if (target == null || target.getPort() <= 0 || target.getPort() > 65535) {
                resultCallback.accept(new NativeProtocol.OpenResult(
                        request.targetId, request.openId, false,
                        NativeProtocol.OPEN_STATUS_INVALID_REQUEST, NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            streamChannel.attr(SocksContext.SOCKS_SVR).set(server);
            if (session.isAead()) {
                streamChannel.attr(TransportCoreCarrier.ATTR_AEAD_AUTHENTICATED).set(Boolean.TRUE);
            }
            AuthLookupResult auth = sessionAuths.get(session.sessionId());
            SocksUser user = auth != null && auth.authResult != null && auth.authResult.getUser() != null
                    ? auth.authResult.getUser() : SocksUser.ANONYMOUS;
            TrafficUser trafficUser = auth != null && auth.authResult != null
                    ? auth.authResult.getTrafficUser() : null;
            if (server.isTrafficBindingEnabled()) {
                ProxyManageHandler manage = new ProxyManageHandler(config.getTrafficShapingInterval());
                streamChannel.pipeline().addLast(ProxyManageHandler.class.getSimpleName(), manage);
                ChannelHandlerContext mctx = streamChannel.pipeline().context(manage);
                if (mctx != null) {
                    manage.setUser(user, trafficUser, mctx);
                }
            }
            if (config.getReadTimeoutSeconds() > 0 || config.getWriteTimeoutSeconds() > 0
                    || config.getTcpIdleTimeoutSeconds() > 0) {
                streamChannel.pipeline().addLast(ProxyChannelIdleHandler.class.getSimpleName(),
                        new ProxyChannelIdleHandler(config.getReadTimeoutSeconds(),
                                config.getWriteTimeoutSeconds(), config.getTcpIdleTimeoutSeconds()));
            }
            streamChannel.pipeline().addLast(SocksTcpFrontendRelayHandler.DEFAULT);
            server.activeChannels.incrementAndGet();
            streamChannel.closeFuture().addListener(f -> server.activeChannels.updateAndGet(v -> v > 0 ? v - 1 : 0));

            if (config.requiresTcpCipher(target.getPort()) && !session.isAead()) {
                resultCallback.accept(new NativeProtocol.OpenResult(
                        request.targetId, request.openId, false,
                        NativeProtocol.OPEN_STATUS_DENIED, NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            InetSocketAddress srcAddr = streamChannel.remoteAddress() instanceof InetSocketAddress
                    ? (InetSocketAddress) streamChannel.remoteAddress() : new InetSocketAddress("127.0.0.1", 0);
            SocksContext e = SocksContext.getCtx(srcAddr, target);
            e.setUpstream(new Upstream(target, config));
            if (trafficUser != null) {
                SocksUserTraffic.attach(e, trafficUser, null);
            }
            server.publishEvent(server.onTcpRoute, e);
            if (e.isCancel() || e.getUpstream() == null) {
                resultCallback.accept(new NativeProtocol.OpenResult(
                        request.targetId, request.openId, false,
                        NativeProtocol.OPEN_STATUS_DENIED, NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            SocketConfig effectiveConf = e.getUpstream().getConfig() != null ? e.getUpstream().getConfig() : config;
            ChannelFuture outFuture = Sockets.bootstrap(streamChannel.eventLoop(), effectiveConf,
                            e.getUpstream().connectAddressHint(), outbound -> {
                                e.getUpstream().initChannel(outbound);
                                outbound.pipeline().addLast(SocksTcpBackendRelayHandler.DEFAULT);
                            })
                    .attr(SocksContext.SOCKS_SVR, server)
                    .connect(e.getUpstream().getDestination());
            SocksContext.markCtx(streamChannel, outFuture, e);
            streamChannel.closeFuture().addListener(cf -> {
                if (!outFuture.isDone()) {
                    outFuture.channel().close();
                } else if (outFuture.isSuccess() && outFuture.channel().isOpen()) {
                    Sockets.closeOnFlushed(outFuture.channel());
                }
            });
            outFuture.addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    resultCallback.accept(new NativeProtocol.OpenResult(
                            request.targetId, request.openId, false,
                            NativeProtocol.OPEN_STATUS_CONNECT_FAILED, NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                    return;
                }
                Channel outbound = f.channel();
                if (!streamChannel.isOpen()) {
                    outbound.close();
                    return;
                }
                if (outbound.config() instanceof io.netty.channel.socket.SocketChannelConfig) {
                    ((io.netty.channel.socket.SocketChannelConfig) outbound.config()).setAllowHalfClosure(true);
                }
                org.rx.net.TcpBackpressureHandler.installPair(streamChannel, outbound);
                outbound.closeFuture().addListener(cf -> {
                    if (streamChannel.isOpen()) {
                        Sockets.closeOnFlushed(streamChannel);
                    }
                });
                resultCallback.accept(new NativeProtocol.OpenResult(
                        request.targetId, request.openId, false,
                        NativeProtocol.OPEN_STATUS_OK, NativeProtocol.EARLY_NONE, 0L));
            });
        }

        @Override
        public void onOpenDatagramFlow(MultiplexTransportSession session,
                                       MultiplexTransportSession.DatagramFlowHandle flowHandle,
                                       NativeProtocol.OpenRequest request,
                                       OpenClaimTable.ClaimRecord claimRecord,
                                       Consumer<NativeProtocol.OpenResult> resultCallback) {
            AuthLookupResult auth = sessionAuths.get(session.sessionId());
            final TrafficUser trafficUser = auth != null && auth.authResult != null
                    && auth.authResult.user instanceof TrafficUser ? (TrafficUser) auth.authResult.user : null;
            final InetSocketAddress flowSrcAddr = session.udpPeerPrimary() != null
                    ? session.udpPeerPrimary() : new InetSocketAddress("127.0.0.1", 0);
            final SocksContext flowTrafficCtx = trafficUser != null
                    ? SocksContext.getCtx(flowSrcAddr, flowSrcAddr) : null;
            if (flowTrafficCtx != null) {
                SocksUserTraffic.attach(flowTrafficCtx, trafficUser, null);
            }

            // Bind dedicated outbound UDP socket on session.eventLoop() for this independent DatagramFlow
            Bootstrap b = new Bootstrap()
                    .group(session.eventLoop())
                    .channel(Sockets.udpChannelClass())
                    .option(ChannelOption.RCVBUF_ALLOCATOR, Sockets.udpRecvAllocator(65536))
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                                    if (flowHandle.isClosed()) {
                                        return;
                                    }
                                    // Wrap outbound response with RFC1928 SOCKS5 UDP header so client proxy sees exact sender!
                                    InetSocketAddress sender = msg.sender();
                                    ByteBuf content = msg.content();
                                    int payloadBytes = content.readableBytes();
                                    ByteBuf wrapped = encodeRfc1928UdpHeader(ctx.alloc(), sender, content);
                                    try {
                                        if (flowHandle.sendDatagram(wrapped) && flowTrafficCtx != null && payloadBytes > 0) {
                                            SocksUserTraffic.recordRead(ctx.channel(), flowTrafficCtx, payloadBytes, 1L);
                                        }
                                    } finally {
                                        wrapped.release();
                                    }
                                }
                            });
                        }
                    });
            b.bind(0).addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    resultCallback.accept(new NativeProtocol.OpenResult(
                            request.targetId, request.openId, true,
                            NativeProtocol.OPEN_STATUS_CONNECT_FAILED, NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                    return;
                }
                Channel outUdp = f.channel();
                // S05: Always close dedicated outUdp socket when flow or session closes (fixes UDP FD leak!).
                flowHandle.setCloseListener(() -> {
                    if (outUdp.isOpen()) {
                        outUdp.close();
                    }
                });
                if (flowHandle.isClosed()) {
                    outUdp.close();
                    return;
                }
                flowHandle.setInboundListener(buf -> {
                    try {
                        if (!outUdp.isActive()) {
                            return;
                        }
                        DecodedRfc1928 decoded = decodeRfc1928UdpPacket(buf);
                        if (decoded == null || decoded.dst == null || !decoded.payload.isReadable()) {
                            return;
                        }
                        // S05: Enforce protected UDP port encryption and server.onUdpRoute (including raw UDP 53 DNS policy!).
                        if (config.requiresUdpCipher(decoded.dst.getPort()) && !session.isAead()) {
                            return;
                        }
                        InetSocketAddress targetDst = decoded.dst;
                        if (!server.onUdpRoute.isEmpty()) {
                            SocksContext e = SocksContext.getCtx(flowSrcAddr, decoded.dst);
                            e.setUpstream(new Upstream(decoded.dst, config));
                            if (trafficUser != null) {
                                SocksUserTraffic.attach(e, trafficUser, null);
                            }
                            try {
                                server.publishEvent(server.onUdpRoute, e);
                            } catch (Throwable denied) {
                                log.debug("Native v4 datagram flow {} denied target {} by onUdpRoute: {}",
                                        flowHandle.flowId(), decoded.dst, denied.getMessage());
                                return;
                            }
                            if (e.isCancel() || e.getUpstream() == null || e.getUpstream().getDestination() == null) {
                                return;
                            }
                            targetDst = e.getUpstream().getDestination();
                        }
                        int bytes = decoded.payload.readableBytes();
                        outUdp.writeAndFlush(new DatagramPacket(decoded.payload.retain(), targetDst));
                        if (flowTrafficCtx != null && bytes > 0) {
                            SocksUserTraffic.recordWrite(outUdp, flowTrafficCtx, bytes, 1L);
                        }
                    } finally {
                        buf.release();
                    }
                });
                resultCallback.accept(new NativeProtocol.OpenResult(
                        request.targetId, request.openId, true,
                        NativeProtocol.OPEN_STATUS_OK, NativeProtocol.EARLY_NONE, 0L));
            });
        }
    };

    private static final class DecodedRfc1928 {
        final InetSocketAddress dst;
        final ByteBuf payload;

        DecodedRfc1928(InetSocketAddress dst, ByteBuf payload) {
            this.dst = dst;
            this.payload = payload;
        }
    }

    private static DecodedRfc1928 decodeRfc1928UdpPacket(ByteBuf buf) {
        if (buf == null || buf.readableBytes() < 10) {
            return null;
        }
        int ridx = buf.readerIndex();
        int atyp = buf.getUnsignedByte(ridx + 3);
        try {
            if (atyp == 1 && buf.readableBytes() >= 10) {
                byte[] ip = new byte[4];
                buf.getBytes(ridx + 4, ip);
                int port = buf.getUnsignedShort(ridx + 8);
                return new DecodedRfc1928(new InetSocketAddress(InetAddress.getByAddress(ip), port),
                        buf.slice(ridx + 10, buf.readableBytes() - 10));
            }
            if (atyp == 4 && buf.readableBytes() >= 22) {
                byte[] ip = new byte[16];
                buf.getBytes(ridx + 4, ip);
                int port = buf.getUnsignedShort(ridx + 20);
                return new DecodedRfc1928(new InetSocketAddress(InetAddress.getByAddress(ip), port),
                        buf.slice(ridx + 22, buf.readableBytes() - 22));
            }
            if (atyp == 3 && buf.readableBytes() >= 7) {
                int len = buf.getUnsignedByte(ridx + 4);
                if (buf.readableBytes() < 5 + len + 2) {
                    return null;
                }
                byte[] hb = new byte[len];
                buf.getBytes(ridx + 5, hb);
                int port = buf.getUnsignedShort(ridx + 5 + len);
                String host = new String(hb, StandardCharsets.UTF_8);
                return new DecodedRfc1928(new InetSocketAddress(host, port),
                        buf.slice(ridx + 7 + len, buf.readableBytes() - 7 - len));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static ByteBuf encodeRfc1928UdpHeader(io.netty.buffer.ByteBufAllocator alloc,
                                                 InetSocketAddress sender, ByteBuf payload) {
        byte[] addr = sender.getAddress().getAddress();
        int hdrLen = 4 + addr.length + 2;
        ByteBuf out = alloc.ioBuffer(hdrLen + payload.readableBytes());
        out.writeZero(3);
        out.writeByte(addr.length == 4 ? 1 : 4);
        out.writeBytes(addr);
        out.writeShort(sender.getPort());
        out.writeBytes(payload, payload.readerIndex(), payload.readableBytes());
        return out;
    }

    // ---- Auth Lookups (Fail-Closed, identical to RssUdpFirstHub T03) ----

    private NativeProtocol.DecodedSessionOpen decodeSessionOpenWithAuth(ByteBuf packet, AuthLookupResult[] outAuth) {
        long nowSec = System.currentTimeMillis() / 1000L;
        int curGen = serverGeneration.get();
        NativeProtocol.GrantVerifier gv = (tk, peer) -> {
            NativeProtocol.NativeGrant g = NativeProtocol.verifyGrantTicket(
                    tk, ticketSigningKey, serverInstanceId, curGen, nowSec);
            return (g != null && g.peerId.equals(peer)) ? g : null;
        };
        NativeProtocol.DecodedSessionOpen dec = NativeProtocol.decodeAndVerifySessionOpen(packet, peerId -> {
            AuthLookupResult res = lookupUserAuth(peerId);
            if (res != null) {
                outAuth[0] = res;
                return res.secret;
            }
            return null;
        }, gv);
        if (dec != null) {
            return dec;
        }
        byte[] psk = config.getRssTcpPsk() != null ? config.getRssTcpPsk() : TransportCoreCarrier.configuredRssTcpPsk();
        if (psk != null && psk.length > 0) {
            outAuth[0] = null;
            dec = NativeProtocol.decodeAndVerifySessionOpen(packet, peerId -> psk, gv);
            if (dec != null) {
                AuthResult userRes = resolveUserForPsk(dec.open.peerId);
                if (userRes != null) {
                    outAuth[0] = new AuthLookupResult(psk, userRes);
                    return dec;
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
        byte[] secretBytes = (secret == null || secret.isEmpty()) ? null : secret.getBytes(StandardCharsets.UTF_8);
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
        return null;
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
        return config.getListenPort();
    }

    private int resolveAliasServerUdpPort(UdpCarrierMode mode, int primaryPort) {
        if (mode == UdpCarrierMode.UDP_HOP) {
            if (config.isUdpHop() && config.isRedirectUdpHops()
                    && config.getDailyPortFirst() > 0
                    && config.getDailyPortLast() > config.getDailyPortFirst()) {
                return config.getDailyPortLast();
            }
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
        UdpRelayGroupManager gm = server.getUdpRelayGroupManager();
        return gm != null ? gm.getFixedChannel() : null;
    }

    // ---- Server TCP Fallback Attach Handler for "RXU4" ----

    private final class NativeTcpAttachHandler extends ByteToMessageDecoder {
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
            if (in.getInt(pos) != NativeProtocol.MAGIC || in.getUnsignedByte(pos + 4) != NativeProtocol.VERSION) {
                ctx.pipeline().remove(this);
                return;
            }
            int pktType = in.getUnsignedByte(pos + 5);
            if (pktType == NativeProtocol.PKT_TCP_BIND) {
                int peerLenOff = NativeProtocol.TCP_BIND_FIXED_BEFORE_PEER;
                if (readable < peerLenOff + 1) {
                    return;
                }
                int peerLen = in.getUnsignedByte(pos + peerLenOff);
                if (peerLen > NativeProtocol.MAX_PEER_ID_BYTES) {
                    ctx.close();
                    return;
                }
                int totalLen = peerLenOff + 1 + peerLen + NativeProtocol.AUTH_TAG_BYTES;
                if (readable < totalLen) {
                    return;
                }
                ByteBuf preface = in.readSlice(totalLen);
                UdpFirstProtocol.TcpBind bind = NativeProtocol.decodeTcpBindUnverified(preface);
                if (bind == null) {
                    ctx.close();
                    return;
                }
                MultiplexTransportSession session = sessions.get(bind.sessionId);
                if (session == null || session.isClosed()
                        || !session.peerId().equals(bind.peerId)
                        || !session.matchesClientNonce(bind.clientNonce)
                        || !session.verifyTcpBindMac(preface)
                        || bind.epoch < session.currentEpoch()) {
                    ctx.close();
                    return;
                }
                Channel tcp = ctx.channel();
                tcp.config().setAutoRead(false);
                stripNonEgressHandlers(tcp.pipeline(), this);
                tcp.pipeline().remove(this);
                session.stageAndVerifyServerFallbackTcp(tcp, bind.epoch, bind.bindChallenge);
                return;
            }
            if (pktType == NativeProtocol.PKT_SESSION_OPEN) {
                if (readable < 8) {
                    return;
                }
                int bodyLen = in.getUnsignedShort(pos + 6);
                int totalLen = 8 + bodyLen + NativeProtocol.AUTH_TAG_BYTES;
                if (readable < totalLen) {
                    return;
                }
                ByteBuf preface = in.readSlice(totalLen);
                final AuthLookupResult[] resolved = new AuthLookupResult[1];
                NativeProtocol.DecodedSessionOpen dec = decodeSessionOpenWithAuth(preface, resolved);
                if (dec == null || resolved[0] == null || !validateServerPolicy(dec.open)) {
                    ctx.close();
                    return;
                }
                if (sessions.containsKey(dec.open.sessionId) || sessions.size() >= MAX_SESSIONS
                        || !server.getCoreReplayCache().recordIfAbsent(dec.open.clientNonce)) {
                    ctx.close();
                    return;
                }
                Channel tcp = ctx.channel();
                stripNonEgressHandlers(tcp.pipeline(), this);
                Channel defUdp = defaultServerUdpChannel();
                int primaryPort = resolvePrimaryServerUdpPort(dec.open.carrierMode, defUdp);
                int aliasPort = resolveAliasServerUdpPort(dec.open.carrierMode, primaryPort);
                MultiplexTransportSession session = createServerSession(
                        tcp.eventLoop(), dec, resolved[0], defUdp, null, primaryPort, aliasPort, tcp);
                if (session == null) {
                    ctx.close();
                    return;
                }
                int earlyDecision = dec.warmGrantRejected ? NativeProtocol.EARLY_REJECTED_NOT_EXECUTED
                        : (dec.earlyDecrypted ? NativeProtocol.EARLY_ACCEPTED_FORWARDED : NativeProtocol.EARLY_NONE);
                NativeProtocol.OpenResult initRes = null;
                if (dec.warmGrantRejected && dec.open.initialOpen != null) {
                    initRes = new NativeProtocol.OpenResult(
                            dec.open.initialOpen.targetId, dec.open.initialOpen.openId,
                            dec.open.initialOpen.isDatagram(), NativeProtocol.OPEN_STATUS_NOT_EXECUTED,
                            NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
                    session.recordInitialOpenResult(initRes);
                } else if (!dec.warmGrantRejected && dec.open.initialOpen != null) {
                    session.processServerInitialOpenSyncWindow(dec.open.initialOpen, dec.earlyDecrypted);
                    initRes = session.finishInitialOpenSyncWindow();
                }
                ByteBuf ack = session.buildServerSessionAck(tcp.alloc(), earlyDecision, initRes);
                int len = ack.readableBytes();
                ByteBuf framed = tcp.alloc().ioBuffer(2 + len, 2 + len);
                framed.writeShort(len);
                framed.writeBytes(ack);
                ack.release();
                tcp.writeAndFlush(framed);
                tcp.pipeline().remove(this);
                return;
            }
            ctx.close();
        }

        private void stripNonEgressHandlers(ChannelPipeline p, ChannelHandler keepSelf) {
            boolean pastSelf = false;
            java.util.List<String> toRemove = new java.util.ArrayList<>();
            for (Map.Entry<String, ChannelHandler> entry : p) {
                ChannelHandler h = entry.getValue();
                if (h == keepSelf) {
                    pastSelf = true;
                    continue;
                }
                if (pastSelf || h instanceof ProxyManageHandler || h instanceof ProxyChannelIdleHandler) {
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

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        java.util.concurrent.ScheduledFuture<?> task = reaperTask;
        reaperTask = null;
        if (task != null) {
            task.cancel(false);
        }
        for (MultiplexTransportSession s : sessions.values().toArray(new MultiplexTransportSession[0])) {
            s.closeAndWait(2_000L);
        }
        sessions.clear();
        sessionAuths.clear();
        claimTable.clear();
        Arrays.fill(ticketSigningKey, (byte) 0);
    }
}
