package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.stream.BdpPacingCongestionControl;
import org.rx.net.transport.core.stream.KcpEngine;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.stream.StreamFrameCodec;
import org.rx.net.transport.core.stream.StreamResumeBuffer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * UDP-first mutually exclusive path state machine & session coordinator (§4, §5, §8, §12).
 *
 * <p>Manages:
 * <ul>
 *   <li>Strict single-path exclusivity per monotonic {@code epoch} (zero dual-path business sends).</li>
 *   <li>KCP reliable stream + {@link StreamResumeBuffer} (TCP business traffic).</li>
 *   <li>Independent native unreliable UDP datagram lane (never queued behind KCP; length-framed
 *       with bounded TTL during {@code TCP_ACTIVE} fallback, no application-level retransmit).</li>
 *   <li>Authenticated v3 envelope ({@link UdpFirstProtocol.PacketAuth}) prior to FEC decode.</li>
 *   <li>Authenticated idempotent 4-step epoch switching ({@code PREPARE/READY/COMMIT/COMMIT_ACK}).</li>
 *   <li>Authenticated NAT rebinding challenge before updating peer return address.</li>
 * </ul>
 * Confined to a single Netty {@code EventLoop}.
 * </p>
 */
public final class TransportPathManager implements AutoCloseable {
    public interface Listener {
        void onStreamData(ByteBuf data);

        default void onStreamRemoteFin() {
        }

        default void onStreamReset(int reasonCode) {
        }

        default void onNativeDatagram(ByteBuf datagram) {
            datagram.release();
        }

        default void onStateChanged(PathState previous, PathState current, int epoch, String reason) {
        }

        default void onWritabilityChanged(boolean writable) {
        }

        default void onFatalError(Throwable cause) {
        }

        default void onPeerSessionClose() {
        }
    }

    private static final long SWITCH_RETRY_MILLIS = 400L;
    private static final int MAX_SWITCH_ATTEMPTS = 12;
    private static final long SERVER_PREPARE_TIMEOUT_MILLIS = SWITCH_RETRY_MILLIS * (MAX_SWITCH_ATTEMPTS + 2L);
    private static final long TCP_CONNECT_RETRY_BACKOFF_MILLIS = 3_000L;
    private static final int MAX_NATIVE_UDP_QUEUE = 256;
    private static final int DEFAULT_DATAGRAM_TTL_MILLIS = 500;

    private static final int SWITCH_PHASE_NONE = 0;
    private static final int SWITCH_PHASE_PREPARE = 1;
    private static final int SWITCH_PHASE_COMMITTING = 2;

    private static final class QueuedDatagram {
        final ByteBuf payload;
        final long enqueuedMillis;
        final int ttlMillis;

        QueuedDatagram(ByteBuf payload, long enqueuedMillis, int ttlMillis) {
            this.payload = payload;
            this.enqueuedMillis = enqueuedMillis;
            this.ttlMillis = ttlMillis;
        }
    }

    private final boolean serverRole;
    private final int profileId;
    private final String profileTag;
    private final UdpCarrierMode carrierMode;
    private final long sessionId;
    private final ByteBufAllocator alloc;
    private final LongSupplier clockMillis;
    private final Random rng;

    private final UdpPath udpPath;
    private final TcpPath tcpPath;
    private final Listener listener;
    private final PathHealthMonitor health;
    private final UdpFirstProtocol.PacketAuth auth;
    private final FecEngine streamFec;
    private final FecEngine datagramFec;
    private final KcpEngine kcpEngine;
    private final StreamFrameCodec.Decoder tcpStreamDecoder;
    private final org.rx.net.transport.core.datagram.CoreDatagramWireAdapter datagramWireAdapter;
    private final SendBudget sendBudget;
    private final BdpPacingCongestionControl pacingCc;
    private final UdpPacingScheduler pacingScheduler;
    private int activeDatagramTtlMillis = DEFAULT_DATAGRAM_TTL_MILLIS;

    private final UdpFirstProtocol.PacketAuth.DecodedPacket decodedScratch = new UdpFirstProtocol.PacketAuth.DecodedPacket();
    private final Deque<QueuedDatagram> pendingDatagrams = new ArrayDeque<>();
    private long pendingDatagramsBytes;
    private boolean inboundPaused;
    private final BooleanSupplier canDeliverTcpInbound = () -> !this.closed && !this.inboundPaused;

    private PathState state;
    private int activeEpoch = 1;
    private boolean udpPathAttached = true;
    private boolean tcpNeedExplicitOffset = true;
    private long tcpLastAckedOffset;
    private boolean tcpLastAckedFin;

    // Epoch switch coordination state
    private int switchPhase = SWITCH_PHASE_NONE;
    private int pendingEpoch;
    private int pendingTargetPath;
    private long pendingSwitchChallenge;
    private long pendingServerChallenge;
    private long lastCommittedServerChallenge;
    private long lastRemoteDeliveredOffset;
    private int switchAttempts;
    private long nextSwitchRetryMillis = -1L;
    private long serverPrepareDeadlineMillis = -1L;
    private boolean resyncAttemptedForSwitch;
    private boolean tcpConnecting;
    private long nextTcpDialAllowedMillis;
    private long tcpDisconnectGraceDeadlineMillis = -1L;

    // Bidirectional activity & unidirectional blackhole state
    private boolean awaitingPeerActivity;
    private long lastBusinessActivityMillis = -1L;
    private long lastActiveProbeSentAtMillis = -1L;
    private long lastHealthAdvisorySentMillis = -1L;

    // Authenticated NAT rebinding challenge state
    private InetSocketAddress pendingRebindPeer;
    private long pendingRebindChallenge;

    // Diagnostics counters (exported with bounded-cardinality tags)
    private long udpBusinessBytes;
    private long tcpBusinessBytes;
    private long udpControlBytes;
    private long tcpControlBytes;
    private long overlapSendViolations;
    private long staleEpochDrops;
    private long authFailures;
    private long fallbackCount;
    private long recoveryCount;
    private long switchFailures;
    private long switchRetries;
    private long fatalErrors;
    private long nativeUdpTxCount;
    private long nativeUdpRxCount;
    private long nativeUdpExpiredDrops;
    private long tcpActiveEnteredMillis = -1L;
    private long totalTcpFallbackMillis;
    private int defaultDatagramTtlMillis = DEFAULT_DATAGRAM_TTL_MILLIS;
    private boolean closed;

    private final Consumer<ByteBuf> streamFecWireOut = this::sendSealedKcpPacket;
    private final Consumer<ByteBuf> streamFecAppOut = this::deliverKcpInput;
    private final Consumer<ByteBuf> streamFecCtrlOut = buf -> sendSealedFecCtrl(0, buf);
    private final Consumer<ByteBuf> datagramFecWireOut = this::sendSealedNativeUdpPacket;
    private final Consumer<ByteBuf> datagramFecAppOut = this::deliverNativeDatagram;
    private final Consumer<ByteBuf> datagramFecCtrlOut = buf -> sendSealedFecCtrl(1, buf);

    private final StreamFrameCodec.FrameListener tcpStreamListener = new StreamFrameCodec.FrameListener() {
        @Override
        public void onData(long offset, ByteBuf payload) {
            ByteBuf delivered = kcpEngine.resumeBuffer().acceptInbound(offset, payload);
            if (delivered != null) {
                listener.onStreamData(delivered);
            }
            if (kcpEngine.resumeBuffer().checkRemoteFinReady()) {
                listener.onStreamRemoteFin();
                sendTcpDeliveryAck(true);
            } else {
                maybeSendTcpDeliveryAck();
            }
        }

        @Override
        public void onDeliveryAck(long deliveredOffset, boolean finAck) {
            kcpEngine.confirmDelivered(deliveredOffset);
            if (finAck) {
                kcpEngine.resumeBuffer().confirmLocalFin();
            }
        }

        @Override
        public void onFin(long finOffset) {
            if (kcpEngine.resumeBuffer().recordRemoteFin(finOffset)) {
                listener.onStreamRemoteFin();
            }
            sendTcpDeliveryAck(true);
        }

        @Override
        public void onReset(int reasonCode) {
            kcpEngine.resumeBuffer().markReset(reasonCode);
            listener.onStreamReset(reasonCode);
        }
    };

    public TransportPathManager(boolean serverRole,
                                int profileId,
                                String profileTag,
                                UdpCarrierMode carrierMode,
                                long sessionId,
                                int conv,
                                KcpProfileParams kcpParams,
                                UdpFirstProtocol.PacketAuth auth,
                                FecEngine streamFec,
                                FecEngine datagramFec,
                                UdpPath udpPath,
                                TcpPath tcpPath,
                                PathHealthMonitor health,
                                Listener listener,
                                ByteBufAllocator alloc,
                                RecoveryMemoryBudget budget,
                                LongSupplier clockMillis,
                                Random rng) {
        if (profileId < 1 || profileId > 4) {
            throw new IllegalArgumentException("Enhanced profileId must be 1..4, got: " + profileId);
        }
        if (carrierMode == null || auth == null || udpPath == null || listener == null || kcpParams == null) {
            throw new NullPointerException("Required TransportPathManager argument is null");
        }
        this.serverRole = serverRole;
        this.profileId = profileId;
        this.profileTag = profileTag == null ? ("id" + profileId) : profileTag;
        this.carrierMode = carrierMode;
        this.sessionId = sessionId;
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.clockMillis = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        this.rng = rng == null ? new SecureRandom() : rng;
        this.udpPath = udpPath;
        this.tcpPath = tcpPath;
        this.listener = listener;
        this.auth = auth;
        this.health = health == null ? new PathHealthMonitor() : health;
        this.streamFec = streamFec == null ? new NoopFecEngine(this.alloc) : streamFec;
        this.datagramFec = datagramFec == null ? new NoopFecEngine(this.alloc) : datagramFec;

        int kcpMtu = computeKcpMtu(udpPath.wireMtu(), this.streamFec.maxOverheadBytes());
        this.streamFec.updateMaxPayloadBytes(kcpMtu);
        this.datagramFec.updateMaxPayloadBytes(computeDatagramPayloadLimit(udpPath.wireMtu(), this.datagramFec.maxOverheadBytes()));

        this.kcpEngine = new KcpEngine(
                conv,
                kcpMtu,
                kcpParams,
                this::onKcpWireOutput,
                new KcpEngine.Listener() {
                    @Override
                    public void onData(ByteBuf data) {
                        listener.onStreamData(data);
                    }

                    @Override
                    public void onRemoteFin() {
                        listener.onStreamRemoteFin();
                    }

                    @Override
                    public void onReset(int reasonCode) {
                        listener.onStreamReset(reasonCode);
                    }

                    @Override
                    public void onWritabilityChanged(boolean writable) {
                        listener.onWritabilityChanged(isWritable());
                    }
                },
                this.alloc,
                budget,
                this.clockMillis
        );
        this.tcpStreamDecoder = new StreamFrameCodec.Decoder(this.alloc, this.kcpEngine.memorySlice());
        this.datagramWireAdapter = new org.rx.net.transport.core.datagram.CoreDatagramWireAdapter(
                this.alloc, this.kcpEngine.memorySlice(), true);

        if (kcpParams.usePacingCc) {
            long initRate = profileId == 2 ? (2L * 1024L * 1024L) : SendBudget.DEFAULT_INITIAL_RATE_BYTES_PER_SEC;
            int burstMs = profileId == 2 ? 12 : 25;
            this.sendBudget = new SendBudget(initRate, SendBudget.MIN_RATE_BYTES_PER_SEC,
                    SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, burstMs);
            int mss = Math.max(1, kcpMtu - KcpCore.IKCP_OVERHEAD);
            int maxCwnd = Math.max(8, Math.min(kcpParams.sndWnd, kcpParams.maxInflightBytes / mss));
            boolean lowLatency = profileId == 3 || profileId == 4;
            this.pacingCc = new BdpPacingCongestionControl(
                    this.sendBudget, kcpParams.bdpGain, 8, maxCwnd, lowLatency, this.clockMillis);
            this.pacingCc.setExternalWireAccounting(true);
            this.kcpEngine.setCongestionControl(this.pacingCc);
        } else {
            // Lightweight carrier smoothing + Control > Interactive > Bulk priority for daily/non-BDP-CC profiles.
            this.sendBudget = new SendBudget(
                    8L * 1024L * 1024L,
                    SendBudget.MIN_RATE_BYTES_PER_SEC,
                    SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC,
                    30);
            this.pacingCc = null;
        }
        this.pacingScheduler = new UdpPacingScheduler(this.udpPath, this.sendBudget, this.kcpEngine.memorySlice());
        final int outerOverhead = UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES + this.streamFec.maxOverheadBytes();
        this.kcpEngine.setSendGate(new org.rx.net.transport.core.internal.vendor.kcp.KcpCore.SendGate() {
            @Override
            public boolean canEmit(int kcpBytes) {
                return pacingScheduler.tryReserveReliable(kcpBytes + outerOverhead, clockMillis.getAsLong());
            }

            @Override
            public void onFlushComplete() {
                pacingScheduler.releaseUnspentReliableReservations();
            }
        });

        long now = this.clockMillis.getAsLong();
        this.health.initAt(now);
        this.state = PathState.UDP_ACTIVE;
    }

    private static int computeKcpMtu(int wireMtu, int fecOverhead) {
        int available = wireMtu - UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES - fecOverhead;
        return Math.max(KcpCore.IKCP_OVERHEAD + 64, Math.min(1400, available));
    }

    private static int computeDatagramPayloadLimit(int wireMtu, int fecOverhead) {
        return Math.max(128, wireMtu - UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES - fecOverhead);
    }

    public PathState state() {
        return state;
    }

    public int activeEpoch() {
        return activeEpoch;
    }

    public int profileId() {
        return profileId;
    }

    public UdpCarrierMode carrierMode() {
        return carrierMode;
    }

    public long sessionId() {
        return sessionId;
    }

    public KcpEngine kcpEngine() {
        return kcpEngine;
    }

    public StreamResumeBuffer resumeBuffer() {
        return kcpEngine.resumeBuffer();
    }

    public PathHealthMonitor health() {
        return health;
    }

    public FecEngine streamFec() {
        return streamFec;
    }

    public FecEngine datagramFec() {
        return datagramFec;
    }

    public void setCongestionControl(KcpCongestionControl cc) {
        kcpEngine.setCongestionControl(cc);
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    public BdpPacingCongestionControl pacingCc() {
        return pacingCc;
    }

    public UdpPacingScheduler pacingScheduler() {
        return pacingScheduler;
    }

    public void setDefaultDatagramTtlMillis(int ttlMillis) {
        this.defaultDatagramTtlMillis = Math.max(20, ttlMillis);
    }

    /**
     * Starts this session in deferred TCP-only mode (e.g. in-process RRP {@code LocalChannel} before
     * a verified peer UDP path is attached). Zero UDP probes are sent until {@link #notifyUdpPathAttached()}.
     */
    public void startInDeferredTcpMode() {
        if (closed) {
            return;
        }
        this.udpPathAttached = false;
        this.tcpNeedExplicitOffset = true;
        this.state = PathState.TCP_ACTIVE;
    }

    /**
     * Starts this session in {@code TCP_ACTIVE} after initial UDP handshake timed out or failed locally.
     * Arms the standard 5s..30s TCP recovery probe schedule so the session automatically promotes back to
     * {@code UDP_ACTIVE} once 2 consecutive authenticated UDP probes succeed.
     */
    public void startInTcpFallbackMode(boolean udpAttached) {
        if (closed) {
            return;
        }
        this.udpPathAttached = udpAttached;
        this.tcpNeedExplicitOffset = true;
        this.state = PathState.TCP_ACTIVE;
        long now = clockMillis.getAsLong();
        this.tcpActiveEnteredMillis = now;
        this.health.enterTcpActive(now);
    }

    /**
     * Notifies the path manager that a verified UDP path is now attached; if currently in
     * {@code TCP_ACTIVE} on the client side, schedules immediate 2-challenge authenticated promotion to UDP.
     */
    public void notifyUdpPathAttached() {
        if (closed) {
            return;
        }
        this.udpPathAttached = true;
        this.tcpDisconnectGraceDeadlineMillis = -1L;
        health.clearDeterministicLocalUdpFailure();
        long now = clockMillis.getAsLong();
        if (!serverRole && state == PathState.TCP_ACTIVE) {
            health.scheduleImmediateRecoveryProbe(now);
        }
    }

    /**
     * Signals a recoverable/transient local UDP carrier failure (e.g., DNS timeout, transient bind error,
     * interface flap). Unlike {@link #onDeterministicUdpUnavailable(String)}, this does NOT permanently
     * disable UDP recovery probes once the UDP carrier is rebuilt and re-attached via {@link #notifyUdpPathAttached()}.
     */
    public void onTransientUdpCarrierFailure(String reason) {
        if (closed) {
            return;
        }
        this.udpPathAttached = false;
        if (!serverRole && state.isUdpDataPath()) {
            initiateSwitch(UdpFirstProtocol.PATH_TCP, clockMillis.getAsLong(),
                    reason == null ? "transient-udp-failure" : reason);
        }
    }

    /**
     * Notifies the path manager that the currently attached fallback TCP connection closed unexpectedly.
     * Closing an old TCP channel while already in {@code UDP_ACTIVE} or {@code UDP_SUSPECT} is a safe no-op.
     */
    public void onTcpDisconnected(Throwable cause) {
        if (closed) {
            return;
        }
        if (state.isUdpDataPath()) {
            // Active UDP session must NEVER be closed by an old/stale TCP socket closing.
            return;
        }
        long now = clockMillis.getAsLong();
        Throwable err = cause != null ? cause : new IOException("Fallback TCP path disconnected");
        if (state == PathState.TCP_PREPARE) {
            if (!tcpConnecting) {
                switchFailures++;
                failFatal(err);
            }
            return;
        }
        if (state == PathState.TCP_ACTIVE) {
            if (!serverRole && udpPathAttached && !health.isDeterministicLocalUdpFailure()) {
                health.scheduleImmediateRecoveryProbe(now);
                if (tcpDisconnectGraceDeadlineMillis < 0L) {
                    tcpDisconnectGraceDeadlineMillis = now + health.udpDeadTimeoutMillis();
                }
            } else if (serverRole && udpPathAttached) {
                if (tcpDisconnectGraceDeadlineMillis < 0L) {
                    tcpDisconnectGraceDeadlineMillis = now + health.udpDeadTimeoutMillis();
                }
            } else {
                failFatal(err);
            }
            listener.onWritabilityChanged(isWritable());
        }
    }

    /**
     * Sends an initial authenticated UDP probe from client so the server immediately binds
     * the client's UDP source address and can flush any server-first stream bytes over UDP.
     */
    public RecoveryMemoryBudget.Slice memorySlice() {
        return kcpEngine.memorySlice();
    }

    public void setBudgetWakeup(Runnable wakeup) {
        kcpEngine.setBudgetWakeup(wakeup);
    }

    public void onBudgetAvailable() {
        if (closed) {
            return;
        }
        long now = clockMillis.getAsLong();
        pacingScheduler.drain(now);
        kcpEngine.onBudgetAvailable(now);
        listener.onWritabilityChanged(isWritable());
    }

    public boolean isInboundPaused() {
        return inboundPaused;
    }

    public void setInboundPaused(boolean paused) {
        if (closed || this.inboundPaused == paused) {
            return;
        }
        this.inboundPaused = paused;
        kcpEngine.setInboundPaused(paused);
        if (state == PathState.TCP_ACTIVE) {
            if (!paused && tcpStreamDecoder.hasBufferedData()) {
                tcpStreamDecoder.drainBuffered(tcpStreamListener, canDeliverTcpInbound);
                sendTcpDeliveryAck(false);
            }
            if (tcpPath != null) {
                tcpPath.setAutoRead(!paused);
            }
        }
    }

    public void onTcpWritabilityChanged() {
        if (!closed) {
            listener.onWritabilityChanged(isWritable());
        }
    }

    public void onUdpWritabilityChanged(boolean writable) {
        if (!closed) {
            streamFec.setWritable(writable);
            datagramFec.setWritable(writable);
            if (writable) {
                pacingScheduler.drain(clockMillis.getAsLong());
            }
            listener.onWritabilityChanged(isWritable());
        }
    }

    public void sendInitialUdpProbe() {
        if (closed || serverRole || !udpPathAttached || !state.isUdpDataPath()) {
            return;
        }
        sendProbe(health.recordOutstandingProbe(clockMillis.getAsLong()));
    }

    /**
     * Flushes any queued KCP segments on UDP immediately (e.g. on Netty {@code flush()}).
     */
    public void flushStreamNow() {
        if (closed || !state.isUdpDataPath()) {
            return;
        }
        if (kcpEngine.kcp().sndQueueBytes() > 0) {
            kcpEngine.kcp().flushNow((int) clockMillis.getAsLong());
        }
    }

    public boolean isOutputDrained() {
        StreamResumeBuffer rb = kcpEngine.resumeBuffer();
        if (rb.hasUnconfirmedData()) {
            return false;
        }
        if (rb.isLocalFin() && !rb.isLocalFinConfirmed()) {
            return false;
        }
        return !state.isUdpDataPath() || !kcpEngine.kcp().hasPendingWork();
    }

    public boolean hasPendingOutbound() {
        StreamResumeBuffer rb = kcpEngine.resumeBuffer();
        return rb.hasUnconfirmedData()
                || (rb.isLocalFin() && !rb.isLocalFinConfirmed())
                || (state.isUdpDataPath() && kcpEngine.kcp().hasPendingWork());
    }

    public void updateWireMtu(int newWireMtu) {
        int kcpMtu = computeKcpMtu(newWireMtu, streamFec.maxOverheadBytes());
        kcpEngine.updateMtu(kcpMtu);
        streamFec.updateMaxPayloadBytes(kcpMtu);
        datagramFec.updateMaxPayloadBytes(computeDatagramPayloadLimit(newWireMtu, datagramFec.maxOverheadBytes()));
    }

    public boolean isWritable() {
        if (closed || state.isSwitching() || state == PathState.UDP_CONNECTING) {
            return false;
        }
        if (state.isUdpDataPath()) {
            return kcpEngine.isWritable() && !pacingScheduler.isBulkBackpressured();
        }
        return state == PathState.TCP_ACTIVE
                && tcpPath != null && tcpPath.isConnected() && tcpPath.isWritable()
                && kcpEngine.resumeBuffer().remainingCapacity() > (kcpEngine.resumeBuffer().maxBufferedBytes() / 4L)
                && kcpEngine.memorySlice().remainingBytes() >= 4096L;
    }

    // ---- Metrics accessors ----
    public long udpBusinessBytes() {
        return udpBusinessBytes;
    }

    public long tcpBusinessBytes() {
        return tcpBusinessBytes;
    }

    public long udpControlBytes() {
        return udpControlBytes;
    }

    public long tcpControlBytes() {
        return tcpControlBytes;
    }

    public long overlapSendViolations() {
        return overlapSendViolations;
    }

    public long staleEpochDrops() {
        return staleEpochDrops;
    }

    public long authFailures() {
        return authFailures;
    }

    public long fallbackCount() {
        return fallbackCount;
    }

    public long recoveryCount() {
        return recoveryCount;
    }

    public long switchFailures() {
        return switchFailures;
    }

    public long switchRetries() {
        return switchRetries;
    }

    public long fatalErrors() {
        return fatalErrors;
    }

    private void markBusinessActivity(long now) {
        lastBusinessActivityMillis = now;
        awaitingPeerActivity = true;
        health.updateActivity(now, true);
    }

    private boolean hasLocalPendingWork() {
        return kcpEngine.resumeBuffer().hasUnconfirmedData()
                || kcpEngine.kcp().hasPendingWork()
                || kcpEngine.hasPendingReplay();
    }

    private boolean hasActiveSessionActivity() {
        return hasLocalPendingWork() || awaitingPeerActivity;
    }

    public long nativeUdpTxCount() {
        return nativeUdpTxCount;
    }

    public long nativeUdpRxCount() {
        return nativeUdpRxCount;
    }

    public long nativeUdpExpiredDrops() {
        return nativeUdpExpiredDrops;
    }

    public long totalTcpFallbackMillis() {
        return totalTcpFallbackMillis;
    }

    /**
     * Writes reliable stream bytes (TCP business payload). Returns bytes accepted (>= 0).
     * Never writes to both UDP and TCP in the same epoch; freezes during {@code TCP_PREPARE}/{@code UDP_PREPARE}.
     */
    public int writeStream(ByteBuf data) {
        return writeStreamInternal(data, false);
    }

    public int writeStreamPreReserved(ByteBuf data) {
        return writeStreamInternal(data, true);
    }

    private int writeStreamInternal(ByteBuf data, boolean payloadPreReserved) {
        if (closed || data == null || !data.isReadable()) {
            return 0;
        }
        if (state.isSwitching() || state == PathState.UDP_CONNECTING) {
            return 0;
        }
        long now = clockMillis.getAsLong();
        if (state.isUdpDataPath()) {
            markBusinessActivity(now);
            return payloadPreReserved ? kcpEngine.writePreReserved(data) : kcpEngine.write(data);
        }
        if (state == PathState.TCP_ACTIVE) {
            return writeStreamOverTcp(data, payloadPreReserved);
        }
        return 0;
    }

    private int writeStreamOverTcp(ByteBuf src, boolean payloadPreReserved) {
        if (tcpPath == null || !tcpPath.isConnected() || !tcpPath.isWritable()) {
            return 0;
        }
        StreamResumeBuffer rb = kcpEngine.resumeBuffer();
        int totalAccepted = 0;
        while (src.isReadable() && tcpPath.isWritable()) {
            int rem = (int) Math.min(Integer.MAX_VALUE, rb.remainingCapacity());
            if (rem <= 0) {
                break;
            }
            int chunkLen = Math.min(src.readableBytes(), Math.min(rem, StreamFrameCodec.MAX_CHUNK_BYTES));
            ByteBuf slice = src.readSlice(chunkLen);
            long offset = kcpEngine.appendResumeOnly(slice, payloadPreReserved);
            if (offset < 0) {
                src.readerIndex(src.readerIndex() - chunkLen);
                break;
            }
            sendTcpStreamChunk(offset, slice, slice.readerIndex(), chunkLen);
            totalAccepted += chunkLen;
        }
        return totalAccepted;
    }

    private void sendTcpStreamChunk(long offset, ByteBuf payload, int readerIndex, int len) {
        int hdr = tcpNeedExplicitOffset ? 11 : 3;
        ByteBuf frame = alloc.ioBuffer(hdr + len);
        try {
            if (tcpNeedExplicitOffset) {
                StreamFrameCodec.writeDataAt(frame, offset, payload, readerIndex, len);
                tcpNeedExplicitOffset = false;
            } else {
                StreamFrameCodec.writeDataCont(frame, payload, readerIndex, len);
            }
            sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_STREAM, frame);
        } finally {
            frame.release();
        }
    }

    public void shutdownStreamOutput() {
        if (closed) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (state.isUdpDataPath()) {
            health.updateActivity(now, true);
            kcpEngine.shutdownOutput();
        } else if (state == PathState.TCP_ACTIVE) {
            long finOffset = kcpEngine.resumeBuffer().markLocalFin();
            if (finOffset >= 0) {
                ByteBuf frame = alloc.ioBuffer(9);
                try {
                    StreamFrameCodec.writeFin(frame, finOffset);
                    sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_STREAM, frame);
                } finally {
                    frame.release();
                }
            }
        } else {
            kcpEngine.resumeBuffer().markLocalFin();
        }
    }

    public void resetStream(int reasonCode) {
        if (closed) {
            return;
        }
        if (state.isUdpDataPath()) {
            kcpEngine.reset(reasonCode);
        } else if (state == PathState.TCP_ACTIVE) {
            kcpEngine.resumeBuffer().markReset(reasonCode);
            ByteBuf frame = alloc.ioBuffer(5);
            try {
                StreamFrameCodec.writeReset(frame, reasonCode);
                sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_STREAM, frame);
            } finally {
                frame.release();
            }
        } else {
            kcpEngine.resumeBuffer().markReset(reasonCode);
        }
    }

    /**
     * Sends an unreliable native UDP business datagram. Borrowed {@code datagram} (not released).
     * Never goes through KCP; preserves datagram boundaries; uses bounded TTL during TCP fallback
     * with zero application retransmission.
     */
    public boolean sendNativeDatagram(ByteBuf datagram) {
        return sendNativeDatagram(datagram, defaultDatagramTtlMillis);
    }

    public boolean sendNativeDatagram(ByteBuf datagram, int ttlMillis) {
        if (closed || datagram == null || !datagram.isReadable()) {
            return false;
        }
        int len = datagram.readableBytes();
        if (len > 65507) {
            return false;
        }
        long now = clockMillis.getAsLong();
        if (state.isUdpDataPath()) {
            markBusinessActivity(now);
            nativeUdpTxCount++;
            int prevTtl = this.activeDatagramTtlMillis;
            this.activeDatagramTtlMillis = Math.max(20, ttlMillis);
            try {
                int maxUnit = computeDatagramPayloadLimit(udpPath.wireMtu(), datagramFec.maxOverheadBytes());
                datagramWireAdapter.encodeForUdp(datagram, maxUnit, unit -> {
                    try {
                        datagramFec.encode(unit, false, datagramFecWireOut);
                    } finally {
                        unit.release();
                    }
                });
            } finally {
                this.activeDatagramTtlMillis = prevTtl;
            }
            return true;
        }
        if (state == PathState.TCP_ACTIVE) {
            return sendTcpDatagramFrame(datagram, Math.max(20, ttlMillis));
        }
        // Switching: hold briefly in bounded TTL queue (no retransmit, expired entries dropped).
        if (state.isSwitching()) {
            pruneExpiredDatagrams(now);
            if (pendingDatagrams.size() >= MAX_NATIVE_UDP_QUEUE) {
                QueuedDatagram oldest = pendingDatagrams.pollFirst();
                if (oldest != null) {
                    int droppedLen = oldest.payload.readableBytes();
                    oldest.payload.release();
                    pendingDatagramsBytes -= droppedLen;
                    kcpEngine.memorySlice().release(droppedLen);
                    nativeUdpExpiredDrops++;
                }
            }
            if (!kcpEngine.memorySlice().tryReserve(len)) {
                nativeUdpExpiredDrops++;
                return false;
            }
            ByteBuf copy = alloc.ioBuffer(len);
            copy.writeBytes(datagram, datagram.readerIndex(), len);
            pendingDatagrams.addLast(new QueuedDatagram(copy, now, Math.max(20, ttlMillis)));
            pendingDatagramsBytes += len;
            return true;
        }
        return false;
    }

    private boolean sendTcpDatagramFrame(ByteBuf datagram, int ttlMillis) {
        if (tcpPath == null || !tcpPath.isConnected() || !tcpPath.isWritable()) {
            return false;
        }
        nativeUdpTxCount++;
        final int effectiveTtl = Math.min(65535, Math.max(20, ttlMillis));
        datagramWireAdapter.encodeForTcp(datagram, 16000, unit -> {
            try {
                int len = unit.readableBytes();
                ByteBuf framed = alloc.ioBuffer(4 + len);
                try {
                    framed.writeShort(effectiveTtl);
                    framed.writeShort(len);
                    framed.writeBytes(unit, unit.readerIndex(), len);
                    sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_DATAGRAM, framed);
                } finally {
                    framed.release();
                }
            } finally {
                unit.release();
            }
        });
        return true;
    }

    private void flushPendingDatagrams(long now) {
        while (!pendingDatagrams.isEmpty()) {
            QueuedDatagram q = pendingDatagrams.pollFirst();
            int len = q.payload.readableBytes();
            pendingDatagramsBytes -= len;
            kcpEngine.memorySlice().release(len);
            try {
                if (now - q.enqueuedMillis > q.ttlMillis) {
                    nativeUdpExpiredDrops++;
                    continue;
                }
                if (state.isUdpDataPath()) {
                    nativeUdpTxCount++;
                    int prevTtl = this.activeDatagramTtlMillis;
                    this.activeDatagramTtlMillis = (int) Math.max(20L, q.ttlMillis - (now - q.enqueuedMillis));
                    try {
                        int maxUnit = computeDatagramPayloadLimit(udpPath.wireMtu(), datagramFec.maxOverheadBytes());
                        datagramWireAdapter.encodeForUdp(q.payload, maxUnit, unit -> {
                            try {
                                datagramFec.encode(unit, false, datagramFecWireOut);
                            } finally {
                                unit.release();
                            }
                        });
                    } finally {
                        this.activeDatagramTtlMillis = prevTtl;
                    }
                } else if (state == PathState.TCP_ACTIVE) {
                    sendTcpDatagramFrame(q.payload, (int) Math.max(1L, q.ttlMillis - (now - q.enqueuedMillis)));
                } else {
                    nativeUdpExpiredDrops++;
                }
            } finally {
                q.payload.release();
            }
        }
    }

    private void pruneExpiredDatagrams(long now) {
        while (!pendingDatagrams.isEmpty()) {
            QueuedDatagram head = pendingDatagrams.peekFirst();
            if (now - head.enqueuedMillis > head.ttlMillis) {
                pendingDatagrams.pollFirst();
                int len = head.payload.readableBytes();
                head.payload.release();
                pendingDatagramsBytes -= len;
                kcpEngine.memorySlice().release(len);
                nativeUdpExpiredDrops++;
            } else {
                break;
            }
        }
    }

    // ---- KCP wire output -> streamFec -> UDP carrier ----

    private void onKcpWireOutput(ByteBuf kcpPacket, KcpCore kcp) {
        try {
            if (closed) {
                return;
            }
            if (!state.isUdpDataPath()) {
                overlapSendViolations++;
                return;
            }
            boolean ackOrProbeOnly = isKcpControlOnly(kcpPacket);
            if (ackOrProbeOnly) {
                // Control / ACK-only frames bypass FEC group wait and enter CONTROL lane (§6 & Item 07)
                sendSealedUdpPacket(UdpFirstProtocol.PKT_KCP_CTRL, kcpPacket, false,
                        UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0);
            } else {
                boolean bypassRetxFec = kcp != null && kcp.isLastOutputRetransmitOnly();
                streamFec.encode(kcpPacket, bypassRetxFec, streamFecWireOut);
            }
        } finally {
            kcpPacket.release();
        }
    }

    private static boolean isKcpControlOnly(ByteBuf kcpPacket) {
        int pos = kcpPacket.readerIndex();
        int rem = kcpPacket.readableBytes();
        if (rem < KcpCore.IKCP_OVERHEAD) {
            return false;
        }
        while (rem >= KcpCore.IKCP_OVERHEAD) {
            int cmd = kcpPacket.getUnsignedByte(pos + 4);
            int len = kcpPacket.getIntLE(pos + 20);
            if (cmd == KcpCore.IKCP_CMD_PUSH || len > 0) {
                return false;
            }
            pos += KcpCore.IKCP_OVERHEAD + len;
            rem -= KcpCore.IKCP_OVERHEAD + len;
        }
        return true;
    }

    private void sendSealedKcpPacket(ByteBuf fecPayload) {
        try {
            if (!state.isUdpDataPath()) {
                overlapSendViolations++;
                return;
            }
            boolean parityOrCopy = streamFec.isParityOrExtraCopy(fecPayload);
            UdpPacingScheduler.WireKind kind = parityOrCopy
                    ? UdpPacingScheduler.WireKind.PARITY_OR_COPY
                    : UdpPacingScheduler.WireKind.BULK_DATA;
            // All reliable KCP stream frames (data + stream parity) stay in BULK so interactive UDP never queues behind TCP.
            sendSealedUdpPacket(UdpFirstProtocol.PKT_KCP_DATA, fecPayload, true,
                    UdpPacingScheduler.Lane.BULK, kind, 0);
        } finally {
            fecPayload.release();
        }
    }

    private void sendSealedNativeUdpPacket(ByteBuf fecPayload) {
        try {
            if (!state.isUdpDataPath()) {
                overlapSendViolations++;
                return;
            }
            boolean parityOrCopy = datagramFec.isParityOrExtraCopy(fecPayload);
            boolean gameProfile = profileId == 3 || profileId == 4;
            UdpPacingScheduler.WireKind kind = parityOrCopy
                    ? UdpPacingScheduler.WireKind.PARITY_OR_COPY
                    : UdpPacingScheduler.WireKind.INTERACTIVE;
            // For game-fec / game-replication, keep datagram parity/copies in INTERACTIVE (short TTL)
            // so lost game packets recover immediately instead of queueing behind bulk KCP streams!
            UdpPacingScheduler.Lane lane = (!parityOrCopy || gameProfile)
                    ? UdpPacingScheduler.Lane.INTERACTIVE
                    : UdpPacingScheduler.Lane.BULK;
            sendSealedUdpPacket(UdpFirstProtocol.PKT_NATIVE_UDP, fecPayload, true, lane, kind, activeDatagramTtlMillis);
        } finally {
            fecPayload.release();
        }
    }

    private void sendSealedFecCtrl(int lane, ByteBuf ctrlPayload) {
        try {
            if (!state.isUdpDataPath()) {
                return;
            }
            int len = ctrlPayload.readableBytes();
            ByteBuf tagged = alloc.ioBuffer(1 + len);
            try {
                tagged.writeByte(lane);
                tagged.writeBytes(ctrlPayload, ctrlPayload.readerIndex(), len);
                sendSealedUdpPacket(UdpFirstProtocol.PKT_FEC_CTRL, tagged, false,
                        UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0);
            } finally {
                tagged.release();
            }
        } finally {
            ctrlPayload.release();
        }
    }

    private void sendSealedUdpPacket(int pktType, ByteBuf payload, boolean business,
                                     UdpPacingScheduler.Lane lane, UdpPacingScheduler.WireKind kind,
                                     int ttlMillis) {
        if (closed) {
            return;
        }
        if (business && !state.isUdpDataPath()) {
            overlapSendViolations++;
            return;
        }
        ByteBuf sealed = auth.seal(alloc, pktType, activeEpoch, payload);
        int wireBytes = sealed.readableBytes();
        if (business) {
            udpBusinessBytes += wireBytes;
        } else {
            udpControlBytes += wireBytes;
        }
        pacingScheduler.submit(lane, kind, sealed, ttlMillis, clockMillis.getAsLong());
    }

    private void sendSealedUdpControl(int pktType, int epoch, ByteBuf payload) {
        if (closed) {
            return;
        }
        ByteBuf sealed = auth.seal(alloc, pktType, epoch, payload);
        udpControlBytes += sealed.readableBytes();
        boolean critical = isSwitchControlType(pktType)
                || pktType == UdpFirstProtocol.PKT_NAT_REBIND_CHALLENGE
                || pktType == UdpFirstProtocol.PKT_NAT_REBIND_ACK;
        pacingScheduler.submit(UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL,
                sealed, 0, clockMillis.getAsLong(), critical);
    }

    private void sendTcpBusinessFrame(int pktType, ByteBuf payload) {
        if (closed || tcpPath == null || !tcpPath.isConnected()) {
            return;
        }
        if (state != PathState.TCP_ACTIVE) {
            overlapSendViolations++;
            return;
        }
        ByteBuf sealed = auth.seal(alloc, pktType, activeEpoch, payload);
        tcpBusinessBytes += sealed.readableBytes();
        tcpPath.sendTcpFrame(sealed);
    }

    private void sendTcpControlFrame(int pktType, int epoch, ByteBuf payload) {
        if (closed || tcpPath == null || !tcpPath.isConnected()) {
            return;
        }
        ByteBuf sealed = auth.seal(alloc, pktType, epoch, payload);
        tcpControlBytes += sealed.readableBytes();
        tcpPath.sendTcpFrame(sealed);
    }

    /**
     * Best-effort immediate authenticated session close notification (S2b) flushed directly without pacing delay
     * so non-ARQ datagram-only peers release outbound UDP sockets immediately instead of waiting for idle expiry.
     */
    public void sendSessionCloseBestEffort() {
        if (closed || auth == null) {
            return;
        }
        ByteBuf empty = alloc.ioBuffer(0, 0);
        try {
            if (state == PathState.TCP_ACTIVE && tcpPath != null && tcpPath.isConnected()) {
                ByteBuf sealed = auth.seal(alloc, UdpFirstProtocol.PKT_SESSION_CLOSE, activeEpoch, empty);
                tcpControlBytes += sealed.readableBytes();
                tcpPath.sendTcpFrame(sealed);
            } else if (udpPath != null && udpPath.isActive()) {
                ByteBuf sealed = auth.seal(alloc, UdpFirstProtocol.PKT_SESSION_CLOSE, activeEpoch, empty);
                udpControlBytes += sealed.readableBytes();
                if (udpPath.sendUdp(sealed)) {
                    udpPath.flushUdp();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            empty.release();
        }
    }

    // ---- Inbound wire handlers ----

    /**
     * Feeds an incoming UDP datagram from the selected carrier. Borrowed {@code packet} (not released).
     * Verifies authentication + anti-replay BEFORE updating liveness or handing to FEC/KCP!
     */
    public boolean onUdpPacket(ByteBuf packet, InetSocketAddress sender) {
        if (closed || packet == null) {
            return false;
        }
        if (!auth.open(alloc, packet, false, decodedScratch)) {
            authFailures++;
            return false;
        }
        long now = clockMillis.getAsLong();
        ByteBuf payload = decodedScratch.payload;
        int pktType = decodedScratch.pktType;
        int pktEpoch = decodedScratch.epoch;
        try {
            // Only authenticated, non-replayed UDP packets refresh path health!
            if (pktType == UdpFirstProtocol.PKT_PROBE) {
                handleProbe(payload, pktEpoch, sender);
                if (state == PathState.UDP_SUSPECT) {
                    health.onAuthenticatedUdpRx(now);
                    transitionTo(PathState.UDP_ACTIVE, "auth-udp-probe");
                } else if (state == PathState.UDP_ACTIVE) {
                    health.onAuthenticatedUdpRx(now);
                }
                if (serverRole && state.isUdpDataPath() && kcpEngine.kcp().hasPendingWork()) {
                    kcpEngine.kcp().flushNow((int) now);
                }
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_PROBE_ACK) {
                handleProbeAck(payload, now);
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_NAT_REBIND_CHALLENGE) {
                if (payload.readableBytes() >= 8) {
                    long challenge = payload.getLong(payload.readerIndex());
                    ByteBuf ack = alloc.ioBuffer(8);
                    try {
                        ack.writeLong(challenge);
                        sendSealedUdpControl(UdpFirstProtocol.PKT_NAT_REBIND_ACK, activeEpoch, ack);
                    } finally {
                        ack.release();
                    }
                }
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_NAT_REBIND_ACK) {
                if (pendingRebindPeer != null && payload.readableBytes() >= 8
                        && payload.getLong(payload.readerIndex()) == pendingRebindChallenge) {
                    InetSocketAddress confirmed = pendingRebindPeer;
                    pendingRebindPeer = null;
                    pendingRebindChallenge = 0L;
                    udpPath.updateVerifiedPeer(confirmed);
                }
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_HEALTH_ADVISORY) {
                handleHealthAdvisory(payload, now);
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_SESSION_CLOSE) {
                listener.onPeerSessionClose();
                return true;
            }
            if (isSwitchControlType(pktType)) {
                handleSwitchControl(pktType, pktEpoch, payload, false, now);
                return true;
            }

            // Business data packets strictly obey activeEpoch & UDP data state barrier!
            if (!state.isUdpDataPath() || pktEpoch != activeEpoch) {
                staleEpochDrops++;
                return true;
            }

            health.onAuthenticatedUdpRx(now);
            if (state == PathState.UDP_SUSPECT) {
                transitionTo(PathState.UDP_ACTIVE, "auth-udp-rx");
            }

            if (pktType == UdpFirstProtocol.PKT_KCP_DATA) {
                markBusinessActivity(now);
                streamFec.decode(payload, streamFecAppOut, streamFecCtrlOut);
            } else if (pktType == UdpFirstProtocol.PKT_KCP_CTRL) {
                kcpEngine.inputWire(payload);
            } else if (pktType == UdpFirstProtocol.PKT_NATIVE_UDP) {
                markBusinessActivity(now);
                datagramFec.decode(payload, datagramFecAppOut, datagramFecCtrlOut);
            } else if (pktType == UdpFirstProtocol.PKT_FEC_CTRL) {
                if (payload.readableBytes() > 1) {
                    int lane = payload.readUnsignedByte();
                    if (lane == 0) {
                        streamFec.onControl(payload, streamFecWireOut);
                    } else if (lane == 1) {
                        datagramFec.onControl(payload, datagramFecWireOut);
                    }
                }
            }
            return true;
        } finally {
            payload.release();
            decodedScratch.payload = null;
        }
    }

    /**
     * Initiates an authenticated NAT rebinding challenge when an authenticated packet arrives
     * from a changed remote UDP address (§8).
     */
    public void challengeNatRebind(InetSocketAddress candidatePeer) {
        if (closed || candidatePeer == null) {
            return;
        }
        long challenge = rng.nextLong();
        if (challenge == 0L) {
            challenge = 1L;
        }
        this.pendingRebindPeer = candidatePeer;
        this.pendingRebindChallenge = challenge;
        ByteBuf body = alloc.ioBuffer(8);
        try {
            body.writeLong(challenge);
            sendSealedUdpControl(UdpFirstProtocol.PKT_NAT_REBIND_CHALLENGE, activeEpoch, body);
        } finally {
            body.release();
        }
    }

    /**
     * Feeds an incoming framed packet from the native TCP fallback path. Borrowed {@code frame} (not released).
     */
    public boolean onTcpFrame(ByteBuf frame) {
        if (closed || frame == null) {
            return false;
        }
        if (!auth.open(alloc, frame, true, decodedScratch)) {
            authFailures++;
            return false;
        }
        long now = clockMillis.getAsLong();
        ByteBuf payload = decodedScratch.payload;
        int pktType = decodedScratch.pktType;
        int pktEpoch = decodedScratch.epoch;
        try {
            if (pktType == UdpFirstProtocol.PKT_SESSION_CLOSE) {
                listener.onPeerSessionClose();
                return true;
            }
            if (isSwitchControlType(pktType)) {
                handleSwitchControl(pktType, pktEpoch, payload, true, now);
                return true;
            }
            if (state != PathState.TCP_ACTIVE || pktEpoch != activeEpoch) {
                staleEpochDrops++;
                return true;
            }
            if (pktType == UdpFirstProtocol.PKT_TCP_STREAM) {
                tcpStreamDecoder.feed(payload, tcpStreamListener, canDeliverTcpInbound);
                sendTcpDeliveryAck(false);
            } else if (pktType == UdpFirstProtocol.PKT_TCP_DATAGRAM) {
                if (payload.readableBytes() >= 4) {
                    int ridx = payload.readerIndex();
                    int len = payload.getUnsignedShort(ridx + 2);
                    if (len > 0 && payload.readableBytes() >= 4 + len) {
                        ByteBuf unit = payload.slice(ridx + 4, len);
                        datagramWireAdapter.decodeFromTcp(unit, appDatagram -> {
                            nativeUdpRxCount++;
                            listener.onNativeDatagram(appDatagram);
                        });
                    }
                }
            }
            return true;
        } finally {
            payload.release();
            decodedScratch.payload = null;
        }
    }

    private void deliverKcpInput(ByteBuf kcpBytes) {
        try {
            if (!closed && state.isUdpDataPath()) {
                kcpEngine.inputWire(kcpBytes);
            }
        } finally {
            kcpBytes.release();
        }
    }

    private void deliverNativeDatagram(ByteBuf wireUnit) {
        try {
            if (closed) {
                return;
            }
            datagramWireAdapter.decodeFromUdp(wireUnit, appDatagram -> {
                nativeUdpRxCount++;
                listener.onNativeDatagram(appDatagram);
            });
        } finally {
            wireUnit.release();
        }
    }

    private void handleProbe(ByteBuf payload, int pktEpoch, InetSocketAddress sender) {
        if (payload.readableBytes() < 8) {
            return;
        }
        long challenge = payload.getLong(payload.readerIndex());
        ByteBuf ack = alloc.ioBuffer(8);
        try {
            ack.writeLong(challenge);
            sendSealedUdpControl(UdpFirstProtocol.PKT_PROBE_ACK, Math.max(activeEpoch, pktEpoch), ack);
        } finally {
            ack.release();
        }
    }

    private void handleHealthAdvisory(ByteBuf payload, long now) {
        if (payload.readableBytes() < 5) {
            return;
        }
        int ridx = payload.readerIndex();
        int flags = payload.getUnsignedByte(ridx);
        long peerSilenceMs = payload.getUnsignedInt(ridx + 1);
        if (!serverRole && state.isUdpDataPath()
                && (flags & UdpFirstProtocol.HEALTH_ADVISORY_PEER_RX_DEAD) != 0
                && peerSilenceMs >= health.udpDeadTimeoutMillis()
                && hasActiveSessionActivity()) {
            // Unidirectional C->S blackhole confirmed by authenticated peer advisory -> client coordinates fallback.
            initiateSwitch(UdpFirstProtocol.PATH_TCP, now, "peer-rx-dead-advisory");
        }
    }

    private void sendHealthAdvisory(int flags, long silenceMs) {
        ByteBuf body = alloc.ioBuffer(5);
        try {
            body.writeByte(flags);
            body.writeInt((int) Math.min(0x7FFFFFFFL, Math.max(0L, silenceMs)));
            sendSealedUdpControl(UdpFirstProtocol.PKT_HEALTH_ADVISORY, activeEpoch, body);
        } finally {
            body.release();
        }
    }

    private void handleProbeAck(ByteBuf payload, long now) {
        if (payload.readableBytes() < 8) {
            return;
        }
        long challenge = payload.getLong(payload.readerIndex());
        boolean matched = health.onAuthenticatedProbeAck(now, challenge, state);
        if (matched && health.lastProbeRttMillis() > 0L) {
            kcpEngine.kcp().seedInitialRtt((int) Math.min(Integer.MAX_VALUE, health.lastProbeRttMillis()));
        }
        if (!matched && state.isUdpDataPath()) {
            health.onAuthenticatedUdpRx(now);
        }
        if (matched && state.isUdpDataPath() && !hasLocalPendingWork()
                && lastActiveProbeSentAtMillis >= 0L
                && lastBusinessActivityMillis <= lastActiveProbeSentAtMillis) {
            // Peer confirmed alive and no new business activity occurred since probe was sent -> settle to true idle.
            awaitingPeerActivity = false;
        }
        if (state == PathState.UDP_SUSPECT) {
            transitionTo(PathState.UDP_ACTIVE, "probe-ack");
        } else if (state == PathState.TCP_ACTIVE && matched && !serverRole && health.isUdpRecovered()) {
            // 2 consecutive independent authenticated probes succeeded -> switch back to UDP!
            initiateSwitch(UdpFirstProtocol.PATH_UDP, now, "udp-recovered");
        }
    }

    private static boolean isSwitchControlType(int pktType) {
        return pktType == UdpFirstProtocol.PKT_SWITCH_PREPARE
                || pktType == UdpFirstProtocol.PKT_SWITCH_READY
                || pktType == UdpFirstProtocol.PKT_SWITCH_COMMIT
                || pktType == UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK;
    }

    private void handleSwitchControl(int pktType, int pktEpoch, ByteBuf payload, boolean fromTcp, long now) {
        if (pktType == UdpFirstProtocol.PKT_SWITCH_PREPARE) {
            if (!serverRole || payload.readableBytes() < 21) {
                return;
            }
            int ridx = payload.readerIndex();
            int newEpoch = payload.getInt(ridx);
            int targetPath = payload.getUnsignedByte(ridx + 4);
            long peerDelivered = payload.getLong(ridx + 5);
            long clientChallenge = payload.getLong(ridx + 13);

            if (targetPath != UdpFirstProtocol.PATH_TCP && targetPath != UdpFirstProtocol.PATH_UDP) {
                return;
            }
            if (fromTcp != (targetPath == UdpFirstProtocol.PATH_TCP)) {
                staleEpochDrops++;
                return;
            }
            if (newEpoch < activeEpoch) {
                staleEpochDrops++;
                return;
            }
            if (newEpoch == activeEpoch && !state.isSwitching()) {
                int curPath = state == PathState.TCP_ACTIVE ? UdpFirstProtocol.PATH_TCP : UdpFirstProtocol.PATH_UDP;
                if (targetPath == curPath) {
                    // Already committed this epoch -> idempotently reply COMMIT_ACK
                    sendSwitchCommitAck(newEpoch, targetPath, fromTcp);
                } else {
                    staleEpochDrops++;
                }
                return;
            }

            if (newEpoch > pendingEpoch) {
                pendingEpoch = newEpoch;
                pendingTargetPath = targetPath;
                pendingSwitchChallenge = clientChallenge;
                pendingServerChallenge = nextNonZeroRandom();
                lastRemoteDeliveredOffset = peerDelivered;
                serverPrepareDeadlineMillis = now + SERVER_PREPARE_TIMEOUT_MILLIS;
                transitionTo(targetPath == UdpFirstProtocol.PATH_TCP ? PathState.TCP_PREPARE : PathState.UDP_PREPARE,
                        "peer-switch-prepare");
            } else if (newEpoch == pendingEpoch) {
                if (targetPath != pendingTargetPath || clientChallenge != pendingSwitchChallenge) {
                    staleEpochDrops++;
                    return;
                }
                serverPrepareDeadlineMillis = now + SERVER_PREPARE_TIMEOUT_MILLIS;
            } else {
                staleEpochDrops++;
                return;
            }
            sendSwitchReady(pendingEpoch, pendingTargetPath, pendingSwitchChallenge, pendingServerChallenge, fromTcp);
        } else if (pktType == UdpFirstProtocol.PKT_SWITCH_READY) {
            if (serverRole || !state.isSwitching() || payload.readableBytes() < 29) {
                return;
            }
            int ridx = payload.readerIndex();
            int newEpoch = payload.getInt(ridx);
            int targetPath = payload.getUnsignedByte(ridx + 4);
            long remoteDelivered = payload.getLong(ridx + 5);
            long challengeEcho = payload.getLong(ridx + 13);
            long serverChallenge = payload.getLong(ridx + 21);

            if (fromTcp != (targetPath == UdpFirstProtocol.PATH_TCP)) {
                staleEpochDrops++;
                return;
            }
            if (newEpoch != pendingEpoch || targetPath != pendingTargetPath || challengeEcho != pendingSwitchChallenge) {
                staleEpochDrops++;
                return;
            }
            if (switchPhase == SWITCH_PHASE_PREPARE) {
                pendingServerChallenge = serverChallenge;
                lastRemoteDeliveredOffset = remoteDelivered;
                switchPhase = SWITCH_PHASE_COMMITTING;
                switchAttempts = 1;
                nextSwitchRetryMillis = now + SWITCH_RETRY_MILLIS;
                // Strictly hold business traffic in *_PREPARE until peer confirms via SWITCH_COMMIT_ACK!
                auth.advanceTxEpoch(newEpoch);
                sendSwitchCommit(newEpoch, targetPath, serverChallenge, fromTcp);
            } else if (switchPhase == SWITCH_PHASE_COMMITTING && serverChallenge == pendingServerChallenge) {
                // Duplicate READY while awaiting COMMIT_ACK -> idempotently re-send COMMIT
                sendSwitchCommit(newEpoch, targetPath, serverChallenge, fromTcp);
            }
        } else if (pktType == UdpFirstProtocol.PKT_SWITCH_COMMIT) {
            if (!serverRole || payload.readableBytes() < 21) {
                return;
            }
            int ridx = payload.readerIndex();
            int newEpoch = payload.getInt(ridx);
            int targetPath = payload.getUnsignedByte(ridx + 4);
            long peerDelivered = payload.getLong(ridx + 5);
            long serverChallengeEcho = payload.getLong(ridx + 13);

            if (fromTcp != (targetPath == UdpFirstProtocol.PATH_TCP)) {
                staleEpochDrops++;
                return;
            }
            if (newEpoch == activeEpoch && !state.isSwitching()) {
                int curPath = state == PathState.TCP_ACTIVE ? UdpFirstProtocol.PATH_TCP : UdpFirstProtocol.PATH_UDP;
                if (targetPath == curPath && serverChallengeEcho == lastCommittedServerChallenge) {
                    // Idempotent retry of SWITCH_COMMIT after lost COMMIT_ACK
                    sendSwitchCommitAck(newEpoch, targetPath, fromTcp);
                } else {
                    staleEpochDrops++;
                }
                return;
            }
            if (!state.isSwitching() || newEpoch != pendingEpoch || targetPath != pendingTargetPath
                    || serverChallengeEcho != pendingServerChallenge) {
                staleEpochDrops++;
                return;
            }
            lastCommittedServerChallenge = pendingServerChallenge;
            serverPrepareDeadlineMillis = -1L;
            sendSwitchCommitAck(newEpoch, targetPath, fromTcp);
            commitSwitch(newEpoch, targetPath, peerDelivered, now);
        } else if (pktType == UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK) {
            if (serverRole || payload.readableBytes() < 13) {
                return;
            }
            int ridx = payload.readerIndex();
            int newEpoch = payload.getInt(ridx);
            int targetPath = payload.getUnsignedByte(ridx + 4);
            long remoteDelivered = payload.getLong(ridx + 5);

            if (fromTcp != (targetPath == UdpFirstProtocol.PATH_TCP)) {
                staleEpochDrops++;
                return;
            }
            if (state.isSwitching() && switchPhase == SWITCH_PHASE_COMMITTING
                    && newEpoch == pendingEpoch && targetPath == pendingTargetPath) {
                switchPhase = SWITCH_PHASE_NONE;
                resyncAttemptedForSwitch = false;
                nextSwitchRetryMillis = -1L;
                long confirmedOffset = Math.max(lastRemoteDeliveredOffset, remoteDelivered);
                commitSwitch(newEpoch, targetPath, confirmedOffset, now);
            } else if (!state.isSwitching() && newEpoch == activeEpoch) {
                int curPath = state == PathState.TCP_ACTIVE ? UdpFirstProtocol.PATH_TCP : UdpFirstProtocol.PATH_UDP;
                if (targetPath == curPath) {
                    kcpEngine.confirmDelivered(remoteDelivered);
                } else {
                    staleEpochDrops++;
                }
            } else {
                staleEpochDrops++;
            }
        }
    }

    private void commitSwitch(int newEpoch, int targetPath, long remoteDeliveredOffset, long now) {
        activeEpoch = newEpoch;
        pendingEpoch = 0;
        switchPhase = SWITCH_PHASE_NONE;
        serverPrepareDeadlineMillis = -1L;
        tcpDisconnectGraceDeadlineMillis = -1L;
        pacingScheduler.clear();
        auth.advanceTxEpoch(newEpoch);
        auth.advanceRxEpoch(newEpoch);

        if (targetPath == UdpFirstProtocol.PATH_TCP) {
            fallbackCount++;
            tcpActiveEnteredMillis = now;
            tcpNeedExplicitOffset = true;
            tcpStreamDecoder.resetEpoch(kcpEngine.resumeBuffer().rxDeliveredOffset());
            transitionTo(PathState.TCP_ACTIVE, "switch-commit-tcp");
            health.enterTcpActive(now);

            // Replay unconfirmed stream bytes + unconfirmed FIN over TCP
            kcpEngine.confirmDelivered(remoteDeliveredOffset);
            StreamResumeBuffer rb = kcpEngine.resumeBuffer();
            rb.replayFrom(remoteDeliveredOffset, this::sendTcpStreamChunk);
            if (rb.isLocalFin() && !rb.isLocalFinConfirmed()) {
                ByteBuf fin = alloc.ioBuffer(9);
                try {
                    StreamFrameCodec.writeFin(fin, rb.localFinOffset());
                    sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_STREAM, fin);
                } finally {
                    fin.release();
                }
            }
            sendTcpDeliveryAck(true);
            flushPendingDatagrams(now);
            if (tcpPath != null && inboundPaused) {
                tcpPath.setAutoRead(false);
            }
        } else {
            if (tcpActiveEnteredMillis >= 0) {
                totalTcpFallbackMillis += Math.max(0L, now - tcpActiveEnteredMillis);
                tcpActiveEnteredMillis = -1L;
            }
            recoveryCount++;
            streamFec.resetEpoch();
            datagramFec.resetEpoch();
            transitionTo(PathState.UDP_ACTIVE, "switch-commit-udp");
            health.resetOnUdpActive(now);
            kcpEngine.resetForNewUdpEpoch(remoteDeliveredOffset, now);
            flushPendingDatagrams(now);
            if (tcpPath != null && tcpPath.isConnected()) {
                tcpPath.disconnect();
            }
        }
    }

    private void sendSwitchPrepare(int newEpoch, int targetPath, long challenge, boolean overTcp) {
        ByteBuf body = alloc.ioBuffer(21);
        try {
            body.writeInt(newEpoch);
            body.writeByte(targetPath);
            body.writeLong(kcpEngine.resumeBuffer().rxDeliveredOffset());
            body.writeLong(challenge);
            if (overTcp) {
                sendTcpControlFrame(UdpFirstProtocol.PKT_SWITCH_PREPARE, newEpoch, body);
            } else {
                sendSealedUdpControl(UdpFirstProtocol.PKT_SWITCH_PREPARE, newEpoch, body);
            }
        } finally {
            body.release();
        }
    }

    private void sendSwitchReady(int newEpoch, int targetPath, long clientChallenge, long serverChallenge, boolean overTcp) {
        ByteBuf body = alloc.ioBuffer(29);
        try {
            body.writeInt(newEpoch);
            body.writeByte(targetPath);
            body.writeLong(kcpEngine.resumeBuffer().rxDeliveredOffset());
            body.writeLong(clientChallenge);
            body.writeLong(serverChallenge);
            if (overTcp) {
                sendTcpControlFrame(UdpFirstProtocol.PKT_SWITCH_READY, newEpoch, body);
            } else {
                sendSealedUdpControl(UdpFirstProtocol.PKT_SWITCH_READY, newEpoch, body);
            }
        } finally {
            body.release();
        }
    }

    private void sendSwitchCommit(int newEpoch, int targetPath, long serverChallenge, boolean overTcp) {
        ByteBuf body = alloc.ioBuffer(21);
        try {
            body.writeInt(newEpoch);
            body.writeByte(targetPath);
            body.writeLong(kcpEngine.resumeBuffer().rxDeliveredOffset());
            body.writeLong(serverChallenge);
            if (overTcp) {
                sendTcpControlFrame(UdpFirstProtocol.PKT_SWITCH_COMMIT, newEpoch, body);
            } else {
                sendSealedUdpControl(UdpFirstProtocol.PKT_SWITCH_COMMIT, newEpoch, body);
            }
        } finally {
            body.release();
        }
    }

    private void sendSwitchCommitAck(int newEpoch, int targetPath, boolean overTcp) {
        ByteBuf body = alloc.ioBuffer(13);
        try {
            body.writeInt(newEpoch);
            body.writeByte(targetPath);
            body.writeLong(kcpEngine.resumeBuffer().rxDeliveredOffset());
            if (overTcp) {
                sendTcpControlFrame(UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK, newEpoch, body);
            } else {
                sendSealedUdpControl(UdpFirstProtocol.PKT_SWITCH_COMMIT_ACK, newEpoch, body);
            }
        } finally {
            body.release();
        }
    }

    private void maybeSendTcpDeliveryAck() {
        long cur = kcpEngine.resumeBuffer().rxDeliveredOffset();
        if (cur - tcpLastAckedOffset >= 16384L) {
            sendTcpDeliveryAck(false);
        }
    }

    private void sendTcpDeliveryAck(boolean force) {
        if (state != PathState.TCP_ACTIVE) {
            return;
        }
        long cur = kcpEngine.resumeBuffer().rxDeliveredOffset();
        boolean finDone = kcpEngine.resumeBuffer().isRemoteFinDelivered();
        if (!force && cur == tcpLastAckedOffset && finDone == tcpLastAckedFin) {
            return;
        }
        tcpLastAckedOffset = cur;
        tcpLastAckedFin = finDone;
        ByteBuf ack = alloc.ioBuffer(10);
        try {
            StreamFrameCodec.writeDeliveryAck(ack, cur, finDone);
            sendTcpBusinessFrame(UdpFirstProtocol.PKT_TCP_STREAM, ack);
        } finally {
            ack.release();
        }
    }

    private void initiateSwitch(int targetPath, long now, String reason) {
        if (closed || serverRole || state.isSwitching()) {
            return;
        }
        if (targetPath == UdpFirstProtocol.PATH_TCP) {
            if (tcpPath == null) {
                switchFailures++;
                return;
            }
            if (now < nextTcpDialAllowedMillis) {
                return;
            }
        }
        pendingEpoch = activeEpoch + 1;
        pendingTargetPath = targetPath;
        pendingSwitchChallenge = nextNonZeroRandom();
        switchPhase = SWITCH_PHASE_PREPARE;
        resyncAttemptedForSwitch = false;
        switchAttempts = 0;

        transitionTo(targetPath == UdpFirstProtocol.PATH_TCP ? PathState.TCP_PREPARE : PathState.UDP_PREPARE, reason);

        if (targetPath == UdpFirstProtocol.PATH_TCP && !tcpPath.isConnected()) {
            tcpConnecting = true;
            tcpPath.connect(new TcpPath.ConnectCallback() {
                @Override
                public void onConnected() {
                    tcpConnecting = false;
                    if (closed || state != PathState.TCP_PREPARE) {
                        return;
                    }
                    long t = clockMillis.getAsLong();
                    switchPhase = SWITCH_PHASE_PREPARE;
                    switchAttempts = 1;
                    nextSwitchRetryMillis = t + SWITCH_RETRY_MILLIS;
                    sendSwitchPrepare(pendingEpoch, pendingTargetPath, pendingSwitchChallenge, true);
                }

                @Override
                public void onFailed(Throwable cause) {
                    tcpConnecting = false;
                    switchFailures++;
                    if (closed || state != PathState.TCP_PREPARE) {
                        return;
                    }
                    // TCP dial failed before any SWITCH_PREPARE was transmitted (server still on activeEpoch).
                    long t = clockMillis.getAsLong();
                    nextTcpDialAllowedMillis = t + TCP_CONNECT_RETRY_BACKOFF_MILLIS;
                    pendingEpoch = 0;
                    switchPhase = SWITCH_PHASE_NONE;
                    nextSwitchRetryMillis = -1L;
                    transitionTo(PathState.UDP_SUSPECT, "tcp-dial-failed");
                }
            });
            return;
        }

        switchAttempts = 1;
        nextSwitchRetryMillis = now + SWITCH_RETRY_MILLIS;
        sendSwitchPrepare(pendingEpoch, pendingTargetPath, pendingSwitchChallenge, targetPath == UdpFirstProtocol.PATH_TCP);
    }

    private void failFatal(Throwable cause) {
        if (closed) {
            return;
        }
        fatalErrors++;
        Throwable err = cause != null ? cause : new IOException("Fatal transport path error");
        listener.onFatalError(err);
        close();
    }

    /**
     * Signals a deterministic unrecoverable local UDP error (e.g. UDP socket bind unsupported).
     * Transient send errors, ICMP errors, or packet loss MUST NOT call this method.
     */
    public void onDeterministicUdpUnavailable(String reason) {
        if (closed) {
            return;
        }
        health.markDeterministicLocalUdpFailure(reason);
        if (!serverRole && state.isUdpDataPath()) {
            initiateSwitch(UdpFirstProtocol.PATH_TCP, clockMillis.getAsLong(), reason == null ? "local-udp-unavailable" : reason);
        }
    }

    /**
     * Advances KCP, FEC deadlines, bidirectional path health probes, and epoch switch retries.
     */
    public void tick(long nowMillis) {
        if (closed) {
            return;
        }
        pruneExpiredDatagrams(nowMillis);
        datagramWireAdapter.expire();

        if (state.isUdpDataPath()) {
            pacingScheduler.drain(nowMillis);
            kcpEngine.tick(nowMillis);
            streamFec.tick(nowMillis, streamFecWireOut, streamFecCtrlOut);
            datagramFec.tick(nowMillis, datagramFecWireOut, datagramFecCtrlOut);
            pacingScheduler.drain(nowMillis);
            if (pacingCc != null) {
                kcpEngine.coordinateBdpWindow(pacingCc.deliveryRateBytesPerSec(), pacingCc.effectiveSrttMillis(), nowMillis);
            } else {
                kcpEngine.coordinateBdpWindow(0.0, kcpEngine.kcp().srtt(), nowMillis);
            }

            boolean active = hasActiveSessionActivity();
            if (!serverRole) {
                if (health.shouldSendActiveProbe(nowMillis, active)) {
                    lastActiveProbeSentAtMillis = nowMillis;
                    long challenge = health.recordActiveProbeSent(nowMillis);
                    sendProbe(challenge);
                }
                if (state == PathState.UDP_ACTIVE && health.shouldEnterSuspect(nowMillis, active)) {
                    transitionTo(PathState.UDP_SUSPECT, "udp-silence");
                }
                if (health.shouldFallbackToTcp(nowMillis, active)) {
                    initiateSwitch(UdpFirstProtocol.PATH_TCP, nowMillis,
                            health.isDeterministicLocalUdpFailure() ? health.deterministicFailureReason() : "udp-dead-timeout");
                }
            } else {
                // Bidirectional health monitoring on server: probe client when downlink or UDP is active;
                // never unilaterally force fallback — send authenticated advisory so client coordinates.
                if (health.shouldSendActiveProbe(nowMillis, active)) {
                    lastActiveProbeSentAtMillis = nowMillis;
                    long challenge = health.recordActiveProbeSent(nowMillis);
                    sendProbe(challenge);
                }
                if (state == PathState.UDP_ACTIVE && health.shouldEnterSuspect(nowMillis, active)) {
                    transitionTo(PathState.UDP_SUSPECT, "server-udp-silence");
                }
                if (health.shouldFallbackToTcp(nowMillis, active)
                        && (lastHealthAdvisorySentMillis < 0L
                        || (nowMillis - lastHealthAdvisorySentMillis) >= health.activeProbeIntervalMillis())) {
                    lastHealthAdvisorySentMillis = nowMillis;
                    long silence = health.lastAuthUdpRxAgeMillis(nowMillis);
                    sendHealthAdvisory(UdpFirstProtocol.HEALTH_ADVISORY_PEER_RX_DEAD,
                            Math.max(health.udpDeadTimeoutMillis(), silence));
                }
            }
        } else if (state == PathState.TCP_ACTIVE) {
            if (tcpDisconnectGraceDeadlineMillis >= 0L && nowMillis >= tcpDisconnectGraceDeadlineMillis) {
                failFatal(new IOException("Fallback TCP lost and UDP recovery timed out"));
                return;
            }
            if (!serverRole && udpPathAttached && health.shouldSendTcpRecoveryProbe(nowMillis)) {
                long challenge = health.recordTcpRecoveryProbeSent(nowMillis);
                sendProbe(challenge);
            }
        } else if (state.isSwitching()) {
            if (!serverRole && !tcpConnecting) {
                if (nextSwitchRetryMillis >= 0 && nowMillis >= nextSwitchRetryMillis) {
                    if (switchAttempts >= MAX_SWITCH_ATTEMPTS) {
                        switchFailures++;
                        handleClientSwitchExhausted(nowMillis);
                    } else {
                        switchAttempts++;
                        switchRetries++;
                        nextSwitchRetryMillis = nowMillis + SWITCH_RETRY_MILLIS;
                        boolean overTcp = pendingTargetPath == UdpFirstProtocol.PATH_TCP;
                        if (switchPhase == SWITCH_PHASE_COMMITTING) {
                            sendSwitchCommit(pendingEpoch, pendingTargetPath, pendingServerChallenge, overTcp);
                        } else {
                            sendSwitchPrepare(pendingEpoch, pendingTargetPath, pendingSwitchChallenge, overTcp);
                        }
                    }
                }
            } else if (serverRole) {
                if (serverPrepareDeadlineMillis >= 0L && nowMillis >= serverPrepareDeadlineMillis) {
                    switchFailures++;
                    failFatal(new IOException("Server switch prepare timeout at epoch=" + pendingEpoch));
                }
            }
        }
        pacingScheduler.drain(nowMillis);
    }

    private void handleClientSwitchExhausted(long nowMillis) {
        PathState failedState = state;
        int failedEpoch = pendingEpoch;
        nextSwitchRetryMillis = -1L;
        if (failedState == PathState.TCP_PREPARE) {
            if (tcpPath != null && tcpPath.isConnected()) {
                tcpPath.disconnect();
            }
            failFatal(new IOException("TCP fallback switch exhausted retries at epoch=" + failedEpoch));
            return;
        }
        // UDP_PREPARE failed (either in PREPARE or COMMITTING). Never silently revert to stale activeEpoch!
        // Attempt one deterministic monotonic resync back to TCP at epoch = failedEpoch + 1 if TCP is open.
        if (!resyncAttemptedForSwitch && tcpPath != null && tcpPath.isConnected()) {
            resyncAttemptedForSwitch = true;
            pendingEpoch = failedEpoch + 1;
            pendingTargetPath = UdpFirstProtocol.PATH_TCP;
            pendingSwitchChallenge = nextNonZeroRandom();
            switchPhase = SWITCH_PHASE_PREPARE;
            switchAttempts = 1;
            nextSwitchRetryMillis = nowMillis + SWITCH_RETRY_MILLIS;
            transitionTo(PathState.TCP_PREPARE, "udp-switch-resync-tcp");
            sendSwitchPrepare(pendingEpoch, UdpFirstProtocol.PATH_TCP, pendingSwitchChallenge, true);
            return;
        }
        failFatal(new IOException("UDP switch exhausted retries without consensus at epoch=" + failedEpoch));
    }

    private void sendProbe(long challenge) {
        ByteBuf body = alloc.ioBuffer(8);
        try {
            body.writeLong(challenge);
            sendSealedUdpControl(UdpFirstProtocol.PKT_PROBE, activeEpoch, body);
        } finally {
            body.release();
        }
    }

    /**
     * Computes milliseconds until next required {@link #tick(long)} call, or {@code -1} when completely idle.
     */
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        long min = Long.MAX_VALUE;
        long fragDelay = datagramWireAdapter.nextDelayMillis();
        if (fragDelay >= 0) {
            min = Math.min(min, fragDelay);
        }
        if (state.isUdpDataPath()) {
            long kcpDelay = kcpEngine.nextDelayMillis(nowMillis);
            if (kcpDelay >= 0) {
                min = Math.min(min, kcpDelay);
            }
            long sfDelay = streamFec.nextDelayMillis(nowMillis);
            if (sfDelay >= 0) {
                min = Math.min(min, sfDelay);
            }
            long dfDelay = datagramFec.nextDelayMillis(nowMillis);
            if (dfDelay >= 0) {
                min = Math.min(min, dfDelay);
            }
            long paceDelay = pacingScheduler.nextDelayMillis(nowMillis);
            if (paceDelay >= 0) {
                min = Math.min(min, paceDelay);
            }
            boolean active = hasActiveSessionActivity();
            long hDelay = health.nextDeadlineMillis(nowMillis, state, active);
            if (hDelay >= 0) {
                min = Math.min(min, hDelay);
            }
        } else if (state == PathState.TCP_ACTIVE) {
            if (tcpDisconnectGraceDeadlineMillis >= 0L) {
                min = Math.min(min, Math.max(0L, tcpDisconnectGraceDeadlineMillis - nowMillis));
            }
            if (!serverRole && udpPathAttached) {
                long hDelay = health.nextDeadlineMillis(nowMillis, state, true);
                if (hDelay >= 0) {
                    min = Math.min(min, hDelay);
                }
            }
        }
        if (state.isSwitching()) {
            if (!serverRole && nextSwitchRetryMillis >= 0) {
                min = Math.min(min, Math.max(0L, nextSwitchRetryMillis - nowMillis));
            } else if (serverRole && serverPrepareDeadlineMillis >= 0) {
                min = Math.min(min, Math.max(0L, serverPrepareDeadlineMillis - nowMillis));
            }
        }
        return min == Long.MAX_VALUE ? -1L : min;
    }

    private void transitionTo(PathState next, String reason) {
        PathState prev = this.state;
        if (prev == next) {
            return;
        }
        this.state = next;
        if (prev != null && prev.isUdpDataPath() && !next.isUdpDataPath()) {
            pacingScheduler.clear();
        }
        recordTransitionMetric(next, reason);
        listener.onStateChanged(prev, next, activeEpoch, reason);
        listener.onWritabilityChanged(isWritable());
    }

    private void recordTransitionMetric(PathState next, String reason) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        String tags = "profile=" + profileTag + ",carrier=" + carrierMode.tagName
                + ",path=" + next.name().toLowerCase() + ",reason=" + (reason == null ? "none" : reason);
        DiagnosticMetrics.record("rss.transport.path.transition", activeEpoch, tags);
    }

    public void recordCloseDiagnostics() {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        String tags = "profile=" + profileTag + ",carrier=" + carrierMode.tagName
                + ",role=" + (serverRole ? "server" : "client");
        DiagnosticMetrics.record("rss.transport.path.udpBusinessBytes", udpBusinessBytes, tags);
        DiagnosticMetrics.record("rss.transport.path.tcpBusinessBytes", tcpBusinessBytes, tags);
        DiagnosticMetrics.record("rss.transport.path.fallbacks", fallbackCount, tags);
        DiagnosticMetrics.record("rss.transport.path.recoveries", recoveryCount, tags);
        DiagnosticMetrics.record("rss.transport.path.overlapViolations", overlapSendViolations, tags);
        DiagnosticMetrics.record("rss.transport.path.staleEpochDrops", staleEpochDrops, tags);
        DiagnosticMetrics.record("rss.transport.path.authFailures", authFailures, tags);
        DiagnosticMetrics.record("rss.transport.kcp.retransmits", kcpEngine.kcp().txRetransmitSegments(), tags);
        DiagnosticMetrics.record("rss.transport.kcp.fastRetransmits", kcpEngine.kcp().txFastRetransmitSegments(), tags);
        DiagnosticMetrics.record("rss.transport.fec.parityBytes", streamFec.stats().parityBytes + datagramFec.stats().parityBytes, tags);
        DiagnosticMetrics.record("rss.transport.fec.recovered", streamFec.stats().recoveredPackets + datagramFec.stats().recoveredPackets, tags);
    }

    private long nextNonZeroRandom() {
        long v = rng.nextLong();
        return v == 0L ? 1L : v;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (tcpActiveEnteredMillis >= 0) {
            totalTcpFallbackMillis += Math.max(0L, now - tcpActiveEnteredMillis);
            tcpActiveEnteredMillis = -1L;
        }
        closed = true;
        PathState prev = state;
        state = PathState.CLOSED;
        recordCloseDiagnostics();
        while (!pendingDatagrams.isEmpty()) {
            QueuedDatagram q = pendingDatagrams.pollFirst();
            int len = q.payload.readableBytes();
            q.payload.release();
            pendingDatagramsBytes -= len;
            kcpEngine.memorySlice().release(len);
        }
        pendingDatagramsBytes = 0L;
        pacingScheduler.close();
        datagramWireAdapter.close();
        kcpEngine.close();
        streamFec.close();
        datagramFec.close();
        tcpStreamDecoder.close();
        if (tcpPath != null) {
            tcpPath.close();
        }
        udpPath.close();
        listener.onStateChanged(prev, PathState.CLOSED, activeEpoch, "closed");
    }
}
