package org.rx.net.transport.core.multiplex;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.FastThreadLocal;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Tasks;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.rx.net.transport.core.wire.OpenClaimTable;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Reusable server-side Native v4 ("RXU4") session acceptor extracted from {@code RssNativeHub}.
 * Handles authentication, nonce replay protection, 3x anti-amplification, {@link OpenClaimTable},
 * atomic parent-session / active-stream quota reservation, {@code TCP_BIND} staging (preserving
 * coalesced trailing bytes), unconfirmed session TTL eviction, and idle session reaping.
 * <p>
 * Remains completely business-agnostic: target decoding, SOCKS proxying, and RPC dispatch stay
 * inside the caller's {@link MultiplexTransportSession.ServerOpenHandler}.
 */
@Slf4j
public final class NativeSessionAcceptor implements AutoCloseable {
    public static final int DEFAULT_MAX_SESSIONS = 4096;
    private static final long SERVER_IDLE_REAPER_INTERVAL_MILLIS = 15_000L;
    private static final long CONTROL_REAPER_INTERVAL_MILLIS = 2_000L;
    private static final long DEFAULT_SERVER_SESSION_IDLE_MILLIS = 120_000L;
    private static final long DEFAULT_SERVER_FLOW_IDLE_MILLIS = 120_000L;
    private static final long DEFAULT_SERVER_DEAD_CARRIER_IDLE_MILLIS = 30_000L;

    public interface AuthResolver {
        AuthRecord decodeSessionOpen(ByteBuf packet, NativeProtocol.GrantVerifier grantVerifier);
    }

    public static final class AuthRecord {
        public final NativeProtocol.DecodedSessionOpen decoded;
        public final byte[] secret;
        public final Object principal;

        public AuthRecord(NativeProtocol.DecodedSessionOpen decoded, byte[] secret, Object principal) {
            this.decoded = decoded;
            this.secret = secret;
            this.principal = principal;
        }
    }

    public interface PortResolver {
        int resolvePrimaryUdpPort(UdpCarrierMode mode, Channel ingressChannel);

        int resolveAliasUdpPort(UdpCarrierMode mode, int primaryPort);
    }

    public interface PipelineStripper {
        void strip(ChannelPipeline pipeline, ChannelHandler keepSelf);
    }

    private final long serverInstanceId;
    private final Supplier<Integer> serverGenerationSupplier;
    private final MultiplexSocketSnapshot socketSnapshot;
    private final OpenClaimTable claimTable;
    private final Supplier<TransportCoreCarrier.NonceReplayCache> replayCacheSupplier;
    private final AuthResolver authResolver;
    private final NativeProtocol.GrantVerifier grantVerifier;
    private final Predicate<NativeProtocol.SessionOpen> policyValidator;
    private final MultiplexTransportSession.ServerOpenHandler openHandler;
    private final PortResolver portResolver;
    private final Supplier<Channel> defaultUdpChannelSupplier;
    private final RecoveryMemoryBudget memoryBudget;
    private final int maxSessions;
    private final int maxActiveStreams;
    private final long unconfirmedSessionTtlMillis;
    private final long reaperIntervalMillis;

    private final ConcurrentHashMap<Long, MultiplexTransportSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AuthRecord> sessionAuths = new ConcurrentHashMap<>();
    private final AtomicInteger reservedSessionCount = new AtomicInteger();
    private final AtomicInteger reservedStreamCount = new AtomicInteger();
    private final FastThreadLocal<ArrayList<MultiplexTransportSession>> activeReadBurstSessions =
            new FastThreadLocal<ArrayList<MultiplexTransportSession>>() {
                @Override
                protected ArrayList<MultiplexTransportSession> initialValue() {
                    return new ArrayList<>(8);
                }
            };
    private final Object reaperLock = new Object();
    private volatile ScheduledFuture<?> reaperTask;
    private volatile boolean closed;

    public NativeSessionAcceptor(long serverInstanceId,
                                 Supplier<Integer> serverGenerationSupplier,
                                 MultiplexSocketSnapshot socketSnapshot,
                                 OpenClaimTable claimTable,
                                 Supplier<TransportCoreCarrier.NonceReplayCache> replayCacheSupplier,
                                 AuthResolver authResolver,
                                 NativeProtocol.GrantVerifier grantVerifier,
                                 Predicate<NativeProtocol.SessionOpen> policyValidator,
                                 MultiplexTransportSession.ServerOpenHandler openHandler,
                                 PortResolver portResolver,
                                 Supplier<Channel> defaultUdpChannelSupplier,
                                 RecoveryMemoryBudget memoryBudget,
                                 int maxSessions,
                                 int maxActiveStreams,
                                 long unconfirmedSessionTtlMillis) {
        this.serverInstanceId = serverInstanceId;
        this.serverGenerationSupplier = serverGenerationSupplier;
        this.socketSnapshot = socketSnapshot == null ? MultiplexSocketSnapshot.fromSocksConfig(null) : socketSnapshot;
        this.claimTable = claimTable;
        this.replayCacheSupplier = replayCacheSupplier;
        this.authResolver = authResolver;
        this.grantVerifier = grantVerifier;
        this.policyValidator = policyValidator;
        this.openHandler = openHandler;
        this.portResolver = portResolver;
        this.defaultUdpChannelSupplier = defaultUdpChannelSupplier;
        this.memoryBudget = memoryBudget == null ? RecoveryMemoryBudget.GLOBAL : memoryBudget;
        this.maxSessions = maxSessions > 0 ? maxSessions : DEFAULT_MAX_SESSIONS;
        this.maxActiveStreams = Math.max(0, maxActiveStreams);
        this.unconfirmedSessionTtlMillis = Math.max(0L, unconfirmedSessionTtlMillis);
        this.reaperIntervalMillis = (this.unconfirmedSessionTtlMillis > 0L && this.unconfirmedSessionTtlMillis <= 10_000L)
                ? Math.min(CONTROL_REAPER_INTERVAL_MILLIS, Math.max(500L, this.unconfirmedSessionTtlMillis / 2L))
                : SERVER_IDLE_REAPER_INTERVAL_MILLIS;
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    public int reservedSessionCount() {
        return reservedSessionCount.get();
    }

    public int reservedStreamCount() {
        return reservedStreamCount.get();
    }

    public OpenClaimTable claimTable() {
        return claimTable;
    }

    public MultiplexTransportSession findSession(long sessionId) {
        return sessions.get(sessionId);
    }

    public Object sessionPrincipal(long sessionId) {
        AuthRecord rec = sessionAuths.get(sessionId);
        return rec == null ? null : rec.principal;
    }

    public boolean tryReserveStreamSlot() {
        if (maxActiveStreams <= 0) {
            reservedStreamCount.incrementAndGet();
            return true;
        }
        return tryIncrementBelow(reservedStreamCount, maxActiveStreams);
    }

    public void releaseStreamSlot() {
        reservedStreamCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    private boolean tryReserveSessionSlot() {
        return tryIncrementBelow(reservedSessionCount, maxSessions);
    }

    private void releaseSessionSlot() {
        reservedSessionCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    private static boolean tryIncrementBelow(AtomicInteger counter, int limit) {
        for (;;) {
            int cur = counter.get();
            if (cur >= limit) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    public boolean dispatchUdpDatagram(Channel ingressChannel, DatagramPacket packet) {
        return dispatchUdpDatagram(ingressChannel, packet, false);
    }

    public boolean dispatchUdpDatagram(Channel ingressChannel, DatagramPacket packet, boolean partOfReadBurst) {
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

    public void onIngressReadComplete() {
        ArrayList<MultiplexTransportSession> touched = activeReadBurstSessions.getIfExists();
        if (touched == null || touched.isEmpty()) {
            return;
        }
        try {
            for (int i = 0, n = touched.size(); i < n; i++) {
                touched.get(i).onServerUdpReadComplete();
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
        AuthRecord authInfo = authResolver.decodeSessionOpen(packet, grantVerifier);
        if (authInfo == null || authInfo.decoded == null || !isAllowedByPolicy(authInfo.decoded.open)) {
            return;
        }
        NativeProtocol.DecodedSessionOpen dec = authInfo.decoded;
        MultiplexTransportSession existing = sessions.get(dec.open.sessionId);
        if (existing != null) {
            resendUnconfirmedSessionAck(existing, dec, ingressChannel, sender, rxBytes);
            return;
        }
        if (reservedSessionCount.get() >= maxSessions) {
            return;
        }

        EventLoop loop = ingressChannel.eventLoop();
        int primaryPort = portResolver.resolvePrimaryUdpPort(dec.open.carrierMode, ingressChannel);
        int aliasPort = portResolver.resolveAliasUdpPort(dec.open.carrierMode, primaryPort);

        Runnable createTask = () -> {
            if (closed) {
                return;
            }
            MultiplexTransportSession race = sessions.get(dec.open.sessionId);
            if (race != null) {
                resendUnconfirmedSessionAck(race, dec, ingressChannel, sender, rxBytes);
                return;
            }
            if (!tryReserveSessionSlot()) {
                return;
            }
            TransportCoreCarrier.NonceReplayCache replayCache = replayCacheSupplier.get();
            if (replayCache != null && !replayCache.recordIfAbsent(dec.open.clientNonce)) {
                releaseSessionSlot();
                return;
            }
            MultiplexTransportSession session = createServerSession(
                    loop, authInfo, ingressChannel, sender, primaryPort, aliasPort, null, true);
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

    private static void resendUnconfirmedSessionAck(MultiplexTransportSession existing,
                                                    NativeProtocol.DecodedSessionOpen dec,
                                                    Channel ingressChannel,
                                                    InetSocketAddress sender,
                                                    int rxBytes) {
        if (!existing.isClosed() && !existing.isClientConfirmed()
                && existing.peerId().equals(dec.open.peerId)
                && existing.matchesClientNonce(dec.open.clientNonce)) {
            int earlyDecision = dec.warmGrantRejected ? NativeProtocol.EARLY_REJECTED_NOT_EXECUTED
                    : (dec.earlyDecrypted ? NativeProtocol.EARLY_ACCEPTED_BUFFERED : NativeProtocol.EARLY_NONE);
            ByteBuf ack = existing.buildServerSessionAck(ingressChannel.alloc(), earlyDecision, existing.initialOpenResult());
            if (existing.tryConsumeAntiAmp(rxBytes, ack.readableBytes())) {
                ingressChannel.writeAndFlush(new DatagramPacket(ack, sender));
            } else {
                ack.release();
            }
        }
    }

    private boolean isAllowedByPolicy(NativeProtocol.SessionOpen open) {
        return open != null && (policyValidator == null || policyValidator.test(open));
    }

    private MultiplexTransportSession createServerSession(EventLoop loop,
                                                          AuthRecord authInfo,
                                                          Channel initialUdp,
                                                          InetSocketAddress clientUdpAddr,
                                                          int primaryPort,
                                                          int aliasPort,
                                                          Channel initialTcp,
                                                          boolean slotAlreadyReserved) {
        if (!slotAlreadyReserved && !tryReserveSessionSlot()) {
            return null;
        }
        final AtomicBoolean slotReleased = new AtomicBoolean(false);
        final Runnable releaseOnce = () -> {
            if (slotReleased.compareAndSet(false, true)) {
                releaseSessionSlot();
            }
        };
        NativeProtocol.DecodedSessionOpen dec = authInfo.decoded;
        long sid = dec.open.sessionId;
        sessionAuths.putIfAbsent(sid, authInfo);
        final MultiplexTransportSession[] createdRef = new MultiplexTransportSession[1];
        MultiplexTransportSession session;
        try {
            session = MultiplexTransportSession.createServer(
                    loop, socketSnapshot, dec, authInfo.secret, initialUdp, clientUdpAddr,
                    primaryPort, aliasPort, initialTcp,
                    serverInstanceId, serverGenerationSupplier.get(), claimTable,
                    openHandler, memoryBudget,
                    () -> {
                        try {
                            MultiplexTransportSession self = createdRef[0];
                            if (self != null && sessions.remove(sid, self)) {
                                sessionAuths.remove(sid, authInfo);
                            }
                        } finally {
                            releaseOnce.run();
                        }
                    });
        } catch (Throwable err) {
            releaseOnce.run();
            sessionAuths.remove(sid, authInfo);
            throw err;
        }
        createdRef[0] = session;
        MultiplexTransportSession prev = sessions.putIfAbsent(sid, session);
        if (prev != null) {
            releaseOnce.run();
            session.close();
            return null;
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
                reaperTask = Tasks.schedulePeriod(this::reapIdleSessions, reaperIntervalMillis);
            }
        }
    }

    public void reapIdleSessions() {
        if (closed || sessions.isEmpty()) {
            return;
        }
        long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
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
            if (unconfirmedSessionTtlMillis > 0L
                    && !s.isClientConfirmed()
                    && (now - s.createdMillis()) >= unconfirmedSessionTtlMillis) {
                // Close unconfirmed parent session while keeping NonceReplayCache entries for their full TTL.
                s.close();
                continue;
            }
            s.reapIfIdle(now, sessionIdleMs, DEFAULT_SERVER_DEAD_CARRIER_IDLE_MILLIS, flowIdleMs);
        }
    }

    public ChannelHandler newTcpAttachHandler(boolean strictRxu4Only,
                                              int handshakeTimeoutMillis,
                                              PipelineStripper pipelineStripper) {
        return new NativeTcpAttachHandler(strictRxu4Only, handshakeTimeoutMillis, pipelineStripper);
    }

    private final class NativeTcpAttachHandler extends ByteToMessageDecoder {
        private final boolean strictRxu4Only;
        private final int handshakeTimeoutMillis;
        private final PipelineStripper pipelineStripper;
        private boolean completed;
        private ScheduledFuture<?> timeoutTask;

        NativeTcpAttachHandler(boolean strictRxu4Only, int handshakeTimeoutMillis, PipelineStripper pipelineStripper) {
            this.strictRxu4Only = strictRxu4Only;
            this.handshakeTimeoutMillis = Math.max(500, handshakeTimeoutMillis);
            this.pipelineStripper = pipelineStripper;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
            super.handlerAdded(ctx);
            if (strictRxu4Only && ctx.channel().isActive()) {
                armTimeout(ctx);
            }
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            if (strictRxu4Only) {
                armTimeout(ctx);
            }
            super.channelActive(ctx);
        }

        private void armTimeout(ChannelHandlerContext ctx) {
            if (timeoutTask != null || completed) {
                return;
            }
            timeoutTask = ctx.executor().schedule(() -> {
                if (!completed && ctx.channel().isActive()) {
                    ctx.close();
                }
            }, handshakeTimeoutMillis, TimeUnit.MILLISECONDS);
        }

        private void cancelTimeout() {
            ScheduledFuture<?> t = timeoutTask;
            if (t != null) {
                timeoutTask = null;
                t.cancel(false);
            }
        }

        private void rejectOrPassThrough(ChannelHandlerContext ctx, ByteBuf in) {
            if (strictRxu4Only) {
                completed = true;
                cancelTimeout();
                in.skipBytes(in.readableBytes());
                ctx.close();
            } else {
                ctx.pipeline().remove(this);
            }
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            int readable = in.readableBytes();
            if (readable == 0) {
                return;
            }
            int pos = in.readerIndex();
            if (in.getByte(pos) != 'R') {
                rejectOrPassThrough(ctx, in);
                return;
            }
            if (readable < 6) {
                return;
            }
            if (in.getInt(pos) != NativeProtocol.MAGIC || in.getUnsignedByte(pos + 4) != NativeProtocol.VERSION) {
                rejectOrPassThrough(ctx, in);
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
                    rejectAndClose(ctx, in);
                    return;
                }
                int totalLen = peerLenOff + 1 + peerLen + NativeProtocol.AUTH_TAG_BYTES;
                if (readable < totalLen) {
                    return;
                }
                ByteBuf preface = in.readSlice(totalLen);
                UdpFirstProtocol.TcpBind bind = NativeProtocol.decodeTcpBindUnverified(preface);
                if (bind == null) {
                    rejectAndClose(ctx, in);
                    return;
                }
                MultiplexTransportSession session = sessions.get(bind.sessionId);
                if (session == null || session.isClosed()
                        || !session.peerId().equals(bind.peerId)
                        || !session.matchesClientNonce(bind.clientNonce)
                        || !session.verifyTcpBindMac(preface)
                        || bind.epoch < session.currentEpoch()) {
                    rejectAndClose(ctx, in);
                    return;
                }
                completed = true;
                cancelTimeout();
                // Preserve any coalesced bytes arriving after the TCP_BIND preface before removing this decoder.
                ByteBuf leftover = in.isReadable() ? in.readRetainedSlice(in.readableBytes()) : null;
                Channel tcp = ctx.channel();
                tcp.config().setAutoRead(false);
                if (pipelineStripper != null) {
                    pipelineStripper.strip(tcp.pipeline(), this);
                }
                tcp.pipeline().remove(this);
                session.stageAndVerifyServerFallbackTcp(tcp, bind.epoch, bind.bindChallenge, leftover);
                return;
            }
            if (pktType == NativeProtocol.PKT_SESSION_OPEN) {
                if (readable < 8) {
                    return;
                }
                int bodyLen = in.getUnsignedShort(pos + 6);
                if (bodyLen > 65500) {
                    rejectAndClose(ctx, in);
                    return;
                }
                int totalLen = 8 + bodyLen + NativeProtocol.AUTH_TAG_BYTES;
                if (readable < totalLen) {
                    return;
                }
                ByteBuf preface = in.readSlice(totalLen);
                AuthRecord authInfo = authResolver.decodeSessionOpen(preface, grantVerifier);
                if (authInfo == null || authInfo.decoded == null || !isAllowedByPolicy(authInfo.decoded.open)) {
                    rejectAndClose(ctx, in);
                    return;
                }
                NativeProtocol.DecodedSessionOpen dec = authInfo.decoded;
                if (sessions.containsKey(dec.open.sessionId) || !tryReserveSessionSlot()) {
                    rejectAndClose(ctx, in);
                    return;
                }
                TransportCoreCarrier.NonceReplayCache replayCache = replayCacheSupplier.get();
                if (replayCache != null && !replayCache.recordIfAbsent(dec.open.clientNonce)) {
                    releaseSessionSlot();
                    rejectAndClose(ctx, in);
                    return;
                }
                completed = true;
                cancelTimeout();
                ByteBuf leftover = in.isReadable() ? in.readRetainedSlice(in.readableBytes()) : null;
                Channel tcp = ctx.channel();
                if (pipelineStripper != null) {
                    pipelineStripper.strip(tcp.pipeline(), this);
                }
                Channel defUdp = defaultUdpChannelSupplier != null ? defaultUdpChannelSupplier.get() : null;
                int primaryPort = portResolver.resolvePrimaryUdpPort(dec.open.carrierMode, defUdp);
                int aliasPort = portResolver.resolveAliasUdpPort(dec.open.carrierMode, primaryPort);
                MultiplexTransportSession session = createServerSession(
                        tcp.eventLoop(), authInfo, defUdp, null, primaryPort, aliasPort, tcp, true);
                if (session == null) {
                    ReferenceCountUtil.safeRelease(leftover);
                    tcp.close();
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
                if (leftover != null) {
                    tcp.pipeline().fireChannelRead(leftover);
                }
                return;
            }
            rejectAndClose(ctx, in);
        }

        private void rejectAndClose(ChannelHandlerContext ctx, ByteBuf in) {
            completed = true;
            cancelTimeout();
            in.skipBytes(in.readableBytes());
            ctx.close();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelTimeout();
            super.channelInactive(ctx);
        }

        @Override
        protected void handlerRemoved0(ChannelHandlerContext ctx) {
            cancelTimeout();
        }
    }

    public java.util.Collection<MultiplexTransportSession> snapshotSessions() {
        return new java.util.ArrayList<MultiplexTransportSession>(sessions.values());
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        ScheduledFuture<?> task = reaperTask;
        reaperTask = null;
        if (task != null) {
            task.cancel(false);
        }
        for (MultiplexTransportSession s : sessions.values().toArray(new MultiplexTransportSession[0])) {
            s.closeAndWait(2_000L);
        }
        sessions.clear();
        sessionAuths.clear();
        if (claimTable != null) {
            claimTable.clear();
        }
    }
}
