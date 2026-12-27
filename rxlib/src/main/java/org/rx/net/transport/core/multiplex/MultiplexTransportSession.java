package org.rx.net.transport.core.multiplex;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.util.collection.IntObjectHashMap;
import lombok.extern.slf4j.Slf4j;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.Sockets;
import org.rx.net.rss.RssUdpMtuBudget;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.socks.SocksConfig;
import org.rx.net.transport.core.TransportPipeline;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.FecEngineFactory;
import org.rx.net.transport.core.fec.FecStats;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPacingScheduler;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpEngine;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.stream.StreamFrameCodec;
import org.rx.net.transport.core.stream.StreamResumeBuffer;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.rx.net.transport.core.wire.OpenClaimTable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Scheme B shared authenticated Transport Core session ("RXU4" v4) implementing:
 * <ul>
 *   <li>One shared authenticated session, physical UDP carrier, epoch/path state machine,
 *       on-demand fallback TCP socket, {@link SendBudget}, and {@link UdpPacingScheduler}.</li>
 *   <li>Independent per-stream {@link KcpEngine} + {@link FecEngine} + {@link MultiplexStreamChannel}
 *       for reliable streams (ZERO cross-stream HOL on healthy UDP).</li>
 *   <li>Independent per-flow non-ARQ {@link DatagramFlowHandle} for native UDP datagrams.</li>
 *   <li>Unified Cold 1-RTT, Warm 0-RTT (ticket/grant), and Hot live-session OPEN paths.</li>
 *   <li>Atomic {@link OpenClaimTable} dedup/tombstone enforcement and bounded DRR fair scheduling.</li>
 *   <li>Shared 4-phase {@code UDP_ACTIVE <-> TCP_ACTIVE} failover with batched {@code PKT_STREAM_RESUME_STATE}.</li>
 * </ul>
 * Confined strictly to a single Netty IO {@link EventLoop}.
 */
@Slf4j
public final class MultiplexTransportSession {
    public enum LifecycleState {
        CONNECTING,
        ACTIVE,
        DRAINING,
        CLOSED
    }

    /** Business-agnostic server callback invoked after atomic {@link OpenClaimTable} claim succeeds. */
    public interface ServerOpenHandler {
        void onOpenStream(MultiplexTransportSession session,
                          MultiplexStreamChannel streamChannel,
                          NativeProtocol.OpenRequest request,
                          OpenClaimTable.ClaimRecord claimRecord,
                          Consumer<NativeProtocol.OpenResult> resultCallback);

        void onOpenDatagramFlow(MultiplexTransportSession session,
                                DatagramFlowHandle flowHandle,
                                NativeProtocol.OpenRequest request,
                                OpenClaimTable.ClaimRecord claimRecord,
                                Consumer<NativeProtocol.OpenResult> resultCallback);
    }

    /** Handle for an independent non-ARQ native UDP datagram flow inside a shared session. */
    public static final class DatagramFlowHandle {
        private final MultiplexTransportSession session;
        private final int flowId;
        private final int ttlMillis;
        private volatile Consumer<ByteBuf> inboundListener;
        private volatile Runnable closeListener;
        private volatile boolean closed;

        DatagramFlowHandle(MultiplexTransportSession session, int flowId, int ttlMillis) {
            this.session = session;
            this.flowId = flowId;
            this.ttlMillis = Math.max(20, ttlMillis);
        }

        public int flowId() {
            return flowId;
        }

        public MultiplexTransportSession session() {
            return session;
        }

        public void setInboundListener(Consumer<ByteBuf> listener) {
            this.inboundListener = listener;
        }

        /** S05: Registers a one-shot cleanup callback invoked when this flow or its owning session closes. */
        public void setCloseListener(Runnable listener) {
            this.closeListener = listener;
            if (closed) {
                fireCloseListener();
            }
        }

        private void fireCloseListener() {
            Runnable l = closeListener;
            if (l != null) {
                closeListener = null;
                try {
                    l.run();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean sendDatagram(ByteBuf payload) {
            return sendDatagram(payload, ttlMillis);
        }

        public boolean sendDatagram(ByteBuf payload, int overrideTtlMillis) {
            if (closed || payload == null || !payload.isReadable()) {
                return false;
            }
            return session.sendFlowDatagram(flowId, payload, overrideTtlMillis);
        }

        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            fireCloseListener();
            session.closeDatagramFlow(flowId, 0, true);
        }

        public boolean isClosed() {
            return closed;
        }

        void deliverInbound(ByteBuf data) {
            Consumer<ByteBuf> l = inboundListener;
            if (!closed && l != null) {
                l.accept(data);
            } else {
                data.release();
            }
        }

        void markClosedInternal() {
            closed = true;
            fireCloseListener();
        }
    }

    /** Optional hook for Z3 CoreDatagramCodec/Fragmenter without coupling Z2 to Z3. */
    public interface DatagramWireAdapter {
        void encodeForUdp(ByteBuf rawDatagram, int maxUnitPayloadBytes, Consumer<ByteBuf> unitOut);

        void decodeFromUdp(ByteBuf unit, Consumer<ByteBuf> datagramOut);

        void encodeForTcp(ByteBuf rawDatagram, int maxFramePayloadBytes, Consumer<ByteBuf> frameOut);

        void decodeFromTcp(ByteBuf frame, Consumer<ByteBuf> datagramOut);

        default void close() {
        }
    }

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long TICK_INTERVAL_MILLIS = 10L;
    private static final long OPEN_RETRY_MILLIS = 600L;
    private static final long[] OPEN_RETRY_SCHEDULE_MILLIS = {300L, 500L, 750L, 1_000L};
    private static final int MAX_HOT_OPEN_RETRIES = 16;
    private static final long TCP_LOST_GRACE_MILLIS = 3_000L;
    private static final long SWITCH_RETRY_MILLIS = 400L;
    private static final int MAX_SWITCH_ATTEMPTS = 12;
    private static final int MAX_TCP_FRAME = 16512;
    private static final int MAX_SEEN_BIND_CHALLENGES = 16;
    private static final int STREAM_ID_LIMIT = 0x7FFF_FF00;
    private static final String TCP_LEN_DEC = "rxNativeTcpLen";
    private static final String TCP_IN_HANDLER = "rxNativeTcpIn";

    private static final int SWITCH_PHASE_NONE = 0;
    private static final int SWITCH_PHASE_PREPARE = 1;
    private static final int SWITCH_PHASE_COMMITTING = 2;

    private final EventLoop sessionLoop;
    private final boolean serverRole;
    private final MultiplexSessionConfig config;
    private final MultiplexSocketSnapshot socketSnapshot;
    private final ControlTimingPolicy controlPolicy;
    private final MultiplexCarrierAdapter carrierAdapter;
    private final RecoveryMemoryBudget memoryBudget;
    private final RecoveryMemoryBudget.Slice sessionBudgetSlice;
    private final LongSupplier clockMillis;
    private final long createdMillis;
    private final Random rng = new Random();

    private final long serverInstanceId;
    private final int serverGeneration;
    private final OpenClaimTable claimTable;
    private final ServerOpenHandler serverOpenHandler;

    private long sessionId;
    private final String peerId;
    private final byte[] authSecret;
    private byte[] clientNonce;
    private byte[] serverNonce;
    private final RssProfile profile;
    private final UdpCarrierMode carrierMode;
    private final boolean aead;
    private final int compressionLevel;
    private int negotiatedMtu;
    private int maxStreams;
    private int maxFlows;

    private volatile LifecycleState lifecycleState = LifecycleState.CONNECTING;
    private volatile PathState pathState = PathState.UDP_CONNECTING;
    private int activeEpoch = 1;
    private volatile boolean clientConfirmed;
    private final NativeProtocol.AntiAmplificationWindow antiAmp = new NativeProtocol.AntiAmplificationWindow();

    // Shared carrier channels & endpoints
    private Channel udpPrimaryChannel;
    private Channel udpPreviousChannel;
    private MultiplexCarrierAdapter.UdpCarrierHandle activeUdpCarrierHandle;
    private boolean udpReadyForSend;
    private boolean udpAttemptInvalidated;
    private ScheduledFuture<?> udpRebuildTimer;
    private long udpRebuildBackoffMillis = 1_000L;
    private long udpPreviousChannelExpireMillis;
    private Channel serverUdpReturnChannel;
    private volatile InetSocketAddress udpPeerPrimary;
    private final int serverPrimaryUdpPort;
    private final int serverAliasUdpPort;
    // U00a: Full-range Native v4 UDP port hopping state (client rotation + server monotonic peer migration)
    private volatile int hopPortFirst;
    private volatile int hopPortLast;
    private long hopIntervalMillis = MultiplexSessionConfig.DEFAULT_UDP_HOP_INTERVAL_MILLIS;
    private long lastHopSwitchMillis;
    private volatile long hopSwitchCount;
    private volatile int currentHopPort;
    private boolean hopSwitchInFlight;
    private final Set<Integer> observedHopPorts = new LinkedHashSet<>();
    private int highestMigratedUdpEpoch;
    private long highestMigratedUdpSeq;

    // Shared on-demand fallback TCP socket (1 TCP socket for the entire multiplexed session!)
    private Channel fallbackTcpChannel;
    private Channel pendingInitialTcpChannel;
    private Channel pendingFallbackTcpChannel;
    private byte[] pendingTcpBindChallenge;
    private int pendingTcpBindEpoch;
    private TcpPath.ConnectCallback pendingTcpBindCallback;
    private ScheduledFuture<?> pendingTcpBindTimeout;
    private boolean tcpDialInFlight;
    private int lastAcceptedTcpBindEpoch;
    private final Deque<byte[]> seenTcpBindChallenges = new ArrayDeque<>();

    // Shared auth, health, budget, pacing
    private NativeProtocol.SessionPacketAuth packetAuth;
    private final UdpFirstProtocol.PacketAuth.DecodedPacket decodedScratch = new UdpFirstProtocol.PacketAuth.DecodedPacket();
    private final PathHealthMonitor health;

    private static long configuredDeadTimeoutMillis() {
        long ms = Long.getLong("app.rss.adaptive.udpDeadTimeoutMillis", PathHealthMonitor.DEFAULT_UDP_DEAD_TIMEOUT_MILLIS);
        return Math.max(PathHealthMonitor.MIN_UDP_DEAD_TIMEOUT_MILLIS,
                Math.min(PathHealthMonitor.MAX_UDP_DEAD_TIMEOUT_MILLIS, ms));
    }
    private final SendBudget sendBudget;
    private final org.rx.net.transport.core.stream.SharedSessionCongestionControl sharedCc;
    private final UdpPacingScheduler pacingScheduler;
    private final SessionUdpPath udpPath = new SessionUdpPath();
    private final SessionTcpPath tcpPath = new SessionTcpPath();

    // Client connect & warm grant state
    private NativeProtocol.NativeGrant initialGrant;
    private NativeProtocol.OpenRequest pendingInitialOpen;
    private boolean usedWarmZeroRtt;
    private boolean warmRejectedNotExecuted;
    private volatile long connectStartMillis;
    private long coldConnectDeadlineNanos;
    private long coldUdpWindowMillis;
    private long coldUdpFallbackAtMillis;
    private int sessionOpenAttempts;
    private boolean initialTcpDialing;
    private ScheduledFuture<?> openRetryTimer;
    // Server initial-open sync window & cached result for duplicate SESSION_OPEN idempotency (S01)
    private long initialOpenId;
    private boolean deferDirectInitialOpenResult;
    private volatile NativeProtocol.OpenResult cachedInitialOpenResult;
    private ScheduledFuture<?> tickTimer;
    private long armedTickDeadlineMillis = Long.MAX_VALUE;
    private long dynamicTickCount;
    // R0/P00 low-overhead layered diagnostic counters (primitive fields, zero per-packet allocation)
    private long drainCallCount;
    private long rescheduleTickCallCount;
    private long nextDelayScanCount;
    private long sendSealedUdpCount;
    private long antiAmpDropCount;
    private long mtuDropCount;
    private long reliablePacingRejectCount;
    private long parityShedCount;
    // P02: EventLoop batch scope & coalesced Netty UDP write/flush
    private int eventBatchDepth;
    private boolean batchNeedsDrain;
    private boolean batchNeedsReschedule;
    private boolean serverReadBurstActive;
    private boolean serverReadBurstQueued;
    private long nettyWriteCount;
    private long nettyFlushCount;
    // Owned by the session loop. ACK-only streams never acquire a share of the send window.
    private int activeBulkStreams;
    private Runnable onClosedCallback;
    private Runnable onGrantRejectedCallback;
    private volatile long lastActivityMillis;
    private long tcpLostSinceMillis = -1L;

    // Multiplexed streams & datagram flows (Scheme B!)
    private int nextClientStreamId = 1; // odd: 1, 3, 5...
    private int nextClientFlowId = 2;   // even: 2, 4, 6...
    private int lastAcceptedStreamId;
    private int lastAcceptedFlowId;
    private final IntObjectHashMap<StreamEntry> streams = new IntObjectHashMap<>();
    private final IntObjectHashMap<DatagramFlowEntry> flows = new IntObjectHashMap<>();
    private final Deque<PendingClientStreamOpen> queuedClientStreams = new ArrayDeque<>();
    private final Deque<PendingClientFlowOpen> queuedClientFlows = new ArrayDeque<>();
    private final ArrayList<StreamEntry> tickStreamsScratch = new ArrayList<>();
    private final ArrayList<StreamEntry> writabilityScratch = new ArrayList<>();
    private static final int DRR_QUANTUM_BYTES = 16 * 1024;
    private static final int DRR_MAX_DEFICIT_BYTES = 64 * 1024;
    private int drrCursor;
    private long lastDatagramTxMillis = -1L;
    private boolean lastNotifiedBulkBackpressured;
    private boolean awaitingPeerActivity;
    private final java.util.concurrent.atomic.AtomicInteger pendingPeerResponseCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private long lastBusinessActivityMillis = -1L;
    private long lastActiveProbeSentAtMillis = -1L;

    // Path switch state (session-level 4-phase barrier)
    private int switchPhase = SWITCH_PHASE_NONE;
    private int pendingEpoch;
    private int pendingTargetPath;
    private long pendingSwitchChallenge;
    private long pendingServerChallenge;
    private long lastCommittedServerChallenge;
    private int switchAttempts;
    private long nextSwitchRetryMillis = -1L;
    private long lastActiveProbeSentMillis = -1L;
    private boolean tcpConnecting;
    private long nextTcpDialAllowedMillis;

    // Metrics
    private volatile int tcpFallbackDialCount;
    private volatile long firstTcpDialNanos;
    private volatile int tcpFallbackCloseCount;
    private volatile long fallbackSwitchCount;
    private volatile long recoverySwitchCount;
    private volatile long totalStreamsOpened;
    private volatile long totalFlowsOpened;
    private volatile long earlyBytesBuffered;
    private volatile long earlyBytesForwarded;
    private volatile boolean closed;

    // ---- Inner per-stream & per-flow state ----

    private final class StreamEntry {
        final int streamId;
        long openId;
        NativeProtocol.OpenRequest openRequest;
        final MultiplexStreamChannel channel;
        final KcpEngine kcpEngine;
        final FecEngine streamFec;
        final StreamFrameCodec.Decoder tcpStreamDecoder;
        final Consumer<ByteBuf> fecWireOut;
        final Consumer<ByteBuf> fecAppOut;
        final Consumer<ByteBuf> fecCtrlOut;
        final BooleanSupplier canDeliverTcpInbound;
        final StreamFrameCodec.FrameListener tcpStreamListener;

        ChannelPromise openPromise;
        Consumer<MultiplexStreamChannel> preConnectInit;
        boolean openConfirmed;
        boolean tcpNeedExplicitOffset = true;
        boolean inboundPaused;
        boolean closed;
        long openStartMillis;
        long openSentMillis;
        long openDeadlineNanos;
        int openRetries;
        int drrDeficit;
        int tickEmittedBytes;
        int tickBulkQuotaBytes;
        byte[] bufferedEarlyData; // N4: held until session confirmed (transparent proxy safe default)
        int bufferedEarlyReservedBytes;

        StreamEntry(int streamId, long openId, NativeProtocol.OpenRequest openRequest,
                    MultiplexStreamChannel channel, KcpProfileParams kcpParams, ByteBufAllocator alloc) {
            this.streamId = streamId;
            this.openId = openId;
            this.openRequest = openRequest;
            this.channel = channel;
            int nativeOuterOverhead = NativeProtocol.ENVELOPE_OVERHEAD_BYTES + NativeProtocol.STREAM_PREFIX_BYTES;
            this.streamFec = FecEngineFactory.create(profile, false, alloc, clockMillis, false, memoryBudget,
                    nativeOuterOverhead, null);
            int effectiveKcpMtu = configureFecPayloadLimit(streamFec, false);
            this.fecWireOut = buf -> sendStreamFecPacket(this, buf);
            this.fecAppOut = buf -> deliverStreamKcpInput(this, buf);
            this.fecCtrlOut = buf -> sendStreamFecCtrl(this, buf);
            this.kcpEngine = new KcpEngine(
                    streamId,
                    effectiveKcpMtu,
                    kcpParams,
                    (kcpPacket, core) -> onStreamKcpWireOutput(this, kcpPacket),
                    new KcpEngine.Listener() {
                        @Override
                        public void onData(ByteBuf data) {
                            channel.deliverInbound(data);
                        }

                        @Override
                        public void onRemoteFin() {
                            channel.onStreamRemoteFin();
                        }

                        @Override
                        public void onReset(int reasonCode) {
                            channel.onStreamReset(reasonCode);
                        }

                        @Override
                        public void onWritabilityChanged(boolean writable) {
                            channel.onStreamWritabilityChanged(isStreamWritableInternal(StreamEntry.this));
                        }
                    },
                    alloc,
                    memoryBudget,
                    clockMillis
            );
            final int outerOverhead = NativeProtocol.ENVELOPE_OVERHEAD_BYTES
                    + NativeProtocol.STREAM_PREFIX_BYTES + this.streamFec.maxOverheadBytes();
            if (sharedCc != null) {
                int mss = Math.max(1, effectiveKcpMtu - KcpCore.IKCP_OVERHEAD);
                int maxCwnd = Math.max(16, Math.min(kcpParams.maxSndWnd, kcpParams.maxInflightBytes / mss));
                this.kcpEngine.setCongestionControl(sharedCc.newStreamAdapter(maxCwnd));
            }
            seedStreamInitialRtt(this.kcpEngine.kcp());
            this.kcpEngine.setSendGate(new org.rx.net.transport.core.internal.vendor.kcp.KcpCore.SendGate() {
                @Override
                public void onBacklogChanged(boolean active) {
                    activeBulkStreams += active ? 1 : -1;
                }

                @Override
                public boolean canEmit(int kcpBytes) {
                    if (tickBulkQuotaBytes > 0 && tickEmittedBytes >= tickBulkQuotaBytes) {
                        return false;
                    }
                    int estWire = kcpBytes + outerOverhead;
                    if (!antiAmp.canConsumeSend(estWire)) {
                        return false;
                    }
                    if (!pacingScheduler.tryReserveReliable(estWire, clockMillis.getAsLong())) {
                        return false;
                    }
                    if (!antiAmp.tryReserveSend(estWire)) {
                        return false;
                    }
                    return true;
                }

                @Override
                public void onFlushComplete() {
                    antiAmp.releaseUnspentReservations();
                    pacingScheduler.releaseUnspentReliableReservations();
                }
            });
            this.kcpEngine.setBudgetWakeup(() -> {
                if (!MultiplexTransportSession.this.closed && !this.closed && sessionLoop != null) {
                    sessionLoop.execute(() -> {
                        if (!MultiplexTransportSession.this.closed && !this.closed) {
                            this.kcpEngine.onBudgetAvailable(clockMillis.getAsLong());
                            this.channel.onStreamWritabilityChanged(isStreamWritableInternal(StreamEntry.this));
                            rescheduleTick();
                        }
                    });
                }
            });
            this.tcpStreamDecoder = new StreamFrameCodec.Decoder(alloc, this.kcpEngine.memorySlice());
            this.canDeliverTcpInbound = () -> !MultiplexTransportSession.this.closed && !this.closed && !this.inboundPaused;
            this.tcpStreamListener = new StreamFrameCodec.FrameListener() {
                @Override
                public void onData(long offset, ByteBuf payload) {
                    ByteBuf delivered = kcpEngine.resumeBuffer().acceptInbound(offset, payload);
                    if (delivered != null) {
                        channel.deliverInbound(delivered);
                    }
                    if (kcpEngine.resumeBuffer().checkRemoteFinReady()) {
                        channel.onStreamRemoteFin();
                        sendStreamTcpDeliveryAck(StreamEntry.this, true);
                    } else {
                        sendStreamTcpDeliveryAck(StreamEntry.this, false);
                    }
                }

                @Override
                public void onDeliveryAck(long deliveredOffset, boolean finAck) {
                    kcpEngine.confirmDelivered(deliveredOffset);
                    if (finAck) {
                        kcpEngine.resumeBuffer().confirmLocalFin();
                    }
                    channel.checkCloseDrain();
                }

                @Override
                public void onFin(long finOffset) {
                    if (kcpEngine.resumeBuffer().recordRemoteFin(finOffset)) {
                        channel.onStreamRemoteFin();
                    }
                    sendStreamTcpDeliveryAck(StreamEntry.this, true);
                }

                @Override
                public void onReset(int reasonCode) {
                    kcpEngine.resumeBuffer().markReset(reasonCode);
                    channel.onStreamReset(reasonCode);
                }
            };
        }

        void releaseBufferedEarly() {
            if (bufferedEarlyReservedBytes > 0) {
                kcpEngine.memorySlice().release(bufferedEarlyReservedBytes);
                bufferedEarlyReservedBytes = 0;
            }
            bufferedEarlyData = null;
        }

        void closeResources() {
            if (closed) {
                return;
            }
            closed = true;
            releaseBufferedEarly();
            if (DiagnosticMetrics.isEnabled()) {
                String tags = diagnosticTags();
                kcpEngine.recordDiagnostics(tags);
                FecStats fec = streamFec.stats();
                DiagnosticMetrics.record("rx.core.fec.recovered.bytes", fec.recoveredBytes, tags);
                DiagnosticMetrics.record("rx.core.fec.unrecoverable.groups", fec.unrecoverableGroups, tags);
                DiagnosticMetrics.record("rx.core.fec.late_or_duplicate.shards", fec.lateOrDuplicateShards, tags);
                DiagnosticMetrics.record("rx.core.fec.encode.ns", fec.encodeNanos, tags);
                DiagnosticMetrics.record("rx.core.fec.decode.ns", fec.decodeNanos, tags);
            }
            try {
                tcpStreamDecoder.close();
            } catch (Exception ignored) {
            }
            try {
                streamFec.close();
            } catch (Exception ignored) {
            }
            try {
                kcpEngine.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final class DatagramFlowEntry {
        final int flowId;
        final long openId;
        NativeProtocol.OpenRequest openRequest;
        final DatagramFlowHandle handle;
        final FecEngine datagramFec;
        final DatagramWireAdapter wireAdapter;
        final Consumer<ByteBuf> fecWireOut;
        final Consumer<ByteBuf> fecAppOut;
        final Consumer<ByteBuf> fecCtrlOut;
        CompletableFuture<DatagramFlowHandle> openFuture;
        boolean openConfirmed;
        boolean closed;
        long openStartMillis;
        long openSentMillis;
        long lastActivityMillis;
        int openRetries;
        int activeTtlMillis;
        int maxUdpPayload;
        byte[] bufferedEarlyDatagram;
        int bufferedEarlyReservedBytes;

        DatagramFlowEntry(int flowId, long openId, NativeProtocol.OpenRequest openRequest,
                          int ttlMillis, DatagramWireAdapter wireAdapter, ByteBufAllocator alloc) {
            this.flowId = flowId;
            this.openId = openId;
            this.openRequest = openRequest;
            this.lastActivityMillis = clockMillis.getAsLong();
            this.activeTtlMillis = Math.max(20, ttlMillis);
            this.handle = new DatagramFlowHandle(MultiplexTransportSession.this, flowId, this.activeTtlMillis);
            this.wireAdapter = wireAdapter != null ? wireAdapter
                    : new org.rx.net.transport.core.datagram.CoreDatagramWireAdapter(alloc, sessionBudgetSlice, true);
            int nativeOuterOverhead = NativeProtocol.ENVELOPE_OVERHEAD_BYTES + NativeProtocol.STREAM_PREFIX_BYTES;
            this.datagramFec = FecEngineFactory.create(profile, true, alloc, clockMillis, false, memoryBudget,
                    nativeOuterOverhead, null);
            this.maxUdpPayload = configureFecPayloadLimit(datagramFec, true);
            this.fecWireOut = buf -> sendFlowFecPacket(this, buf);
            this.fecAppOut = buf -> deliverFlowDatagram(this, buf);
            this.fecCtrlOut = buf -> sendFlowFecCtrl(this, buf);
        }

        void releaseBufferedEarly() {
            if (bufferedEarlyReservedBytes > 0) {
                sessionBudgetSlice.release(bufferedEarlyReservedBytes);
                bufferedEarlyReservedBytes = 0;
            }
            bufferedEarlyDatagram = null;
        }

        void closeResources() {
            if (closed) {
                return;
            }
            closed = true;
            releaseBufferedEarly();
            handle.markClosedInternal();
            try {
                datagramFec.close();
            } catch (Exception ignored) {
            }
            if (wireAdapter != null) {
                try {
                    wireAdapter.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static final class PendingClientStreamOpen {
        final byte[] metadata;
        final byte[] earlyData;
        final boolean allowEarlyForward;
        final Consumer<MultiplexStreamChannel> preConnectInit;
        final ChannelPromise promise;
        final MultiplexStreamChannel channel;
        final int streamId;
        final long openId;
        final long openDeadlineNanos;

        PendingClientStreamOpen(int streamId, long openId, byte[] metadata, byte[] earlyData,
                                boolean allowEarlyForward, Consumer<MultiplexStreamChannel> preConnectInit,
                                MultiplexStreamChannel channel, ChannelPromise promise, long openDeadlineNanos) {
            this.streamId = streamId;
            this.openId = openId;
            this.metadata = metadata;
            this.earlyData = earlyData;
            this.allowEarlyForward = allowEarlyForward;
            this.preConnectInit = preConnectInit;
            this.channel = channel;
            this.promise = promise;
            this.openDeadlineNanos = openDeadlineNanos;
        }
    }

    private static final class PendingClientFlowOpen {
        final int flowId;
        final long openId;
        final byte[] metadata;
        final byte[] earlyDatagram;
        final int ttlMillis;
        final DatagramWireAdapter wireAdapter;
        final CompletableFuture<DatagramFlowHandle> future;

        PendingClientFlowOpen(int flowId, long openId, byte[] metadata, byte[] earlyDatagram,
                              int ttlMillis, DatagramWireAdapter wireAdapter,
                              CompletableFuture<DatagramFlowHandle> future) {
            this.flowId = flowId;
            this.openId = openId;
            this.metadata = metadata;
            this.earlyDatagram = earlyDatagram;
            this.ttlMillis = ttlMillis;
            this.wireAdapter = wireAdapter;
            this.future = future;
        }
    }

    // ---- Factories ----

    public static MultiplexTransportSession createClient(EventLoop sessionLoop,
                                                         MultiplexSessionConfig config,
                                                         SocksConfig rawSocksConfig,
                                                         NativeProtocol.NativeGrant optionalGrant,
                                                         RecoveryMemoryBudget budget,
                                                         Runnable onGrantRejected,
                                                         Runnable onClosed) {
        return createClient(sessionLoop, config, MultiplexSocketSnapshot.fromSocksConfig(rawSocksConfig),
                optionalGrant, budget, onGrantRejected, onClosed, null, 0L);
    }

    public static MultiplexTransportSession createClient(EventLoop sessionLoop,
                                                         MultiplexSessionConfig config,
                                                         MultiplexSocketSnapshot socketSnapshot,
                                                         NativeProtocol.NativeGrant optionalGrant,
                                                         RecoveryMemoryBudget budget,
                                                         Runnable onGrantRejected,
                                                         Runnable onClosed,
                                                         MultiplexCarrierAdapter carrierAdapter,
                                                         long initialDeadlineNanos) {
        return new MultiplexTransportSession(sessionLoop, config, socketSnapshot, optionalGrant,
                budget, onGrantRejected, onClosed, carrierAdapter, initialDeadlineNanos);
    }

    public static MultiplexTransportSession createServer(EventLoop sessionLoop,
                                                         SocksConfig serverSocksConfig,
                                                         NativeProtocol.DecodedSessionOpen decodedOpen,
                                                         byte[] authSecret,
                                                         Channel initialUdpChannel,
                                                         InetSocketAddress clientUdpAddr,
                                                         int serverPrimaryUdpPort,
                                                         int serverAliasUdpPort,
                                                         Channel initialFallbackTcp,
                                                         long serverInstanceId,
                                                         int serverGeneration,
                                                         OpenClaimTable claimTable,
                                                         ServerOpenHandler openHandler,
                                                         RecoveryMemoryBudget budget,
                                                         Runnable onClosed) {
        return createServer(sessionLoop, MultiplexSocketSnapshot.fromSocksConfig(serverSocksConfig),
                decodedOpen, authSecret, initialUdpChannel, clientUdpAddr, serverPrimaryUdpPort,
                serverAliasUdpPort, initialFallbackTcp, serverInstanceId, serverGeneration,
                claimTable, openHandler, budget, onClosed);
    }

    public static MultiplexTransportSession createServer(EventLoop sessionLoop,
                                                         MultiplexSocketSnapshot serverSnapshot,
                                                         NativeProtocol.DecodedSessionOpen decodedOpen,
                                                         byte[] authSecret,
                                                         Channel initialUdpChannel,
                                                         InetSocketAddress clientUdpAddr,
                                                         int serverPrimaryUdpPort,
                                                         int serverAliasUdpPort,
                                                         Channel initialFallbackTcp,
                                                         long serverInstanceId,
                                                         int serverGeneration,
                                                         OpenClaimTable claimTable,
                                                         ServerOpenHandler openHandler,
                                                         RecoveryMemoryBudget budget,
                                                         Runnable onClosed) {
        return new MultiplexTransportSession(sessionLoop, serverSnapshot, decodedOpen, authSecret,
                initialUdpChannel, clientUdpAddr, serverPrimaryUdpPort, serverAliasUdpPort,
                initialFallbackTcp, serverInstanceId, serverGeneration, claimTable, openHandler,
                budget, onClosed);
    }

    // ---- Client Constructor ----

    private MultiplexTransportSession(EventLoop sessionLoop,
                                      MultiplexSessionConfig config,
                                      MultiplexSocketSnapshot socketSnapshot,
                                      NativeProtocol.NativeGrant optionalGrant,
                                      RecoveryMemoryBudget budget,
                                      Runnable onGrantRejected,
                                      Runnable onClosed,
                                      MultiplexCarrierAdapter carrierAdapter,
                                      long initialDeadlineNanos) {
        this.sessionLoop = sessionLoop;
        this.serverRole = false;
        this.config = config;
        this.socketSnapshot = socketSnapshot == null ? MultiplexSocketSnapshot.fromSocksConfig(null) : socketSnapshot;
        this.controlPolicy = config.controlTimingPolicy;
        this.carrierAdapter = carrierAdapter;
        this.health = this.controlPolicy != null
                ? PathHealthMonitor.forControlPolicy(this.controlPolicy, rng)
                : new PathHealthMonitor(configuredDeadTimeoutMillis(), PathHealthMonitor.DEFAULT_ACTIVE_PROBE_INTERVAL_MILLIS, null);
        this.memoryBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        this.profile = RssProfile.negotiated(config.profileId);
        long sliceCap = this.profile == RssProfile.WEAK ? (8L * 1024L * 1024L) : (4L * 1024L * 1024L);
        this.sessionBudgetSlice = new RecoveryMemoryBudget.Slice(this.memoryBudget, sliceCap);
        this.clockMillis = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        this.createdMillis = this.clockMillis.getAsLong();
        this.coldConnectDeadlineNanos = initialDeadlineNanos;
        this.serverInstanceId = 0L;
        this.serverGeneration = 0;
        this.claimTable = null;
        this.serverOpenHandler = null;
        this.onGrantRejectedCallback = onGrantRejected;
        this.onClosedCallback = onClosed;

        this.sessionId = nextNonZeroSessionId();
        this.peerId = config.peerId;
        this.authSecret = config.copyAuthSecret();
        this.clientNonce = new byte[NativeProtocol.CLIENT_NONCE_BYTES];
        SECURE_RANDOM.nextBytes(this.clientNonce);
        this.carrierMode = config.carrierMode;
        this.aead = config.aead;
        this.compressionLevel = config.compressionLevel;
        this.negotiatedMtu = RssUdpMtuBudget.negotiate(config.requestedMtu, RssUdpMtuBudget.MAX_DATAGRAM);
        this.maxStreams = config.maxStreamsPerSession;
        this.maxFlows = config.maxFlowsPerSession;
        this.udpPeerPrimary = config.udpTargetEndpoint;
        this.serverPrimaryUdpPort = 0;
        this.serverAliasUdpPort = 0;
        this.hopPortFirst = config.hopPortFirst;
        this.hopPortLast = config.hopPortLast;
        long propHopInterval = Long.getLong("app.rss.udpHop.intervalMillis", 0L);
        this.hopIntervalMillis = propHopInterval > 0L
                ? Math.max(200L, propHopInterval)
                : Math.max(200L, config.hopIntervalMillis);
        if (this.udpPeerPrimary != null && this.udpPeerPrimary.getPort() > 0) {
            this.currentHopPort = this.udpPeerPrimary.getPort();
        }
        this.initialGrant = config.zeroRttEnabled ? optionalGrant : null;

        this.sendBudget = createSessionSendBudget(this.profile);
        this.sharedCc = createSharedCongestionControl(this.profile, this.sendBudget);
        this.pacingScheduler = new UdpPacingScheduler(this.udpPath, this.sendBudget, this.sessionBudgetSlice);
        // Anti-amplification is a server-side defense against unvalidated client IPs; clients explicitly dial the server.
        this.antiAmp.markAddressValidated();
        this.lastActivityMillis = this.createdMillis;
        this.health.initAt(this.lastActivityMillis);
    }

    // ---- Server Constructor ----

    private MultiplexTransportSession(EventLoop sessionLoop,
                                      MultiplexSocketSnapshot serverSnapshot,
                                      NativeProtocol.DecodedSessionOpen decoded,
                                      byte[] authSecret,
                                      Channel initialUdpChannel,
                                      InetSocketAddress clientUdpAddr,
                                      int serverPrimaryUdpPort,
                                      int serverAliasUdpPort,
                                      Channel initialFallbackTcp,
                                      long serverInstanceId,
                                      int serverGeneration,
                                      OpenClaimTable claimTable,
                                      ServerOpenHandler openHandler,
                                      RecoveryMemoryBudget budget,
                                      Runnable onClosed) {
        NativeProtocol.SessionOpen open = decoded.open;
        this.sessionLoop = sessionLoop;
        this.serverRole = true;
        this.config = null;
        this.socketSnapshot = serverSnapshot == null ? MultiplexSocketSnapshot.fromSocksConfig(null) : serverSnapshot;
        this.controlPolicy = null;
        this.carrierAdapter = null;
        this.health = new PathHealthMonitor(configuredDeadTimeoutMillis(),
                PathHealthMonitor.DEFAULT_ACTIVE_PROBE_INTERVAL_MILLIS, null);
        this.memoryBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        this.profile = RssProfile.negotiated(open.profileId);
        long sliceCap = this.profile == RssProfile.WEAK ? (8L * 1024L * 1024L) : (4L * 1024L * 1024L);
        this.sessionBudgetSlice = new RecoveryMemoryBudget.Slice(this.memoryBudget, sliceCap);
        this.clockMillis = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        this.createdMillis = this.clockMillis.getAsLong();
        this.serverInstanceId = serverInstanceId;
        this.serverGeneration = serverGeneration;
        this.claimTable = claimTable;
        this.serverOpenHandler = openHandler;
        this.onClosedCallback = onClosed;

        this.sessionId = open.sessionId;
        this.peerId = open.peerId;
        this.authSecret = Arrays.copyOf(authSecret, authSecret.length);
        this.clientNonce = Arrays.copyOf(open.clientNonce, open.clientNonce.length);
        this.serverNonce = new byte[NativeProtocol.SERVER_NONCE_BYTES];
        SECURE_RANDOM.nextBytes(this.serverNonce);
        this.carrierMode = open.carrierMode;
        this.aead = (open.sessionFlags & NativeProtocol.FLAG_AEAD) != 0;
        boolean allowComp = (open.sessionFlags & NativeProtocol.FLAG_COMPRESS) != 0 && open.compressionLevel > 0;
        int svrComp = this.socketSnapshot.compressionLevel > 0
                ? this.socketSnapshot.compressionLevel : open.compressionLevel;
        this.compressionLevel = allowComp ? Math.max(1, Math.min(9, Math.min(open.compressionLevel, svrComp))) : 0;

        int serverMtu = this.socketSnapshot.maxUdpMtu > 0
                ? this.socketSnapshot.maxUdpMtu : SocksConfig.DEFAULT_DAILY_UDP_MTU;
        this.negotiatedMtu = RssUdpMtuBudget.negotiate(Math.min(serverMtu, open.udpMtu), RssUdpMtuBudget.MAX_DATAGRAM);
        int svrMaxStreams = this.socketSnapshot.maxStreamsPerSession > 0
                ? this.socketSnapshot.maxStreamsPerSession : NativeProtocol.DEFAULT_MAX_STREAMS_PER_SESSION;
        int svrMaxFlows = this.socketSnapshot.maxFlowsPerSession > 0
                ? this.socketSnapshot.maxFlowsPerSession : NativeProtocol.DEFAULT_MAX_FLOWS_PER_SESSION;
        this.maxStreams = Math.min(open.maxStreams, svrMaxStreams);
        this.maxFlows = Math.min(open.maxFlows, svrMaxFlows);

        this.serverUdpReturnChannel = initialUdpChannel;
        this.udpPeerPrimary = clientUdpAddr;
        this.serverPrimaryUdpPort = serverPrimaryUdpPort;
        this.serverAliasUdpPort = serverAliasUdpPort > 0 ? serverAliasUdpPort : serverPrimaryUdpPort;
        this.fallbackTcpChannel = initialFallbackTcp;
        this.clientConfirmed = initialFallbackTcp != null;
        if (initialFallbackTcp != null) {
            this.lastAcceptedTcpBindEpoch = 1;
            this.antiAmp.markAddressValidated();
        }

        this.sendBudget = createSessionSendBudget(this.profile);
        this.sharedCc = createSharedCongestionControl(this.profile, this.sendBudget);
        this.pacingScheduler = new UdpPacingScheduler(this.udpPath, this.sendBudget, this.sessionBudgetSlice);
        this.packetAuth = NativeProtocol.SessionPacketAuth.derive(
                this.authSecret, sessionId, profile.adaptiveId, carrierMode, aead, true, this.clientNonce, this.serverNonce);

        this.lastActivityMillis = this.createdMillis;
        this.health.initAt(this.lastActivityMillis);
        this.lifecycleState = LifecycleState.ACTIVE;
        this.pathState = initialFallbackTcp != null ? PathState.TCP_ACTIVE : PathState.UDP_ACTIVE;
        if (initialFallbackTcp != null) {
            this.health.enterTcpActive(this.lastActivityMillis);
            installFallbackTcpHandlers(initialFallbackTcp, this);
        }
        startTickTimer();
    }

    private static long nextNonZeroSessionId() {
        long sid;
        do {
            sid = SECURE_RANDOM.nextLong();
        } while (sid == 0L);
        return sid;
    }

    private static SendBudget createSessionSendBudget(RssProfile profile) {
        if (profile == RssProfile.WEAK) {
            // 15ms / 64 KiB burst (~53 pkts, ~95 KiB sk_buff << 426 KiB kernel rmem on 212 KiB rmem_max) paired
            // with maxMessagesPerRead=64 & Epoll recvmmsg prevents 1-vCPU scheduling token-discard starvation.
            return new SendBudget(4L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                    SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15, 64L * 1024L);
        }
        if (profile == RssProfile.DAILY) {
            return new SendBudget(8L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                    SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 30);
        }
        return new SendBudget();
    }

    private org.rx.net.transport.core.stream.SharedSessionCongestionControl createSharedCongestionControl(
            RssProfile profile, SendBudget budget) {
        KcpProfileParams kp = KcpProfileParams.forProfile(profile);
        if (!kp.usePacingCc) {
            return null;
        }
        boolean lowLat = profile == RssProfile.GAME_FEC || profile == RssProfile.GAME_REPLICATION;
        return new org.rx.net.transport.core.stream.SharedSessionCongestionControl(
                budget, kp.bdpGain, 8, kp.maxSndWnd, lowLat, clockMillis, this::activeBulkStreamCount);
    }

    public int activeBulkStreamCount() {
        return activeBulkStreams;
    }

    private String diagnosticTags() {
        return "profile=" + profile.configName + ",carrier=" + carrierMode.tagName
                + ",role=" + (serverRole ? "server" : "client");
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    public org.rx.net.transport.core.stream.SharedSessionCongestionControl sharedCongestionControl() {
        return sharedCc;
    }

    private void seedStreamInitialRtt(KcpCore kcp) {
        if (kcp == null || kcp.srtt() > 0) {
            return;
        }
        int seedRtt = sharedCc != null ? sharedCc.effectiveSrttMillis() : 0;
        if (seedRtt <= 0 && health.lastProbeRttMillis() > 0L) {
            seedRtt = (int) Math.min(Integer.MAX_VALUE, health.lastProbeRttMillis());
        }
        if (seedRtt > 0) {
            kcp.seedInitialRtt(seedRtt);
        } else if (profile == RssProfile.WEAK) {
            // Cold-start weak streams before first probe/session RTT: guard against 200ms spurious initial RTO
            // on 180-350ms WAN links while leaving rxSrtt=0 so the very first real ACK snaps SRTT immediately.
            kcp.setInitialRto(400);
        }
    }

    public long dynamicTickCount() {
        return dynamicTickCount;
    }

    public UdpPacingScheduler pacingScheduler() {
        return pacingScheduler;
    }

    public long drainCallCount() {
        return drainCallCount;
    }

    public long rescheduleTickCallCount() {
        return rescheduleTickCallCount;
    }

    public long nextDelayScanCount() {
        return nextDelayScanCount;
    }

    public long sendSealedUdpCount() {
        return sendSealedUdpCount;
    }

    public long antiAmpDropCount() {
        return antiAmpDropCount;
    }

    public long mtuDropCount() {
        return mtuDropCount;
    }

    public long reliablePacingRejectCount() {
        return reliablePacingRejectCount;
    }

    public long parityShedCount() {
        return parityShedCount;
    }

    public long nettyWriteCount() {
        return nettyWriteCount;
    }

    public long nettyFlushCount() {
        return nettyFlushCount;
    }

    /** P02: Opens a reentrant EventLoop batch so per-packet submits defer drain/flush/reschedule to batch exit. */
    void beginEventBatch() {
        eventBatchDepth++;
    }

    void endEventBatch() {
        endEventBatch(clockMillis.getAsLong());
    }

    void endEventBatch(long now) {
        if (eventBatchDepth <= 0) {
            return;
        }
        eventBatchDepth--;
        if (eventBatchDepth > 0) {
            return;
        }
        boolean doDrain = batchNeedsDrain;
        boolean doReschedule = batchNeedsReschedule;
        batchNeedsDrain = false;
        batchNeedsReschedule = false;
        if (doDrain && !closed && pathState.isUdpDataPath()) {
            drainPacingAndNotify(now);
        }
        udpPath.flushUdp();
        if (doReschedule) {
            rescheduleTick();
        }
    }

    public NativeProtocol.OpenResult initialOpenResult() {
        return cachedInitialOpenResult;
    }

    public void recordInitialOpenResult(NativeProtocol.OpenResult res) {
        if (res != null) {
            this.initialOpenId = res.openId;
            this.cachedInitialOpenResult = res;
        }
    }

    public boolean hasArmedTickTimer() {
        return tickTimer != null && !tickTimer.isDone();
    }

    // ---- Public Accessors & Metrics ----

    public EventLoop eventLoop() {
        return sessionLoop;
    }

    public long sessionId() {
        return sessionId;
    }

    public String peerId() {
        return peerId;
    }

    public RssProfile profile() {
        return profile;
    }

    public UdpCarrierMode carrierMode() {
        return carrierMode;
    }

    public int negotiatedMtu() {
        return negotiatedMtu;
    }

    public int compressionLevel() {
        return compressionLevel;
    }

    public boolean isAead() {
        return aead;
    }

    public InetSocketAddress udpPeerPrimary() {
        return udpPeerPrimary;
    }

    public long createdMillis() {
        return createdMillis;
    }

    public org.rx.net.EgressCodec fallbackTcpEgressCodec() {
        Channel tcp = fallbackTcpChannel;
        if (tcp == null) {
            return org.rx.net.EgressCodec.NONE;
        }
        org.rx.net.EgressCodec selected = tcp.attr(org.rx.net.EgressCodec.ATTR_SELECTED).get();
        return selected == null ? org.rx.net.EgressCodec.NONE : selected;
    }

    /** Returns the verified peer address observed on UDP, or on the cold TCP channel before UDP is seen. */
    public InetSocketAddress observedRemoteEndpoint() {
        InetSocketAddress udp = udpPeerPrimary;
        if (udp != null) {
            return udp;
        }
        Channel tcp = fallbackTcpChannel;
        if (tcp != null && tcp.remoteAddress() instanceof InetSocketAddress) {
            return (InetSocketAddress) tcp.remoteAddress();
        }
        return null;
    }

    /**
     * Registers that an upper-layer request is waiting for peer data even after KCP has ACKed the request bytes.
     * Drives active blackhole probing without introducing business-layer types into Transport Core.
     */
    public void incrementAwaitingPeerResponse() {
        int count = pendingPeerResponseCount.incrementAndGet();
        if (count == 1 && !closed && !serverRole) {
            Runnable task = () -> {
                if (!closed && lifecycleState == LifecycleState.ACTIVE && pendingPeerResponseCount.get() > 0) {
                    health.updateActivity(clockMillis.getAsLong(), true);
                    rescheduleTick();
                }
            };
            if (sessionLoop.inEventLoop()) {
                task.run();
            } else {
                try {
                    sessionLoop.execute(task);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    public void decrementAwaitingPeerResponse() {
        int remaining = pendingPeerResponseCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
        if (remaining == 0 && !closed && !serverRole) {
            Runnable task = () -> {
                if (!closed) {
                    long now = clockMillis.getAsLong();
                    if (!hasActiveTrafficOrUnacked(now)) {
                        health.updateActivity(now, false);
                    }
                    rescheduleTick();
                }
            };
            if (sessionLoop.inEventLoop()) {
                task.run();
            } else {
                try {
                    sessionLoop.execute(task);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    public LifecycleState lifecycleState() {
        return lifecycleState;
    }

    public PathState pathState() {
        return closed ? PathState.CLOSED : pathState;
    }

    public boolean usingUdp() {
        return !closed && pathState.isUdpDataPath();
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean isClientConfirmed() {
        return clientConfirmed;
    }

    public int activeStreamCount() {
        return streams.size();
    }

    public int activeFlowCount() {
        return flows.size();
    }

    public int maxStreams() {
        return maxStreams;
    }

    public int maxFlows() {
        return maxFlows;
    }

    public int currentEpoch() {
        return activeEpoch;
    }

    public boolean hasFallbackTcpSocket() {
        Channel ch = fallbackTcpChannel;
        return ch != null && ch.isOpen();
    }

    /** Local monotonic timestamp of the first actual fallback attempt, zero until then. */
    public long firstTcpDialNanos() {
        return firstTcpDialNanos;
    }

    public int tcpFallbackDialCount() {
        return tcpFallbackDialCount;
    }

    public int tcpFallbackCloseCount() {
        return tcpFallbackCloseCount;
    }

    public long fallbackSwitchCount() {
        return fallbackSwitchCount;
    }

    public long recoverySwitchCount() {
        return recoverySwitchCount;
    }

    public long totalStreamsOpened() {
        return totalStreamsOpened;
    }

    public long totalFlowsOpened() {
        return totalFlowsOpened;
    }

    public boolean usedWarmZeroRtt() {
        return usedWarmZeroRtt;
    }

    public boolean wasWarmRejectedNotExecuted() {
        return warmRejectedNotExecuted;
    }

    public long earlyBytesBuffered() {
        return earlyBytesBuffered;
    }

    public long earlyBytesForwarded() {
        return earlyBytesForwarded;
    }

    public long lastActivityMillis() {
        return lastActivityMillis;
    }

    public long connectStartMillis() {
        return connectStartMillis;
    }

    public int hopPortFirst() {
        return hopPortFirst;
    }

    public int hopPortLast() {
        return hopPortLast;
    }

    public long hopIntervalMillis() {
        return hopIntervalMillis;
    }

    public long hopSwitchCount() {
        return hopSwitchCount;
    }

    public int currentHopPort() {
        return currentHopPort;
    }

    public int observedHopPortCount() {
        synchronized (observedHopPorts) {
            return observedHopPorts.size();
        }
    }

    public List<Integer> observedHopPortsSnapshot() {
        synchronized (observedHopPorts) {
            return new ArrayList<>(observedHopPorts);
        }
    }

    private boolean isUdpHopEnabled() {
        return !serverRole
                && carrierMode == UdpCarrierMode.UDP_HOP
                && config != null && !config.fixedUdpTarget
                && hopPortFirst > 0 && hopPortLast > hopPortFirst;
    }

    public boolean isDeadCarrier() {
        if (closed || lifecycleState == LifecycleState.DRAINING) {
            return true;
        }
        if (pathState == PathState.TCP_ACTIVE) {
            Channel tcp = fallbackTcpChannel;
            return tcp == null || !tcp.isActive();
        }
        return false;
    }

    public boolean canAcceptMoreStreams() {
        return !isDeadCarrier()
                && (streams.size() + queuedClientStreams.size()) < maxStreams
                && nextClientStreamId < STREAM_ID_LIMIT;
    }

    public boolean canAcceptMoreFlows() {
        return !isDeadCarrier()
                && (flows.size() + queuedClientFlows.size()) < maxFlows
                && nextClientFlowId < STREAM_ID_LIMIT;
    }

    /**
     * S08: EventLoop-affine idle flow + idle session reaper (never inspects non-thread-safe IntObjectHashMap off-loop).
     */
    public void reapIfIdle(long nowMillis, long sessionIdleMillis, long deadCarrierIdleMillis, long flowIdleMillis) {
        if (closed) {
            return;
        }
        Runnable task = () -> {
            if (closed) {
                return;
            }
            long now = nowMillis > 0L ? nowMillis : clockMillis.getAsLong();
            if (!flows.isEmpty() && flowIdleMillis > 0L) {
                reapIdleDatagramFlows(now, flowIdleMillis);
            }
            if (streams.isEmpty() && flows.isEmpty()) {
                long idleAge = now - lastActivityMillis;
                long limit = isDeadCarrier() ? deadCarrierIdleMillis : sessionIdleMillis;
                if (limit > 0L && idleAge >= limit) {
                    close();
                }
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    /** Reaps idle datagram flows on this session (invoked by server hub reaper without per-session idle timers). */
    public void reapIdleDatagramFlows(long nowMillis, long idleTimeoutMillis) {
        if (closed || idleTimeoutMillis <= 0L) {
            return;
        }
        Runnable task = () -> {
            if (closed || flows.isEmpty()) {
                return;
            }
            long now = nowMillis > 0L ? nowMillis : clockMillis.getAsLong();
            List<DatagramFlowEntry> expired = null;
            for (DatagramFlowEntry f : flows.values()) {
                if (!f.closed && f.openConfirmed && (now - f.lastActivityMillis) >= idleTimeoutMillis) {
                    if (expired == null) {
                        expired = new ArrayList<>();
                    }
                    expired.add(f);
                }
            }
            if (expired != null) {
                for (DatagramFlowEntry f : expired) {
                    flows.remove(f.flowId);
                    f.closeResources();
                }
                if (streams.isEmpty() && flows.isEmpty()) {
                    awaitingPeerActivity = false;
                }
                rescheduleTick();
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            try {
                sessionLoop.execute(task);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public boolean matchesClientNonce(byte[] candidate) {
        return candidate != null && MessageDigest.isEqual(this.clientNonce, candidate);
    }

    public boolean verifyTcpBindMac(ByteBuf preface) {
        return serverNonce != null && NativeProtocol.verifyTcpBind(preface, serverNonce, authSecret);
    }

    // ---- Client API: Open Stream / Open Datagram Flow ----

    /**
     * Opens a new reliable stream on this session (Cold 1-RTT, Warm 0-RTT, or Hot live-session OPEN).
     */
    public ChannelFuture openStream(byte[] metadata,
                                    byte[] optionalEarlyData,
                                    boolean allowEarlyForward,
                                    Consumer<MultiplexStreamChannel> preConnectInit) {
        MultiplexStreamChannel ch = new MultiplexStreamChannel(this, 0,
                udpPrimaryChannel != null ? udpPrimaryChannel.localAddress() : null,
                config != null ? config.tcpServerEndpoint : null);
        ChannelPromise promise = new DefaultChannelPromise(ch, sessionLoop);
        Runnable task = () -> openStreamOnLoop(metadata, optionalEarlyData, allowEarlyForward, preConnectInit, promise);
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
        return promise;
    }

    private void openStreamOnLoop(byte[] metadata,
                                  byte[] optionalEarlyData,
                                  boolean allowEarlyForward,
                                  Consumer<MultiplexStreamChannel> preConnectInit,
                                  ChannelPromise outerPromise) {
        if (closed || lifecycleState == LifecycleState.DRAINING || !canAcceptMoreStreams()) {
            outerPromise.tryFailure(new ClosedChannelException());
            return;
        }
        int streamId = allocateClientStreamId();
        long openId = nextOpenId();
        MultiplexStreamChannel ch = new MultiplexStreamChannel(this, streamId,
                udpPrimaryChannel != null ? udpPrimaryChannel.localAddress() : null,
                config.tcpServerEndpoint);
        ChannelPromise streamPromise = new DefaultChannelPromise(ch, sessionLoop);
        streamPromise.addListener(f -> {
            if (f.isSuccess()) {
                outerPromise.trySuccess();
            } else {
                outerPromise.tryFailure(f.cause());
            }
        });
        // Wait: caller expects outboundFuture.channel() to be the actual MultiplexStreamChannel!
        // Use openStreamChannel() for direct channel-bearing future.
        openStreamWithChannelOnLoop(streamId, openId, metadata, optionalEarlyData, allowEarlyForward,
                preConnectInit, ch, streamPromise, 0L);
    }

    /**
     * Preferred client entry point returning a {@link ChannelFuture} whose {@code channel()} IS the
     * dedicated {@link MultiplexStreamChannel} for this stream (1:1 compatible with {@code RssUdpFirstSession.connectClient}).
     */
    public ChannelFuture openStreamChannel(byte[] metadata,
                                           byte[] optionalEarlyData,
                                           boolean allowEarlyForward,
                                           Consumer<MultiplexStreamChannel> preConnectInit) {
        return openStreamChannel(metadata, optionalEarlyData, allowEarlyForward, preConnectInit, 0L);
    }

    public ChannelFuture openStreamChannel(byte[] metadata,
                                           byte[] optionalEarlyData,
                                           boolean allowEarlyForward,
                                           Consumer<MultiplexStreamChannel> preConnectInit,
                                           long openDeadlineNanos) {
        final int streamId = allocateClientStreamIdAtomic();
        final long openId = nextOpenId();
        final MultiplexStreamChannel ch = new MultiplexStreamChannel(this, streamId, openId,
                udpPrimaryChannel != null ? udpPrimaryChannel.localAddress() : null,
                config != null ? config.tcpServerEndpoint : null);
        final ChannelPromise promise = new DefaultChannelPromise(ch, sessionLoop);
        promise.addListener((ChannelFutureListener) f -> {
            if (f.isCancelled()) {
                Runnable cancelTask = () -> cancelPendingClientStream(streamId, ch);
                if (sessionLoop.inEventLoop()) {
                    cancelTask.run();
                } else {
                    try {
                        sessionLoop.execute(cancelTask);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        });
        Runnable task = () -> {
            if (promise.isDone()) {
                return;
            }
            if (openDeadlineNanos != 0L && openDeadlineNanos - System.nanoTime() <= 0L) {
                promise.tryFailure(new java.util.concurrent.TimeoutException("Native v4 STREAM_OPEN deadline exceeded"));
                return;
            }
            if (closed || lifecycleState == LifecycleState.DRAINING
                    || (streams.size() + queuedClientStreams.size()) >= maxStreams
                    || streamId <= 0 || streamId >= STREAM_ID_LIMIT) {
                promise.tryFailure(new IOException("Multiplex session cannot accept stream id=" + streamId));
                return;
            }
            openStreamWithChannelOnLoop(streamId, openId, metadata, optionalEarlyData, allowEarlyForward,
                    preConnectInit, ch, promise, openDeadlineNanos);
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
        return promise;
    }

    private void cancelPendingClientStream(int streamId, MultiplexStreamChannel ch) {
        if (closed) {
            return;
        }
        queuedClientStreams.removeIf(ps -> ps.streamId == streamId);
        StreamEntry entry = streams.get(streamId);
        if (entry != null && !entry.openConfirmed) {
            streams.remove(streamId);
            entry.openPromise = null;
            entry.closeResources();
            if (ch.isOpen()) {
                ch.close();
            }
        }
        if (lifecycleState == LifecycleState.CONNECTING
                && streams.isEmpty() && queuedClientStreams.isEmpty()
                && flows.isEmpty() && queuedClientFlows.isEmpty()) {
            closeInternal();
        }
    }

    private void openStreamWithChannelOnLoop(int streamId, long openId, byte[] metadata,
                                             byte[] optionalEarlyData, boolean allowEarlyForward,
                                             Consumer<MultiplexStreamChannel> preConnectInit,
                                             MultiplexStreamChannel ch, ChannelPromise promise,
                                             long openDeadlineNanos) {
        lastActivityMillis = clockMillis.getAsLong();
        sessionLoop.register(ch);
        if (preConnectInit != null) {
            try {
                preConnectInit.accept(ch);
            } catch (Throwable err) {
                promise.tryFailure(err);
                ch.close();
                return;
            }
        }
        if (lifecycleState == LifecycleState.ACTIVE) {
            // Hot live-session OPEN: zero new handshake, zero RPC!
            int openFlags = allowEarlyForward ? NativeProtocol.OPEN_FLAG_ALLOW_EARLY_FORWARD : 0;
            byte[] early = clampEarlyBytes(optionalEarlyData);
            NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(streamId, openId, openFlags, metadata, early);
            StreamEntry entry = registerClientStreamEntry(ch, req, promise);
            entry.openDeadlineNanos = openDeadlineNanos;
            sendHotOpenRequest(req, false);
            long openNow = clockMillis.getAsLong();
            entry.openStartMillis = openNow;
            entry.openSentMillis = openNow;
            rescheduleTick();
            return;
        }
        // CONNECTING: if this is the very first stream, embed it into SESSION_OPEN (cold 1-RTT or warm 0-RTT);
        // any concurrent streams queue cleanly until SESSION_ACK completes (single-flight)!
        if (pendingInitialOpen == null && udpPrimaryChannel == null && !initialTcpDialing) {
            boolean useWarm = initialGrant != null && !initialGrant.isExpired(System.currentTimeMillis() / 1000L)
                    && initialGrant.allowsProfile(profile.adaptiveId)
                    && initialGrant.allowsCarrier(carrierMode);
            byte[] early = useWarm ? clampEarlyBytes(optionalEarlyData) : null;
            int openFlags = (useWarm && allowEarlyForward) ? NativeProtocol.OPEN_FLAG_ALLOW_EARLY_FORWARD : 0;
            NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(streamId, openId, openFlags, metadata, early);
            this.pendingInitialOpen = req;
            this.usedWarmZeroRtt = useWarm;
            if (openDeadlineNanos != 0L && (coldConnectDeadlineNanos == 0L || openDeadlineNanos - coldConnectDeadlineNanos < 0L)) {
                this.coldConnectDeadlineNanos = openDeadlineNanos;
            }
            StreamEntry entry = registerClientStreamEntry(ch, req, promise);
            entry.openDeadlineNanos = openDeadlineNanos;
            startClientConnectOnLoop();
        } else {
            queuedClientStreams.addLast(new PendingClientStreamOpen(
                    streamId, openId, metadata, optionalEarlyData, allowEarlyForward, null, ch, promise, openDeadlineNanos));
        }
    }

    /**
     * Opens an independent non-ARQ native UDP {@link DatagramFlowHandle} on this shared session.
     */
    public CompletableFuture<DatagramFlowHandle> openDatagramFlow(byte[] metadata,
                                                                  byte[] optionalEarlyDatagram,
                                                                  int ttlMillis,
                                                                  DatagramWireAdapter wireAdapter) {
        CompletableFuture<DatagramFlowHandle> future = new CompletableFuture<>();
        Runnable task = () -> {
            if (closed || lifecycleState == LifecycleState.DRAINING || !canAcceptMoreFlows()) {
                future.completeExceptionally(new ClosedChannelException());
                return;
            }
            lastActivityMillis = clockMillis.getAsLong();
            int flowId = allocateClientFlowId();
            long openId = nextOpenId();
            if (lifecycleState == LifecycleState.ACTIVE) {
                byte[] early = clampEarlyBytes(optionalEarlyDatagram);
                NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(
                        flowId, openId, NativeProtocol.OPEN_FLAG_DATAGRAM, metadata, early);
                DatagramFlowEntry entry = registerDatagramFlowEntry(req, ttlMillis, wireAdapter, future);
                sendHotOpenRequest(req, true);
                long openNow = clockMillis.getAsLong();
                entry.openStartMillis = openNow;
                entry.openSentMillis = openNow;
                rescheduleTick();
                return;
            }
            if (pendingInitialOpen == null && udpPrimaryChannel == null && !initialTcpDialing) {
                boolean useWarm = initialGrant != null && !initialGrant.isExpired(System.currentTimeMillis() / 1000L);
                byte[] early = useWarm ? clampEarlyBytes(optionalEarlyDatagram) : null;
                NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(
                        flowId, openId, NativeProtocol.OPEN_FLAG_DATAGRAM, metadata, early);
                this.pendingInitialOpen = req;
                this.usedWarmZeroRtt = useWarm;
                registerDatagramFlowEntry(req, ttlMillis, wireAdapter, future);
                startClientConnectOnLoop();
            } else {
                queuedClientFlows.addLast(new PendingClientFlowOpen(
                        flowId, openId, metadata, optionalEarlyDatagram, ttlMillis, wireAdapter, future));
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
        return future;
    }

    private final java.util.concurrent.atomic.AtomicInteger clientStreamIdGen = new java.util.concurrent.atomic.AtomicInteger(1);

    private int allocateClientStreamIdAtomic() {
        return clientStreamIdGen.getAndAdd(2);
    }

    private int allocateClientStreamId() {
        int id = clientStreamIdGen.getAndAdd(2);
        nextClientStreamId = Math.max(nextClientStreamId, id + 2);
        return id;
    }

    private int allocateClientFlowId() {
        int id = nextClientFlowId;
        nextClientFlowId += 2;
        return id;
    }

    private static long nextOpenId() {
        long id;
        do {
            id = SECURE_RANDOM.nextLong();
        } while (id == 0L);
        return id;
    }

    private byte[] clampEarlyBytes(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        int maxByMtu = Math.max(0, negotiatedMtu - 220);
        int maxByGrant = initialGrant != null ? initialGrant.maxEarlyBytes : NativeProtocol.MAX_EARLY_DATA_BYTES;
        int limit = Math.min(Math.min(maxByMtu, maxByGrant), NativeProtocol.MAX_EARLY_DATA_BYTES);
        if (limit <= 0 || raw.length > limit) {
            return null; // Never IP-fragment early data; excess flows over normal KCP after OPEN!
        }
        return raw;
    }

    // ---- Client Handshake (Cold 1-RTT & Warm 0-RTT) ----

    private void startClientConnectOnLoop() {
        if (closed) {
            return;
        }
        this.connectStartMillis = clockMillis.getAsLong();
        this.udpReadyForSend = false;
        this.udpAttemptInvalidated = false;
        if (config != null && config.udpCarrierDisabled) {
            health.markDeterministicLocalUdpFailure("udp-carrier-disabled");
            dialInitialTcpFallback();
            return;
        }
        if (controlPolicy != null) {
            long remMs = remainingColdConnectMillis();
            if (remMs <= 0L) {
                failAllPendingAndClose(new java.util.concurrent.TimeoutException("Native v4 connect deadline exceeded"));
                return;
            }
            long windowMs = controlPolicy.computeColdUdpWindowMillis(remMs);
            if (windowMs <= 0L) {
                dialInitialTcpFallback();
                return;
            }
            this.coldUdpWindowMillis = windowMs;
            this.coldUdpFallbackAtMillis = this.connectStartMillis + windowMs;
            // Arm the cold UDP window hard deadline before starting bind / outer carrier preparation.
            armOpenRetryTimer(windowMs);
        }
        InetSocketAddress target = udpPeerPrimary;
        if (target == null) {
            failAllPendingAndClose(new IllegalStateException("Missing UDP target endpoint"));
            return;
        }
        if (target.isUnresolved()) {
            Sockets.resolveUdpEndpointAsync(target, null).whenCompleteAsync((resolved, err) -> {
                if (closed || lifecycleState != LifecycleState.CONNECTING || initialTcpDialing || udpAttemptInvalidated) {
                    return;
                }
                if (err != null || resolved == null || resolved.isUnresolved()) {
                    dialInitialTcpFallback();
                    return;
                }
                this.udpPeerPrimary = resolved;
                bindClientUdpSocket(false);
            }, sessionLoop);
        } else {
            bindClientUdpSocket(false);
        }
    }

    private long remainingColdConnectMillis() {
        if (coldConnectDeadlineNanos != 0L) {
            long remNanos = coldConnectDeadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                return 0L;
            }
            return TimeUnit.NANOSECONDS.toMillis(remNanos);
        }
        long elapsed = Math.max(0L, clockMillis.getAsLong() - connectStartMillis);
        long budget = config != null ? config.connectTimeoutMillis : 5_000L;
        return Math.max(0L, budget - elapsed);
    }

    private void bindClientUdpSocket(boolean rebuilding) {
        if (closed) {
            return;
        }
        InetSocketAddress target = udpPeerPrimary;
        if (target == null || target.isUnresolved()) {
            if (rebuilding) {
                scheduleUdpRebuild();
            } else {
                dialInitialTcpFallback();
            }
            return;
        }
        InetSocketAddress bindAddr = (target.getAddress() != null && target.getAddress().isLoopbackAddress())
                ? new InetSocketAddress(target.getAddress(), 0)
                : new InetSocketAddress(0);
        int extraHeader = carrierAdapter != null ? carrierAdapter.outerUdpHeaderBytes(target) : 0;
        int outerMtu = negotiatedMtu + extraHeader;
        int recvBufSize = Math.max(2048, outerMtu + 128);
        Bootstrap b = Sockets.configureUdpRecvBatching(new Bootstrap()
                .group(sessionLoop)
                .channel(Sockets.udpChannelClass())
                .option(ChannelOption.SO_REUSEADDR, false)
                .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024), recvBufSize)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ClientUdpInboundHandler());
                    }
                });
        b.bind(bindAddr).addListener((ChannelFutureListener) f -> {
            if (closed || (!rebuilding && (lifecycleState != LifecycleState.CONNECTING || initialTcpDialing || udpAttemptInvalidated))) {
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
                return;
            }
            if (!f.isSuccess()) {
                if (rebuilding) {
                    scheduleUdpRebuild();
                } else {
                    dialInitialTcpFallback();
                }
                return;
            }
            final Channel boundCh = f.channel();
            if (carrierAdapter == null) {
                onClientUdpSocketReady(boundCh, null, rebuilding);
                return;
            }
            long carrierTimeoutMs = rebuilding
                    ? Math.max(1_000L, config != null ? config.connectTimeoutMillis : 3_000L)
                    : (controlPolicy != null
                    ? Math.max(1L, coldUdpFallbackAtMillis - clockMillis.getAsLong())
                    : Math.max(1_000L, config != null ? config.connectTimeoutMillis : 3_000L));
            final MultiplexCarrierAdapter.UdpCarrierHandle handle;
            try {
                handle = carrierAdapter.prepareUdp(boundCh, target, outerMtu, carrierTimeoutMs);
            } catch (Throwable err) {
                closeChannelQuietly(boundCh);
                if (rebuilding) {
                    scheduleUdpRebuild();
                } else {
                    dialInitialTcpFallback();
                }
                return;
            }
            if (rebuilding) {
                // Keep rebuild handle tracked only once ready or cancelled on close.
                handle.readyFuture().whenCompleteAsync((v, err) -> {
                    if (closed || err != null || !boundCh.isActive()) {
                        handle.close();
                        closeChannelQuietly(boundCh);
                        if (!closed && pathState == PathState.TCP_ACTIVE) {
                            scheduleUdpRebuild();
                        }
                        return;
                    }
                    onClientUdpSocketReady(boundCh, handle, true);
                }, sessionLoop);
                return;
            }
            this.udpPrimaryChannel = boundCh;
            this.activeUdpCarrierHandle = handle;
            handle.readyFuture().whenCompleteAsync((v, err) -> {
                if (closed || lifecycleState != LifecycleState.CONNECTING || initialTcpDialing || udpAttemptInvalidated || boundCh != this.udpPrimaryChannel) {
                    handle.close();
                    closeChannelQuietly(boundCh);
                    return;
                }
                if (err != null || !boundCh.isActive()) {
                    closeActiveUdpCarrier();
                    dialInitialTcpFallback();
                    return;
                }
                onClientUdpSocketReady(boundCh, handle, false);
            }, sessionLoop);
        });
    }

    private void onClientUdpSocketReady(Channel boundCh, MultiplexCarrierAdapter.UdpCarrierHandle handle, boolean rebuilding) {
        if (rebuilding) {
            if (closed || !boundCh.isActive()) {
                if (handle != null) {
                    handle.close();
                }
                closeChannelQuietly(boundCh);
                return;
            }
            closeActiveUdpCarrier();
            this.udpPrimaryChannel = boundCh;
            this.activeUdpCarrierHandle = handle;
            this.udpReadyForSend = true;
            this.udpRebuildBackoffMillis = 1_000L;
            if (pathState == PathState.TCP_ACTIVE) {
                // Preserve existing recovery probe backoff schedule (5s..30s) rather than skipping initial delay.
                rescheduleTick();
            }
            return;
        }
        this.udpPrimaryChannel = boundCh;
        this.activeUdpCarrierHandle = handle;
        this.udpReadyForSend = true;
        sendClientSessionOpenOverUdp();
        if (controlPolicy != null) {
            cancelOpenRetryTimer();
            long now = clockMillis.getAsLong();
            long halfAt = connectStartMillis + (coldUdpWindowMillis / 2L);
            if (coldUdpWindowMillis >= 2L && sessionOpenAttempts < 2 && now < halfAt) {
                armOpenRetryTimer(Math.max(1L, halfAt - now));
            } else {
                armOpenRetryTimer(Math.max(1L, coldUdpFallbackAtMillis - now));
            }
        } else {
            armOpenRetryTimer();
        }
    }

    private void closeActiveUdpCarrier() {
        udpReadyForSend = false;
        MultiplexCarrierAdapter.UdpCarrierHandle h = activeUdpCarrierHandle;
        activeUdpCarrierHandle = null;
        if (h != null) {
            h.close();
        }
        Channel old = udpPrimaryChannel;
        udpPrimaryChannel = null;
        closeChannelQuietly(old);
    }

    private void scheduleUdpRebuild() {
        if (closed || serverRole || config == null || config.udpCarrierDisabled || controlPolicy == null) {
            return;
        }
        if (udpRebuildTimer != null && !udpRebuildTimer.isDone()) {
            return;
        }
        long delay = udpRebuildBackoffMillis;
        udpRebuildBackoffMillis = Math.min(15_000L, udpRebuildBackoffMillis * 2L);
        udpRebuildTimer = sessionLoop.schedule(() -> {
            udpRebuildTimer = null;
            if (!closed && lifecycleState == LifecycleState.ACTIVE && udpPrimaryChannel == null) {
                bindClientUdpSocket(true);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void cancelUdpRebuildTimer() {
        ScheduledFuture<?> t = udpRebuildTimer;
        if (t != null) {
            udpRebuildTimer = null;
            t.cancel(false);
        }
    }

    /**
     * U00a: Client-side make-before-break UDP port hopping across {@code [hopPortFirst..hopPortLast]}.
     * Binds a fresh ephemeral UDP socket per hop to prevent Linux nftables conntrack DNAT tuple collisions,
     * retains the previous socket in RX-only grace so in-flight packets are never lost, and emits an
     * authenticated probe to trigger immediate server-side peer migration.
     */
    private void maybePerformUdpHop(long now) {
        if (udpPreviousChannel != null && udpPreviousChannelExpireMillis > 0L && now >= udpPreviousChannelExpireMillis) {
            closeChannelQuietly(udpPreviousChannel);
            udpPreviousChannel = null;
            udpPreviousChannelExpireMillis = 0L;
        }
        if (!isUdpHopEnabled() || hopSwitchInFlight || closed
                || lifecycleState != LifecycleState.ACTIVE || !pathState.isUdpDataPath()) {
            return;
        }
        if (streams.isEmpty() && flows.isEmpty() && !hasActiveTrafficOrUnacked(now)) {
            return;
        }
        if (lastHopSwitchMillis <= 0L) {
            lastHopSwitchMillis = now;
            return;
        }
        if ((now - lastHopSwitchMillis) < hopIntervalMillis) {
            return;
        }
        InetSocketAddress curTarget = udpPeerPrimary;
        if (curTarget == null || curTarget.isUnresolved() || curTarget.getAddress() == null) {
            return;
        }
        final int nextPort = selectNextHopPort();
        if (nextPort <= 0 || nextPort == currentHopPort) {
            lastHopSwitchMillis = now;
            return;
        }
        hopSwitchInFlight = true;
        InetAddress peerAddr = curTarget.getAddress();
        InetSocketAddress bindAddr = peerAddr.isLoopbackAddress()
                ? new InetSocketAddress(peerAddr, 0) : new InetSocketAddress(0);
        int recvBufSize = Math.max(2048, negotiatedMtu + 128);
        Bootstrap b = Sockets.configureUdpRecvBatching(new Bootstrap()
                .group(sessionLoop)
                .channel(Sockets.udpChannelClass())
                .option(ChannelOption.SO_REUSEADDR, false)
                .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024), recvBufSize)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ClientUdpInboundHandler());
                    }
                });
        b.bind(bindAddr).addListener((ChannelFutureListener) f -> {
            hopSwitchInFlight = false;
            if (closed || !f.isSuccess() || !pathState.isUdpDataPath()) {
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
                lastHopSwitchMillis = clockMillis.getAsLong();
                rescheduleTick();
                return;
            }
            udpPath.flushUdp();
            closeChannelQuietly(udpPreviousChannel);
            udpPreviousChannel = udpPrimaryChannel;
            long switchedAt = clockMillis.getAsLong();
            long grace = Math.max(2_000L, Math.min(8_000L, Math.max(200L, effectiveHopSrttMillis()) * 6L));
            udpPreviousChannelExpireMillis = switchedAt + grace;
            udpPrimaryChannel = f.channel();
            udpPeerPrimary = new InetSocketAddress(peerAddr, nextPort);
            currentHopPort = nextPort;
            lastHopSwitchMillis = switchedAt;
            hopSwitchCount++;
            int distinctCount;
            synchronized (observedHopPorts) {
                observedHopPorts.add(nextPort);
                distinctCount = observedHopPorts.size();
            }
            sendProbe(SECURE_RANDOM.nextLong());
            drainPacingAndNotify(switchedAt);
            rescheduleTick();
            log.info("Native v4 session {} UDP hop #{} -> port {} (range={}-{}, distinctPorts={})",
                    sessionId, hopSwitchCount, nextPort, hopPortFirst, hopPortLast, distinctCount);
        });
    }

    private int selectNextHopPort() {
        int first = hopPortFirst;
        int last = hopPortLast;
        if (first <= 0 || last <= first) {
            return currentHopPort;
        }
        int span = last - first + 1;
        if (span == 2) {
            return currentHopPort == first ? last : first;
        }
        int cur = currentHopPort;
        int picked = first + ThreadLocalRandom.current().nextInt(span);
        if (picked == cur) {
            picked = first + ((picked - first + 1 + ThreadLocalRandom.current().nextInt(span - 1)) % span);
        }
        return picked;
    }

    private long effectiveHopSrttMillis() {
        if (sharedCc != null && sharedCc.effectiveSrttMillis() > 0) {
            return sharedCc.effectiveSrttMillis();
        }
        long pr = health.lastProbeRttMillis();
        return pr > 0L ? pr : 200L;
    }

    private NativeProtocol.SessionOpen buildClientSessionOpen() {
        int flags = NativeProtocol.FLAG_MULTIPLEX;
        if (aead) {
            flags |= NativeProtocol.FLAG_AEAD;
        }
        if (compressionLevel > 0) {
            flags |= NativeProtocol.FLAG_COMPRESS;
        }
        byte[] ticket = usedWarmZeroRtt && initialGrant != null ? initialGrant.ticketBytes : null;
        return new NativeProtocol.SessionOpen(
                profile.adaptiveId, carrierMode, flags, compressionLevel, negotiatedMtu,
                maxStreams, maxFlows, sessionId, 1, clientNonce, peerId, ticket, pendingInitialOpen);
    }

    private long openRetryDelayMillis(int retryIndex) {
        if (controlPolicy != null) {
            long base = controlPolicy.hotOpenRetryInitialMillis;
            int shift = Math.min(3, Math.max(0, retryIndex));
            return Math.min(1_000L, base << shift);
        }
        int idx = Math.min(Math.max(0, retryIndex), OPEN_RETRY_SCHEDULE_MILLIS.length - 1);
        return OPEN_RETRY_SCHEDULE_MILLIS[idx];
    }

    private void sendClientSessionOpenOverUdp() {
        Channel ch = udpPrimaryChannel;
        InetSocketAddress dst = udpPeerPrimary;
        if (closed || lifecycleState != LifecycleState.CONNECTING || udpAttemptInvalidated
                || !udpReadyForSend || ch == null || !ch.isActive() || dst == null) {
            return;
        }
        sessionOpenAttempts++;
        byte[] earlySecret = usedWarmZeroRtt && initialGrant != null ? initialGrant.effectiveEarlySecret() : null;
        ByteBuf wire = NativeProtocol.encodeSessionOpen(ch.alloc(), buildClientSessionOpen(), authSecret, earlySecret);
        ch.writeAndFlush(new DatagramPacket(wire, dst));
    }

    private void armOpenRetryTimer() {
        armOpenRetryTimer(openRetryDelayMillis(sessionOpenAttempts - 1));
    }

    private void armOpenRetryTimer(long delayMs) {
        if (openRetryTimer != null || closed || lifecycleState != LifecycleState.CONNECTING) {
            return;
        }
        openRetryTimer = sessionLoop.schedule(this::onOpenRetryTick, Math.max(1L, delayMs), TimeUnit.MILLISECONDS);
    }

    private void onOpenRetryTick() {
        openRetryTimer = null;
        if (closed || lifecycleState != LifecycleState.CONNECTING) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (controlPolicy != null) {
            if (now >= coldUdpFallbackAtMillis) {
                if (remainingColdConnectMillis() <= 0L) {
                    closeActiveUdpCarrier();
                    failAllPendingAndClose(new java.util.concurrent.TimeoutException("Native v4 connect deadline exceeded"));
                    return;
                }
                dialInitialTcpFallback();
                return;
            }
            if (udpReadyForSend && sessionOpenAttempts < 2 && coldUdpWindowMillis >= 2L
                    && now >= connectStartMillis + (coldUdpWindowMillis / 2L)) {
                sendClientSessionOpenOverUdp();
            }
            armOpenRetryTimer(Math.max(1L, coldUdpFallbackAtMillis - now));
            return;
        }
        long deadTimeout = configuredDeadTimeoutMillis();
        if (!initialTcpDialing && (now - connectStartMillis) >= deadTimeout) {
            dialInitialTcpFallback();
            return;
        }
        sendClientSessionOpenOverUdp();
        armOpenRetryTimer();
    }

    private void cancelOpenRetryTimer() {
        ScheduledFuture<?> t = openRetryTimer;
        if (t != null) {
            openRetryTimer = null;
            t.cancel(false);
        }
    }

    private void dialInitialTcpFallback() {
        if (closed || lifecycleState != LifecycleState.CONNECTING || initialTcpDialing) {
            return;
        }
        if (controlPolicy != null && remainingColdConnectMillis() <= 0L) {
            closeActiveUdpCarrier();
            failAllPendingAndClose(new java.util.concurrent.TimeoutException("Native v4 connect deadline exceeded"));
            return;
        }
        initialTcpDialing = true;
        cancelOpenRetryTimer();
        if (DiagnosticMetrics.isEnabled()) {
            String reasonTag = (config != null && config.udpCarrierDisabled) ? "carrier_unavailable" : "cold_udp_window";
            DiagnosticMetrics.record("rx.core.path.switch.count", 1D,
                    "reason=" + reasonTag + ",role=" + MultiplexSessionPool.roleMetricTag(config == null ? null : config.roleTag));
        }
        // Cancel any in-flight UDP carrier preparation / drop late UDP ACKs for control sessions.
        if (controlPolicy != null) {
            udpAttemptInvalidated = true;
            closeActiveUdpCarrier();
            // Avoid server duplicate SESSION_OPEN rejection when a prior UDP OPEN reached the server but ACK was lost.
            if (sessionOpenAttempts > 0) {
                this.sessionId = nextNonZeroSessionId();
                byte[] freshNonce = new byte[NativeProtocol.CLIENT_NONCE_BYTES];
                SECURE_RANDOM.nextBytes(freshNonce);
                this.clientNonce = freshNonce;
                if (pendingInitialOpen != null) {
                    long freshOpenId = nextOpenId();
                    NativeProtocol.OpenRequest oldReq = pendingInitialOpen;
                    NativeProtocol.OpenRequest freshReq = new NativeProtocol.OpenRequest(
                            oldReq.targetId, freshOpenId, oldReq.openFlags, oldReq.metadata, oldReq.earlyData);
                    this.pendingInitialOpen = freshReq;
                    StreamEntry se = streams.get(oldReq.targetId);
                    if (se != null && !se.openConfirmed) {
                        se.openId = freshOpenId;
                        se.openRequest = freshReq;
                        se.channel.updateOpenId(freshOpenId);
                    }
                }
            }
        }
        dialRawTcpChannel(ch -> {
            if (closed || lifecycleState != LifecycleState.CONNECTING) {
                ch.close();
                return;
            }
            this.pendingInitialTcpChannel = ch;
            installFallbackTcpHandlers(ch, this);
            byte[] earlySecret = usedWarmZeroRtt && initialGrant != null ? initialGrant.effectiveEarlySecret() : null;
            ByteBuf wire = NativeProtocol.encodeSessionOpen(ch.alloc(), buildClientSessionOpen(), authSecret, earlySecret);
            ch.writeAndFlush(wire).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        }, err -> {
            initialTcpDialing = false;
            if (lifecycleState == LifecycleState.CONNECTING) {
                failAllPendingAndClose(err);
            }
        });
    }

    private void completeClientSessionAck(NativeProtocol.SessionAck ack, boolean viaInitialTcp) {
        if (closed || lifecycleState != LifecycleState.CONNECTING) {
            return;
        }
        // Strict T03 validation on SessionAck
        if (ack.sessionId != sessionId || ack.epoch != 1
                || ack.profileId != profile.adaptiveId || ack.carrierMode != carrierMode
                || ((ack.sessionFlags & NativeProtocol.FLAG_AEAD) != 0) != aead
                || ack.compressionLevel > compressionLevel
                || ack.negotiatedMtu < UdpFirstProtocol.MIN_UDP_MTU
                || ack.negotiatedMtu > negotiatedMtu) {
            if (viaInitialTcp) {
                failAllPendingAndClose(new IOException("Policy-rejected Native v4 SESSION_ACK"));
            }
            return;
        }
        cancelOpenRetryTimer();
        if (!viaInitialTcp) {
            Channel losing = pendingInitialTcpChannel;
            pendingInitialTcpChannel = null;
            if (losing != null && losing.isOpen()) {
                losing.close();
            }
        }
        // The first OPEN already owns codecs sized for the requested MTU. Shrink them before
        // completing its promise, which can synchronously write the first full-sized segment.
        if (negotiatedMtu != ack.negotiatedMtu) {
            negotiatedMtu = ack.negotiatedMtu;
            for (StreamEntry stream : streams.values()) {
                stream.kcpEngine.updateMtu(configureFecPayloadLimit(stream.streamFec, false));
            }
            for (DatagramFlowEntry flow : flows.values()) {
                flow.maxUdpPayload = configureFecPayloadLimit(flow.datagramFec, true);
            }
        }
        this.maxStreams = Math.min(maxStreams, ack.maxStreams);
        this.maxFlows = Math.min(maxFlows, ack.maxFlows);
        this.serverNonce = Arrays.copyOf(ack.serverNonce, ack.serverNonce.length);

        if (!config.fixedUdpTarget && udpPeerPrimary != null && !udpPeerPrimary.isUnresolved() && ack.serverUdpPort > 0) {
            if (carrierMode == UdpCarrierMode.UDP_HOP) {
                if (ack.serverUdpAliasPort > ack.serverUdpPort) {
                    if (hopPortFirst <= 0 || hopPortLast <= hopPortFirst
                            || ack.serverUdpPort != hopPortFirst || ack.serverUdpAliasPort > hopPortLast) {
                        hopPortFirst = ack.serverUdpPort;
                        hopPortLast = ack.serverUdpAliasPort;
                    }
                }
                int curPort = udpPeerPrimary.getPort();
                if (hopPortFirst > 0 && hopPortLast > hopPortFirst
                        && curPort >= hopPortFirst && curPort <= hopPortLast) {
                    this.currentHopPort = curPort;
                } else {
                    this.udpPeerPrimary = new InetSocketAddress(udpPeerPrimary.getAddress(), ack.serverUdpPort);
                    this.currentHopPort = ack.serverUdpPort;
                }
                synchronized (observedHopPorts) {
                    observedHopPorts.add(this.currentHopPort);
                }
            } else {
                this.udpPeerPrimary = new InetSocketAddress(udpPeerPrimary.getAddress(), ack.serverUdpPort);
            }
        }

        this.packetAuth = NativeProtocol.SessionPacketAuth.derive(
                authSecret, sessionId, ack.profileId, ack.carrierMode, aead, false, clientNonce, serverNonce);
        this.lifecycleState = LifecycleState.ACTIVE;
        this.clientConfirmed = true;
        this.pathState = viaInitialTcp ? PathState.TCP_ACTIVE : PathState.UDP_ACTIVE;
        long now = clockMillis.getAsLong();
        this.lastActivityMillis = now;
        if (isUdpHopEnabled()) {
            this.lastHopSwitchMillis = now;
        }
        if (viaInitialTcp) {
            health.enterTcpActive(now);
            if (controlPolicy != null && config != null && !config.udpCarrierDisabled) {
                scheduleUdpRebuild();
            }
        } else {
            health.onAuthenticatedUdpRx(now);
        }
        startTickTimer();

        // Handle warm 0-RTT rejection with explicit NOT_EXECUTED: safely resubmit initial OPEN on live session!
        if (ack.earlyDecision == NativeProtocol.EARLY_REJECTED_NOT_EXECUTED) {
            this.warmRejectedNotExecuted = true;
            if (onGrantRejectedCallback != null) {
                onGrantRejectedCallback.run();
            }
            if (pendingInitialOpen != null) {
                NativeProtocol.OpenRequest resub = new NativeProtocol.OpenRequest(
                        pendingInitialOpen.targetId, pendingInitialOpen.openId,
                        pendingInitialOpen.openFlags & ~NativeProtocol.OPEN_FLAG_HAS_EARLY_DATA,
                        pendingInitialOpen.metadata, null);
                if (resub.isDatagram()) {
                    DatagramFlowEntry fe = flows.get(resub.targetId);
                    if (fe != null && !fe.closed && !fe.openConfirmed) {
                        fe.openRequest = resub;
                        fe.openSentMillis = now;
                        fe.openRetries = 0;
                    }
                } else {
                    StreamEntry se = streams.get(resub.targetId);
                    if (se != null && !se.closed && !se.openConfirmed) {
                        se.openRequest = resub;
                        se.openStartMillis = now;
                        se.openSentMillis = now;
                        se.openRetries = 0;
                    }
                }
                sendHotOpenRequest(resub, resub.isDatagram());
            }
        } else if (ack.initialOpenResult != null) {
            handleOpenResultOnLoop(ack.initialOpenResult);
        } else {
            if (!viaInitialTcp) {
                // Send 1 lightweight authenticated probe so server confirms address validation & releases any buffered early data!
                sendProbe(health.recordOutstandingProbe(now));
            }
            // S01: Arm idempotent hot-OPEN retry on pendingInitialOpen in case server's initial PKT_OPEN_RESULT
            // was lost on UDP or arrived before SESSION_ACK (before packetAuth was derived)!
            if (pendingInitialOpen != null) {
                if (pendingInitialOpen.isDatagram()) {
                    DatagramFlowEntry fe = flows.get(pendingInitialOpen.targetId);
                    if (fe != null && !fe.closed && !fe.openConfirmed && fe.openSentMillis == 0L) {
                        fe.openStartMillis = now;
                        fe.openSentMillis = now;
                    }
                } else {
                    StreamEntry se = streams.get(pendingInitialOpen.targetId);
                    if (se != null && !se.closed && !se.openConfirmed && se.openSentMillis == 0L) {
                        se.openStartMillis = now;
                        se.openSentMillis = now;
                    }
                }
            }
        }

        // Flush any sibling streams/flows that queued during single-flight connect!
        drainQueuedClientOpens();
        rescheduleTick();
    }

    private void drainQueuedClientOpens() {
        PendingClientStreamOpen ps;
        while ((ps = queuedClientStreams.pollFirst()) != null) {
            if (closed || lifecycleState != LifecycleState.ACTIVE) {
                ps.promise.tryFailure(new ClosedChannelException());
                ps.channel.close();
                continue;
            }
            if (ps.openDeadlineNanos != 0L && ps.openDeadlineNanos - System.nanoTime() <= 0L) {
                ps.promise.tryFailure(new java.util.concurrent.TimeoutException("Queued Native v4 STREAM_OPEN deadline exceeded"));
                ps.channel.close();
                continue;
            }
            int flags = ps.allowEarlyForward ? NativeProtocol.OPEN_FLAG_ALLOW_EARLY_FORWARD : 0;
            NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(
                    ps.streamId, ps.openId, flags, ps.metadata, clampEarlyBytes(ps.earlyData));
            StreamEntry entry = registerClientStreamEntry(ps.channel, req, ps.promise);
            entry.openDeadlineNanos = ps.openDeadlineNanos;
            sendHotOpenRequest(req, false);
            long openNow = clockMillis.getAsLong();
            entry.openStartMillis = openNow;
            entry.openSentMillis = openNow;
        }
        PendingClientFlowOpen pf;
        while ((pf = queuedClientFlows.pollFirst()) != null) {
            if (closed || lifecycleState != LifecycleState.ACTIVE) {
                pf.future.completeExceptionally(new ClosedChannelException());
                continue;
            }
            NativeProtocol.OpenRequest req = new NativeProtocol.OpenRequest(
                    pf.flowId, pf.openId, NativeProtocol.OPEN_FLAG_DATAGRAM, pf.metadata, clampEarlyBytes(pf.earlyDatagram));
            DatagramFlowEntry entry = registerDatagramFlowEntry(req, pf.ttlMillis, pf.wireAdapter, pf.future);
            sendHotOpenRequest(req, true);
            long openNow = clockMillis.getAsLong();
            entry.openStartMillis = openNow;
            entry.openSentMillis = openNow;
        }
    }

    // ---- Server-side SESSION_OPEN & OPEN Processing ----

    public ByteBuf buildServerSessionAck(ByteBufAllocator alloc, int earlyDecision, NativeProtocol.OpenResult initialResult) {
        int flags = NativeProtocol.FLAG_MULTIPLEX;
        if (aead) {
            flags |= NativeProtocol.FLAG_AEAD;
        }
        if (compressionLevel > 0) {
            flags |= NativeProtocol.FLAG_COMPRESS;
        }
        NativeProtocol.SessionAck ack = new NativeProtocol.SessionAck(
                profile.adaptiveId, carrierMode, flags, compressionLevel, negotiatedMtu,
                maxStreams, maxFlows, serverPrimaryUdpPort, serverAliasUdpPort,
                sessionId, 1, earlyDecision, serverNonce, initialResult);
        return NativeProtocol.encodeSessionAck(alloc, ack, clientNonce, authSecret);
    }

    public boolean tryConsumeAntiAmp(int rxBytes, int txBytes) {
        antiAmp.recordReceived(rxBytes);
        return antiAmp.tryConsumeSend(txBytes);
    }

    /**
     * Processes an embedded initial {@code OpenRequest} from {@code SESSION_OPEN} on {@code sessionLoop},
     * enforcing atomic {@link OpenClaimTable} dedup and default safe early-data buffering.
     */
    public void processServerInitialOpen(NativeProtocol.OpenRequest req, boolean warmDecrypted) {
        if (req == null || closed) {
            return;
        }
        Runnable task = () -> {
            this.initialOpenId = req.openId;
            handleServerOpenRequestOnLoop(req, warmDecrypted);
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    /**
     * S01: Executes an embedded initial {@code OpenRequest} synchronously on {@code sessionLoop} while
     * suppressing a premature out-of-order {@code PKT_OPEN_RESULT} before {@code SESSION_ACK}.
     * Must be paired with {@link #finishInitialOpenSyncWindow()}.
     */
    public void processServerInitialOpenSyncWindow(NativeProtocol.OpenRequest req, boolean warmDecrypted) {
        if (req == null || closed) {
            return;
        }
        this.initialOpenId = req.openId;
        this.deferDirectInitialOpenResult = true;
        handleServerOpenRequestOnLoop(req, warmDecrypted);
    }

    public NativeProtocol.OpenResult finishInitialOpenSyncWindow() {
        this.deferDirectInitialOpenResult = false;
        return this.cachedInitialOpenResult;
    }

    private void emitServerOpenResult(NativeProtocol.OpenResult res) {
        if (res == null) {
            return;
        }
        if (res.openId != 0L && res.openId == initialOpenId) {
            this.cachedInitialOpenResult = res;
            if (deferDirectInitialOpenResult) {
                return;
            }
        }
        sendOpenResultControl(res);
    }

    private void handleServerOpenRequestOnLoop(NativeProtocol.OpenRequest req, boolean fromWarmEarly) {
        if (closed || serverOpenHandler == null) {
            return;
        }
        lastActivityMillis = clockMillis.getAsLong();
        long now = lastActivityMillis;
        boolean isDg = req.isDatagram();

        // Atomic OpenClaimTable check BEFORE triggering any outbound side effects (N4)!
        OpenClaimTable.ClaimRecord claim = null;
        if (claimTable != null) {
            OpenClaimTable.ClaimKey key = new OpenClaimTable.ClaimKey(
                    serverInstanceId, serverGeneration, peerId, sessionId, req.openId);
            OpenClaimTable.ClaimAttempt attempt = claimTable.tryClaim(
                    key, req.targetId, isDg, req.computeRequestDigest(), now, now + OpenClaimTable.DEFAULT_TOMBSTONE_TTL_MILLIS);
            if (attempt.outcome == OpenClaimTable.Outcome.DUPLICATE_IDENTICAL) {
                if (attempt.record != null && attempt.record.state() != OpenClaimTable.State.CLAIMED
                        && attempt.record.state() != OpenClaimTable.State.CONNECTING) {
                    emitServerOpenResult(attempt.record.toOpenResult());
                }
                return;
            }
            if (attempt.outcome == OpenClaimTable.Outcome.CONFLICT_DIGEST_MISMATCH) {
                emitServerOpenResult(new NativeProtocol.OpenResult(
                        req.targetId, req.openId, isDg, NativeProtocol.OPEN_STATUS_CONFLICT,
                        NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            if (attempt.outcome == OpenClaimTable.Outcome.CAPACITY_FULL) {
                emitServerOpenResult(new NativeProtocol.OpenResult(
                        req.targetId, req.openId, isDg, NativeProtocol.OPEN_STATUS_CAPACITY_EXCEEDED,
                        NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            claim = attempt.record;
        }

        if (lifecycleState == LifecycleState.DRAINING) {
            if (claim != null) {
                claim.transition(OpenClaimTable.State.REJECTED, NativeProtocol.OPEN_STATUS_NOT_EXECUTED,
                        NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
            }
            emitServerOpenResult(new NativeProtocol.OpenResult(
                    req.targetId, req.openId, isDg, NativeProtocol.OPEN_STATUS_NOT_EXECUTED,
                    NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
            return;
        }

        if (isDg) {
            if (flows.size() >= maxFlows || flows.containsKey(req.targetId)) {
                if (claim != null) {
                    claim.transition(OpenClaimTable.State.REJECTED, NativeProtocol.OPEN_STATUS_CAPACITY_EXCEEDED,
                            NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
                }
                emitServerOpenResult(new NativeProtocol.OpenResult(
                        req.targetId, req.openId, true, NativeProtocol.OPEN_STATUS_CAPACITY_EXCEEDED,
                        NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
                return;
            }
            if (claim != null) {
                claim.transition(OpenClaimTable.State.CONNECTING, NativeProtocol.OPEN_STATUS_UNKNOWN,
                        NativeProtocol.EARLY_NONE, 0L);
            }
            int ttl = defaultDatagramTtlMillis(profile);
            DatagramFlowEntry entry = new DatagramFlowEntry(req.targetId, req.openId, req, ttl, null, ByteBufAllocator.DEFAULT);
            flows.put(req.targetId, entry);
            lastAcceptedFlowId = Math.max(lastAcceptedFlowId, req.targetId);
            totalFlowsOpened++;
            final OpenClaimTable.ClaimRecord finalClaim = claim;
            serverOpenHandler.onOpenDatagramFlow(this, entry.handle, req, finalClaim, result -> {
                Runnable complete = () -> {
                    if (result.status == NativeProtocol.OPEN_STATUS_OK) {
                        entry.openConfirmed = true;
                        int earlyStatus = result.earlyStatus;
                        long committedEarly = result.committedEarlyOffset;
                        if (req.earlyData.length > 0) {
                            if (fromWarmEarly && !clientConfirmed && !req.allowEarlyForward()) {
                                if (sessionBudgetSlice.tryReserve(req.earlyData.length)) {
                                    entry.bufferedEarlyDatagram = Arrays.copyOf(req.earlyData, req.earlyData.length);
                                    entry.bufferedEarlyReservedBytes = req.earlyData.length;
                                    earlyBytesBuffered += req.earlyData.length;
                                    earlyStatus = NativeProtocol.EARLY_ACCEPTED_BUFFERED;
                                    committedEarly = req.earlyData.length;
                                } else {
                                    earlyStatus = NativeProtocol.EARLY_REJECTED_NOT_EXECUTED;
                                    committedEarly = 0L;
                                }
                            } else {
                                ByteBuf earlyBuf = ByteBufAllocator.DEFAULT.ioBuffer(req.earlyData.length);
                                earlyBuf.writeBytes(req.earlyData);
                                earlyBytesForwarded += req.earlyData.length;
                                entry.handle.deliverInbound(earlyBuf);
                                earlyStatus = NativeProtocol.EARLY_ACCEPTED_FORWARDED;
                                committedEarly = req.earlyData.length;
                            }
                        }
                        NativeProtocol.OpenResult finalRes = new NativeProtocol.OpenResult(
                                result.targetId, result.openId, true, NativeProtocol.OPEN_STATUS_OK,
                                earlyStatus, committedEarly);
                        if (finalClaim != null) {
                            finalClaim.transition(OpenClaimTable.State.ACCEPTED, finalRes.status,
                                    finalRes.earlyStatus, finalRes.committedEarlyOffset);
                        }
                        emitServerOpenResult(finalRes);
                    } else {
                        flows.remove(req.targetId);
                        entry.closeResources();
                        if (finalClaim != null) {
                            finalClaim.transition(OpenClaimTable.State.REJECTED, result.status,
                                    result.earlyStatus, 0L);
                        }
                        emitServerOpenResult(result);
                    }
                };
                if (sessionLoop.inEventLoop()) {
                    complete.run();
                } else {
                    sessionLoop.execute(complete);
                }
            });
            return;
        }

        // Reliable stream OPEN
        if (streams.size() >= maxStreams || streams.containsKey(req.targetId)) {
            if (claim != null) {
                claim.transition(OpenClaimTable.State.REJECTED, NativeProtocol.OPEN_STATUS_CAPACITY_EXCEEDED,
                        NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
            }
            emitServerOpenResult(new NativeProtocol.OpenResult(
                    req.targetId, req.openId, false, NativeProtocol.OPEN_STATUS_CAPACITY_EXCEEDED,
                    NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L));
            return;
        }
        if (claim != null) {
            claim.transition(OpenClaimTable.State.CONNECTING, NativeProtocol.OPEN_STATUS_UNKNOWN,
                    NativeProtocol.EARLY_NONE, 0L);
        }

        MultiplexStreamChannel ch = new MultiplexStreamChannel(this, req.targetId,
                serverUdpReturnChannel != null ? serverUdpReturnChannel.localAddress() : null,
                udpPeerPrimary);
        sessionLoop.register(ch);
        StreamEntry entry = registerServerStreamEntry(ch, req);
        lastAcceptedStreamId = Math.max(lastAcceptedStreamId, req.targetId);

        // N4: Buffer early data safely until clientConfirmed unless explicitly authorized for early forward.
        int earlyStatus = NativeProtocol.EARLY_NONE;
        long committedEarly = 0L;
        if (req.earlyData.length > 0) {
            if (fromWarmEarly && !clientConfirmed && !req.allowEarlyForward()) {
                if (entry.kcpEngine.memorySlice().tryReserve(req.earlyData.length)) {
                    entry.bufferedEarlyData = Arrays.copyOf(req.earlyData, req.earlyData.length);
                    entry.bufferedEarlyReservedBytes = req.earlyData.length;
                    earlyStatus = NativeProtocol.EARLY_ACCEPTED_BUFFERED;
                    committedEarly = req.earlyData.length;
                    earlyBytesBuffered += req.earlyData.length;
                } else {
                    earlyStatus = NativeProtocol.EARLY_REJECTED_NOT_EXECUTED;
                }
            } else {
                entry.bufferedEarlyData = Arrays.copyOf(req.earlyData, req.earlyData.length);
                earlyStatus = NativeProtocol.EARLY_ACCEPTED_FORWARDED;
                committedEarly = req.earlyData.length;
            }
        }

        final OpenClaimTable.ClaimRecord finalClaim = claim;
        final int computedEarlyStatus = earlyStatus;
        final long computedEarlyOffset = committedEarly;
        serverOpenHandler.onOpenStream(this, ch, req, finalClaim, result -> {
            Runnable complete = () -> {
                if (closed || entry.closed) {
                    return;
                }
                if (result.status == NativeProtocol.OPEN_STATUS_OK) {
                    entry.openConfirmed = true;
                    installStreamCompressionIfNeeded(ch, true);
                    ch.markActive();
                    if (finalClaim != null) {
                        finalClaim.transition(OpenClaimTable.State.ACCEPTED, NativeProtocol.OPEN_STATUS_OK,
                                computedEarlyStatus, computedEarlyOffset);
                    }
                    emitServerOpenResult(new NativeProtocol.OpenResult(
                            req.targetId, req.openId, false, NativeProtocol.OPEN_STATUS_OK,
                            computedEarlyStatus, computedEarlyOffset));
                    // Deliver early data once confirmed (or immediately if already confirmed / forwarded)!
                    if (entry.bufferedEarlyData != null && (clientConfirmed || req.allowEarlyForward())) {
                        deliverBufferedEarlyData(entry);
                    }
                } else {
                    streams.remove(req.targetId);
                    entry.closeResources();
                    if (ch.isOpen()) {
                        ch.close();
                    }
                    if (finalClaim != null) {
                        finalClaim.transition(OpenClaimTable.State.REJECTED, result.status,
                                NativeProtocol.EARLY_REJECTED_NOT_EXECUTED, 0L);
                    }
                    emitServerOpenResult(result);
                }
            };
            if (sessionLoop.inEventLoop()) {
                complete.run();
            } else {
                sessionLoop.execute(complete);
            }
        });
    }

    private void deliverBufferedEarlyData(StreamEntry entry) {
        byte[] early = entry.bufferedEarlyData;
        if (early == null || entry.closed || !entry.openConfirmed) {
            return;
        }
        entry.releaseBufferedEarly();
        ByteBuf buf = entry.channel.alloc().ioBuffer(early.length);
        buf.writeBytes(early);
        earlyBytesForwarded += early.length;
        entry.channel.deliverInbound(buf);
    }

    private void deliverBufferedEarlyDatagram(DatagramFlowEntry flow) {
        byte[] early = flow.bufferedEarlyDatagram;
        if (early == null || flow.closed || !flow.openConfirmed) {
            return;
        }
        flow.releaseBufferedEarly();
        ByteBuf buf = ByteBufAllocator.DEFAULT.ioBuffer(early.length);
        buf.writeBytes(early);
        earlyBytesForwarded += early.length;
        flow.handle.deliverInbound(buf);
    }

    private KcpProfileParams streamKcpParams() {
        KcpProfileParams base = KcpProfileParams.forProfile(profile);
        if (profile != RssProfile.WEAK) {
            return base;
        }
        // P04: Align multiplexed weak stream initialInflight (256 KiB) and per-stream cap (4 MiB) with L1
        // KcpProfileParams.weak(); global RecoveryMemoryBudget (32 MiB) & coordinateBdpWindow pressure shrink
        // still enforce strict session/whole-machine memory bounds across concurrent streams.
        int cap = 4 * 1024 * 1024;
        return new KcpProfileParams(
                base.name, base.nodelay, base.intervalMillis, base.fastResend, base.minRtoMillis,
                base.ackCoalesceMillis, base.immediateAckOnFirstOrGap, base.immediateFlushOnWrite,
                Math.min(base.initialInflightBytes, 256 * 1024),
                Math.min(base.maxInflightBytes, cap),
                Math.min(base.maxResumeBufferBytes, cap),
                Math.max(base.sndWnd, 1024), base.rcvWnd, base.minSndWnd, base.maxSndWnd, base.minRcvWnd, base.maxRcvWnd,
                base.usePacingCc, base.bdpGain);
    }

    private StreamEntry registerClientStreamEntry(MultiplexStreamChannel ch,
                                                  NativeProtocol.OpenRequest req,
                                                  ChannelPromise promise) {
        KcpProfileParams kcpParams = streamKcpParams();
        StreamEntry entry = new StreamEntry(req.targetId, req.openId, req, ch, kcpParams, ch.alloc());
        entry.openPromise = promise;
        streams.put(req.targetId, entry);
        totalStreamsOpened++;
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.core.stream.active", (double) streams.size(),
                    "role=" + MultiplexSessionPool.roleMetricTag(config == null ? null : config.roleTag));
        }
        return entry;
    }

    private StreamEntry registerServerStreamEntry(MultiplexStreamChannel ch, NativeProtocol.OpenRequest req) {
        KcpProfileParams kcpParams = streamKcpParams();
        StreamEntry entry = new StreamEntry(req.targetId, req.openId, req, ch, kcpParams, ch.alloc());
        streams.put(req.targetId, entry);
        totalStreamsOpened++;
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.core.stream.active", (double) streams.size(), "role=server");
        }
        return entry;
    }

    private DatagramFlowEntry registerDatagramFlowEntry(NativeProtocol.OpenRequest req, int ttlMillis,
                                                        DatagramWireAdapter wireAdapter,
                                                        CompletableFuture<DatagramFlowHandle> future) {
        DatagramFlowEntry entry = new DatagramFlowEntry(req.targetId, req.openId, req, ttlMillis,
                wireAdapter, ByteBufAllocator.DEFAULT);
        entry.openFuture = future;
        flows.put(req.targetId, entry);
        totalFlowsOpened++;
        return entry;
    }

    private void installStreamCompressionIfNeeded(MultiplexStreamChannel ch, boolean head) {
        if (compressionLevel <= 0) {
            return;
        }
        int maxInflate = config != null ? config.maxBusinessInflateBytes
                : (socketSnapshot.maxBusinessInflateBytes > 0
                ? socketSnapshot.maxBusinessInflateBytes : SocksConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES);
        if (head) {
            TransportPipeline.installLogicalHeadCompression(ch.pipeline(), compressionLevel, maxInflate);
        } else {
            TransportPipeline.installStreamCompression(ch.pipeline(), null,
                    Sockets.ZIP_DECODER, Sockets.ZIP_ENCODER,
                    true, true, compressionLevel, maxInflate, false);
        }
    }

    private void handleOpenResultOnLoop(NativeProtocol.OpenResult res) {
        if (res == null || closed) {
            return;
        }
        if (res.datagram) {
            DatagramFlowEntry flow = flows.get(res.targetId);
            if (flow == null || flow.openId != res.openId || flow.openConfirmed) {
                return;
            }
            if (res.status == NativeProtocol.OPEN_STATUS_OK) {
                flow.openConfirmed = true;
                CompletableFuture<DatagramFlowHandle> opening = flow.openFuture;
                flow.openFuture = null;
                if (opening != null && !opening.complete(flow.handle)) {
                    // Cancellation won the race with OPEN_RESULT. No caller owns this flow or its peer socket.
                    flow.handle.close();
                }
            } else {
                flows.remove(res.targetId);
                flow.closeResources();
                if (flow.openFuture != null) {
                    flow.openFuture.completeExceptionally(new IOException("Native v4 DATAGRAM_OPEN failed status=" + res.status));
                    flow.openFuture = null;
                }
            }
            rescheduleTick();
            return;
        }
        StreamEntry entry = streams.get(res.targetId);
        if (entry == null || entry.openId != res.openId || entry.openConfirmed) {
            return;
        }
        if (res.status == NativeProtocol.OPEN_STATUS_OK) {
            entry.openConfirmed = true;
            installStreamCompressionIfNeeded(entry.channel, false);
            entry.channel.markActive();
            if (entry.openPromise != null) {
                entry.openPromise.trySuccess();
                entry.openPromise = null;
            }
        } else {
            streams.remove(res.targetId);
            entry.closeResources();
            if (entry.openPromise != null) {
                entry.openPromise.tryFailure(new IOException("Native v4 STREAM_OPEN failed status=" + res.status));
                entry.openPromise = null;
            }
            if (entry.channel.isOpen()) {
                entry.channel.close();
            }
        }
        rescheduleTick();
    }

    // ---- Stream Channel Bridge Methods (called on sessionLoop) ----

    RecoveryMemoryBudget.Slice streamMemorySlice(int streamId) {
        StreamEntry e = streams.get(streamId);
        return e == null ? null : e.kcpEngine.memorySlice();
    }

    void setStreamInboundPaused(int streamId, boolean paused) {
        StreamEntry e = streams.get(streamId);
        if (e == null || e.closed || e.inboundPaused == paused) {
            return;
        }
        e.inboundPaused = paused;
        e.kcpEngine.setInboundPaused(paused);
        if (pathState == PathState.TCP_ACTIVE && !paused && e.tcpStreamDecoder.hasBufferedData()) {
            e.tcpStreamDecoder.drainBuffered(e.tcpStreamListener, e.canDeliverTcpInbound);
            sendStreamTcpDeliveryAck(e, false);
        }
    }

    boolean isStreamWritable(int streamId) {
        StreamEntry e = streams.get(streamId);
        return e != null && isStreamWritableInternal(e);
    }

    private boolean isStreamWritableInternal(StreamEntry e) {
        if (closed || e.closed || pathState.isSwitching() || pathState == PathState.UDP_CONNECTING) {
            return false;
        }
        if (pathState.isUdpDataPath()) {
            return e.kcpEngine.isWritable() && !pacingScheduler.isBulkBackpressured();
        }
        return pathState == PathState.TCP_ACTIVE && tcpPath.isConnected() && tcpPath.isWritable()
                && e.kcpEngine.resumeBuffer().remainingCapacity() > (e.kcpEngine.resumeBuffer().maxBufferedBytes() / 4L);
    }

    int writeStream(int streamId, ByteBuf buf) {
        StreamEntry e = streams.get(streamId);
        if (closed || e == null || e.closed || buf == null || !buf.isReadable()) {
            return 0;
        }
        if (pathState.isSwitching() || pathState == PathState.UDP_CONNECTING) {
            return 0;
        }
        long now = clockMillis.getAsLong();
        lastActivityMillis = now;
        if (pathState.isUdpDataPath()) {
            health.updateActivity(now, true);
            beginEventBatch();
            try {
                int accepted = e.kcpEngine.write(buf);
                if (accepted > 0) {
                    batchNeedsReschedule = true;
                }
                return accepted;
            } finally {
                endEventBatch(now);
            }
        }
        if (pathState == PathState.TCP_ACTIVE) {
            return writeStreamOverTcp(e, buf);
        }
        return 0;
    }

    private int writeStreamOverTcp(StreamEntry e, ByteBuf src) {
        if (!tcpPath.isConnected() || !tcpPath.isWritable()) {
            return 0;
        }
        StreamResumeBuffer rb = e.kcpEngine.resumeBuffer();
        int totalAccepted = 0;
        while (src.isReadable() && tcpPath.isWritable()) {
            int rem = (int) Math.min(Integer.MAX_VALUE, rb.remainingCapacity());
            if (rem <= 0) {
                break;
            }
            int chunkLen = Math.min(src.readableBytes(), Math.min(rem, StreamFrameCodec.MAX_CHUNK_BYTES - 8));
            ByteBuf slice = src.readSlice(chunkLen);
            long offset = e.kcpEngine.appendResumeOnly(slice, false);
            if (offset < 0L) {
                src.readerIndex(src.readerIndex() - chunkLen);
                break;
            }
            sendStreamTcpChunk(e, offset, slice, slice.readerIndex(), chunkLen);
            totalAccepted += chunkLen;
        }
        return totalAccepted;
    }

    private void sendStreamTcpChunk(StreamEntry e, long offset, ByteBuf payload, int ridx, int len) {
        int hdr = e.tcpNeedExplicitOffset ? 11 : 3;
        ByteBuf frame = ByteBufAllocator.DEFAULT.ioBuffer(4 + hdr + len);
        try {
            frame.writeInt(e.streamId);
            if (e.tcpNeedExplicitOffset) {
                StreamFrameCodec.writeDataAt(frame, offset, payload, ridx, len);
                e.tcpNeedExplicitOffset = false;
            } else {
                StreamFrameCodec.writeDataCont(frame, payload, ridx, len);
            }
            sendTcpBusinessFrame(NativeProtocol.PKT_STREAM_TCP_DATA, frame);
        } finally {
            frame.release();
        }
    }

    private void sendStreamTcpDeliveryAck(StreamEntry e, boolean force) {
        if (closed || e.closed || pathState != PathState.TCP_ACTIVE || !tcpPath.isConnected()) {
            return;
        }
        long delivered = e.kcpEngine.resumeBuffer().rxDeliveredOffset();
        boolean finReady = e.kcpEngine.resumeBuffer().isRemoteFinDelivered();
        ByteBuf frame = ByteBufAllocator.DEFAULT.ioBuffer(4 + 10);
        try {
            frame.writeInt(e.streamId);
            StreamFrameCodec.writeDeliveryAck(frame, delivered, finReady);
            sendTcpBusinessFrame(NativeProtocol.PKT_STREAM_TCP_DATA, frame);
        } finally {
            frame.release();
        }
    }

    void flushStreamNow(int streamId) {
        StreamEntry e = streams.get(streamId);
        if (!closed && e != null && !e.closed && pathState.isUdpDataPath()) {
            long now = clockMillis.getAsLong();
            beginEventBatch();
            try {
                e.kcpEngine.tick(now);
                batchNeedsDrain = true;
                batchNeedsReschedule = true;
            } finally {
                endEventBatch(now);
            }
        }
    }

    long streamTxConfirmedOffset(int streamId) {
        StreamEntry e = streams.get(streamId);
        return (e == null || e.closed) ? 0L : e.kcpEngine.resumeBuffer().txConfirmedOffset();
    }

    void shutdownStreamOutput(int streamId) {
        StreamEntry e = streams.get(streamId);
        if (closed || e == null || e.closed) {
            return;
        }
        long now = clockMillis.getAsLong();
        lastActivityMillis = now;
        if (pathState.isUdpDataPath()) {
            health.updateActivity(now, true);
            e.kcpEngine.shutdownOutput();
            rescheduleTick();
        } else if (pathState == PathState.TCP_ACTIVE) {
            long finOffset = e.kcpEngine.resumeBuffer().markLocalFin();
            if (finOffset >= 0L) {
                ByteBuf frame = ByteBufAllocator.DEFAULT.ioBuffer(4 + 9);
                try {
                    frame.writeInt(e.streamId);
                    StreamFrameCodec.writeFin(frame, finOffset);
                    sendTcpBusinessFrame(NativeProtocol.PKT_STREAM_TCP_DATA, frame);
                } finally {
                    frame.release();
                }
            }
        } else {
            e.kcpEngine.resumeBuffer().markLocalFin();
        }
    }

    boolean hasStreamPendingOutbound(int streamId) {
        StreamEntry e = streams.get(streamId);
        if (e == null || e.closed) {
            return false;
        }
        StreamResumeBuffer rb = e.kcpEngine.resumeBuffer();
        return rb.hasUnconfirmedData()
                || (rb.isLocalFin() && !rb.isLocalFinConfirmed())
                || (pathState.isUdpDataPath() && e.kcpEngine.kcp().hasPendingWork());
    }

    boolean isStreamOutputDrained(int streamId) {
        return !hasStreamPendingOutbound(streamId);
    }

    void closeStreamFromChannel(int streamId) {
        StreamEntry e = streams.remove(streamId);
        if (e == null) {
            return;
        }
        if (DiagnosticMetrics.isEnabled()) {
            DiagnosticMetrics.record("rx.core.stream.active", (double) streams.size(),
                    "role=" + (serverRole ? "server" : MultiplexSessionPool.roleMetricTag(config == null ? null : config.roleTag)));
        }
        boolean sendReset = !closed && lifecycleState == LifecycleState.ACTIVE
                && (!e.kcpEngine.resumeBuffer().isLocalFinConfirmed() && !e.kcpEngine.resumeBuffer().isRemoteFinDelivered());
        if (sendReset) {
            ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(8);
            try {
                body.writeInt(streamId);
                body.writeInt(0);
                sendControlPacket(NativeProtocol.PKT_STREAM_RESET, activeEpoch, body, false);
            } finally {
                body.release();
            }
        }
        e.closeResources();
        if (streams.isEmpty() && flows.isEmpty()) {
            awaitingPeerActivity = false;
        }
        if (lifecycleState == LifecycleState.DRAINING && streams.isEmpty() && flows.isEmpty()) {
            closeInternal();
        } else {
            rescheduleTick();
        }
    }

    // ---- Native UDP DatagramFlow Send & Close ----

    boolean sendFlowDatagram(int flowId, ByteBuf payload, int ttlMillis) {
        if (closed || payload == null || !payload.isReadable() || payload.readableBytes() > 65507) {
            return false;
        }
        if (sessionLoop.inEventLoop()) {
            return sendFlowDatagramOnLoop(flowId, payload, ttlMillis);
        }
        ByteBuf copy = payload.retainedSlice();
        try {
            sessionLoop.execute(() -> {
                try {
                    sendFlowDatagramOnLoop(flowId, copy, ttlMillis);
                } finally {
                    copy.release();
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            copy.release();
            return false;
        }
    }

    private boolean sendFlowDatagramOnLoop(int flowId, ByteBuf payload, int ttlMillis) {
        DatagramFlowEntry flow = flows.get(flowId);
        if (closed || flow == null || flow.closed) {
            return false;
        }
        long now = clockMillis.getAsLong();
        lastActivityMillis = now;
        flow.lastActivityMillis = now;
        if (pathState.isUdpDataPath()) {
            lastDatagramTxMillis = now;
            health.updateActivity(now, true);
            int prevTtl = flow.activeTtlMillis;
            flow.activeTtlMillis = Math.max(20, ttlMillis);
            beginEventBatch();
            try {
                if (flow.wireAdapter != null) {
                    flow.wireAdapter.encodeForUdp(payload, flow.maxUdpPayload, unit -> {
                        try {
                            flow.datagramFec.encode(unit, false, flow.fecWireOut);
                        } finally {
                            unit.release();
                        }
                    });
                } else {
                    flow.datagramFec.encode(payload, false, flow.fecWireOut);
                }
                batchNeedsDrain = true;
                batchNeedsReschedule = true;
            } finally {
                flow.activeTtlMillis = prevTtl;
                endEventBatch(now);
            }
            return true;
        }
        if (pathState == PathState.TCP_ACTIVE && tcpPath.isConnected() && tcpPath.isWritable()) {
            if (flow.wireAdapter != null) {
                flow.wireAdapter.encodeForTcp(payload, MAX_TCP_FRAME - 64, unit -> {
                    try {
                        sendFlowTcpDatagramFrame(flowId, unit, ttlMillis);
                    } finally {
                        unit.release();
                    }
                });
                return true;
            }
            return sendFlowTcpDatagramFrame(flowId, payload, ttlMillis);
        }
        return false;
    }

    private boolean sendFlowTcpDatagramFrame(int flowId, ByteBuf payload, int ttlMillis) {
        int len = payload.readableBytes();
        if (len + 8 + NativeProtocol.ENVELOPE_OVERHEAD_BYTES > MAX_TCP_FRAME) {
            return false;
        }
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(8 + len);
        try {
            body.writeInt(flowId);
            body.writeShort(Math.min(65535, Math.max(20, ttlMillis)));
            body.writeShort(len);
            body.writeBytes(payload, payload.readerIndex(), len);
            return sendTcpBusinessFrame(NativeProtocol.PKT_DATAGRAM_TCP_DATA, body);
        } finally {
            body.release();
        }
    }

    void closeDatagramFlow(int flowId, int reasonCode, boolean notifyPeer) {
        Runnable task = () -> {
            DatagramFlowEntry flow = flows.remove(flowId);
            if (flow == null) {
                return;
            }
            flow.closeResources();
            if (notifyPeer && !closed && lifecycleState == LifecycleState.ACTIVE) {
                ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(8);
                try {
                    body.writeInt(flowId);
                    body.writeInt(reasonCode);
                    sendControlPacket(NativeProtocol.PKT_DATAGRAM_CLOSE, activeEpoch, body, false);
                } finally {
                    body.release();
                }
            }
            if (lifecycleState == LifecycleState.DRAINING && streams.isEmpty() && flows.isEmpty()) {
                closeInternal();
            } else {
                rescheduleTick();
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    // ---- Per-Stream / Per-Flow Wire Output Hooks ----

    private void onStreamKcpWireOutput(StreamEntry entry, ByteBuf kcpPacket) {
        try {
            if (closed || entry.closed || !pathState.isUdpDataPath()) {
                return;
            }
            if (isKcpControlOnly(kcpPacket)) {
                int savedIdx = kcpPacket.readerIndex();
                sendSealedUdpTagged(NativeProtocol.PKT_STREAM_KCP_CTRL, activeEpoch, entry.streamId, kcpPacket,
                        UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
                // R4.12 + Factor 4: On weak links with observed loss (forward FEC recovery or reverse-triggered
                // retransmits/duplicates), send 1 idempotent duplicate of tiny KCP control packets (<=512B) to cut
                // ACK loss p -> p^2; skip the extra copy when the link is clean (0% observed loss).
                if (shouldDuplicateWeakControl(entry) && kcpPacket.readableBytes() <= 512) {
                    kcpPacket.readerIndex(savedIdx);
                    sendSealedUdpTagged(NativeProtocol.PKT_STREAM_KCP_CTRL, activeEpoch, entry.streamId, kcpPacket,
                            UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
                }
            } else {
                // P03: Pure KCP retransmissions bypass RS parity (existing FLAG_BYPASS wire format);
                // first-transmitted and mixed packets retain adaptive RS protection.
                boolean bypassRetxFec = entry.kcpEngine.kcp().isLastOutputRetransmitOnly();
                entry.streamFec.encode(kcpPacket, bypassRetxFec, entry.fecWireOut);
            }
        } finally {
            kcpPacket.release();
        }
    }

    private boolean shouldDuplicateWeakControl(StreamEntry entry) {
        if (profile != RssProfile.WEAK || entry == null) {
            return false;
        }
        org.rx.net.transport.core.internal.vendor.kcp.KcpCore kcp = entry.kcpEngine.kcp();
        if (kcp.rxDupSegments() > 0 || kcp.txRetransmitSegments() > 0 || kcp.txFastRetransmitSegments() > 0) {
            return true;
        }
        FecStats fs = entry.streamFec.stats();
        return fs != null && (fs.recoveredPackets > 0 || fs.unrecoverableGroups > 0);
    }

    private void sendStreamFecPacket(StreamEntry entry, ByteBuf fecPayload) {
        try {
            if (closed || entry.closed || !pathState.isUdpDataPath()) {
                return;
            }
            boolean parity = entry.streamFec.isParityOrExtraCopy(fecPayload);
            int wireApprox = 4 + fecPayload.readableBytes() + NativeProtocol.ENVELOPE_OVERHEAD_BYTES;
            entry.tickEmittedBytes += wireApprox;
            sendSealedUdpTagged(NativeProtocol.PKT_STREAM_KCP_DATA, activeEpoch, entry.streamId, fecPayload,
                    UdpPacingScheduler.Lane.BULK,
                    parity ? UdpPacingScheduler.WireKind.PARITY_OR_COPY : UdpPacingScheduler.WireKind.BULK_DATA,
                    0, false);
        } finally {
            fecPayload.release();
        }
    }

    private void sendStreamFecCtrl(StreamEntry entry, ByteBuf ctrlPayload) {
        try {
            if (closed || entry.closed || !pathState.isUdpDataPath()) {
                return;
            }
            sendSealedUdpTagged(NativeProtocol.PKT_STREAM_FEC_CTRL, activeEpoch, entry.streamId, ctrlPayload,
                    UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
        } finally {
            ctrlPayload.release();
        }
    }

    private void deliverStreamKcpInput(StreamEntry entry, ByteBuf kcpBytes) {
        try {
            if (!closed && !entry.closed && pathState.isUdpDataPath()) {
                entry.kcpEngine.inputWire(kcpBytes);
                entry.channel.checkCloseDrain();
            }
        } finally {
            kcpBytes.release();
        }
    }

    private void sendFlowFecPacket(DatagramFlowEntry flow, ByteBuf fecPayload) {
        try {
            if (closed || flow.closed || !pathState.isUdpDataPath()) {
                return;
            }
            boolean parity = flow.datagramFec.isParityOrExtraCopy(fecPayload);
            boolean game = profile == RssProfile.GAME_FEC || profile == RssProfile.GAME_REPLICATION;
            UdpPacingScheduler.Lane lane = (!parity || game)
                    ? UdpPacingScheduler.Lane.INTERACTIVE : UdpPacingScheduler.Lane.BULK;
            UdpPacingScheduler.WireKind kind = parity
                    ? UdpPacingScheduler.WireKind.PARITY_OR_COPY : UdpPacingScheduler.WireKind.INTERACTIVE;
            sendSealedUdpTagged(NativeProtocol.PKT_DATAGRAM_DATA, activeEpoch, flow.flowId, fecPayload,
                    lane, kind, flow.activeTtlMillis, false);
        } finally {
            fecPayload.release();
        }
    }

    private void sendFlowFecCtrl(DatagramFlowEntry flow, ByteBuf ctrlPayload) {
        try {
            if (closed || flow.closed || !pathState.isUdpDataPath()) {
                return;
            }
            sendSealedUdpTagged(NativeProtocol.PKT_DATAGRAM_FEC_CTRL, activeEpoch, flow.flowId, ctrlPayload,
                    UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
        } finally {
            ctrlPayload.release();
        }
    }

    private void deliverFlowDatagram(DatagramFlowEntry flow, ByteBuf decodedUnit) {
        if (closed || flow.closed) {
            decodedUnit.release();
            return;
        }
        flow.lastActivityMillis = clockMillis.getAsLong();
        if (flow.wireAdapter != null) {
            try {
                flow.wireAdapter.decodeFromUdp(decodedUnit, flow.handle::deliverInbound);
            } finally {
                decodedUnit.release();
            }
        } else {
            flow.handle.deliverInbound(decodedUnit);
        }
    }

    // ---- Shared Control & Sealed Wire Senders ----

    private void sendHotOpenRequest(NativeProtocol.OpenRequest req, boolean datagram) {
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(64 + req.metadata.length + req.earlyData.length);
        try {
            NativeProtocol.writeOpenRequest(body, req);
            sendControlPacket(datagram ? NativeProtocol.PKT_DATAGRAM_OPEN : NativeProtocol.PKT_STREAM_OPEN,
                    activeEpoch, body, true);
        } finally {
            body.release();
        }
    }

    private void sendOpenResultControl(NativeProtocol.OpenResult res) {
        ByteBuf body = NativeProtocol.encodeOpenResult(ByteBufAllocator.DEFAULT, res);
        try {
            sendControlPacket(NativeProtocol.PKT_OPEN_RESULT, activeEpoch, body, true);
        } finally {
            body.release();
        }
    }

    private void sendControlPacket(int pktType, int epoch, ByteBuf payload, boolean critical) {
        if (closed || packetAuth == null) {
            return;
        }
        if (pathState == PathState.TCP_ACTIVE && tcpPath.isConnected()) {
            ByteBuf sealed = packetAuth.seal(ByteBufAllocator.DEFAULT, pktType, epoch, payload);
            tcpPath.sendTcpFrame(sealed);
        } else {
            sendSealedUdp(pktType, epoch, payload, UdpPacingScheduler.Lane.CONTROL,
                    UdpPacingScheduler.WireKind.CONTROL, 0, critical);
        }
    }

    private boolean sendSealedUdp(int pktType, int epoch, ByteBuf payload,
                                  UdpPacingScheduler.Lane lane, UdpPacingScheduler.WireKind kind,
                                  int ttlMillis, boolean critical) {
        if (closed || packetAuth == null) {
            return false;
        }
        ByteBuf sealed = packetAuth.seal(ByteBufAllocator.DEFAULT, pktType, epoch, payload);
        return dispatchSealedUdp(sealed, lane, kind, ttlMillis, critical);
    }

    /** P05a: Zero-copy tagged UDP packet seal &amp; dispatch (eliminates intermediate 4B-prefixed ByteBuf copy). */
    private boolean sendSealedUdpTagged(int pktType, int epoch, int tag, ByteBuf payload,
                                        UdpPacingScheduler.Lane lane, UdpPacingScheduler.WireKind kind,
                                        int ttlMillis, boolean critical) {
        if (closed || packetAuth == null) {
            return false;
        }
        ByteBuf sealed = packetAuth.sealTagged(ByteBufAllocator.DEFAULT, pktType, epoch, tag, payload);
        return dispatchSealedUdp(sealed, lane, kind, ttlMillis, critical);
    }

    private boolean dispatchSealedUdp(ByteBuf sealed,
                                      UdpPacingScheduler.Lane lane, UdpPacingScheduler.WireKind kind,
                                      int ttlMillis, boolean critical) {
        sendSealedUdpCount++;
        if (!antiAmp.tryConsumeSend(sealed.readableBytes())) {
            antiAmpDropCount++;
            sealed.release();
            return false;
        }
        long now = clockMillis.getAsLong();
        boolean accepted = pacingScheduler.submit(lane, kind, sealed, ttlMillis, now, critical);
        if (!accepted) {
            if (kind == UdpPacingScheduler.WireKind.PARITY_OR_COPY) {
                parityShedCount++;
            } else if (kind == UdpPacingScheduler.WireKind.BULK_DATA) {
                reliablePacingRejectCount++;
            }
        }
        if (eventBatchDepth > 0) {
            batchNeedsDrain = true;
            batchNeedsReschedule = true;
        } else {
            drainPacingAndNotify(now);
            udpPath.flushUdp();
            rescheduleTick();
        }
        return accepted;
    }

    private void drainPacingAndNotify(long now) {
        batchNeedsDrain = false;
        drainCallCount++;
        pacingScheduler.drain(now);
        boolean nowBp = pacingScheduler.isBulkBackpressured();
        if (lastNotifiedBulkBackpressured && !nowBp) {
            lastNotifiedBulkBackpressured = false;
            notifyAllStreamsWritability();
        } else {
            lastNotifiedBulkBackpressured = nowBp;
        }
    }

    private boolean sendTcpBusinessFrame(int pktType, ByteBuf payload) {
        if (closed || packetAuth == null || pathState != PathState.TCP_ACTIVE || !tcpPath.isConnected()) {
            return false;
        }
        ByteBuf sealed = packetAuth.seal(ByteBufAllocator.DEFAULT, pktType, activeEpoch, payload);
        return tcpPath.sendTcpFrame(sealed);
    }

    private void sendProbe(long challenge) {
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(8);
        try {
            body.writeLong(challenge);
            sendSealedUdp(NativeProtocol.PKT_PROBE, activeEpoch, body,
                    UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
        } finally {
            body.release();
        }
    }

    // ---- Inbound Packet & Frame Dispatch ----

    public void onServerUdpPacket(Channel ingressChannel, InetSocketAddress sender, ByteBuf packetBytes) {
        onServerUdpPacket(ingressChannel, sender, packetBytes, false);
    }

    public boolean markReadBurstQueued() {
        if (serverReadBurstQueued) {
            return false;
        }
        serverReadBurstQueued = true;
        return true;
    }

    public void onServerUdpPacket(Channel ingressChannel, InetSocketAddress sender, ByteBuf packetBytes, boolean partOfReadBurst) {
        if (closed) {
            packetBytes.release();
            return;
        }
        if (sessionLoop.inEventLoop()) {
            if (partOfReadBurst && !serverReadBurstActive) {
                serverReadBurstActive = true;
                beginEventBatch();
            }
            handleUdpPacketOnLoop(ingressChannel, sender, packetBytes);
        } else {
            try {
                sessionLoop.execute(() -> handleUdpPacketOnLoop(ingressChannel, sender, packetBytes));
            } catch (RuntimeException rejected) {
                packetBytes.release();
            }
        }
    }

    public void onServerUdpReadComplete() {
        if (!sessionLoop.inEventLoop()) {
            return;
        }
        serverReadBurstQueued = false;
        if (serverReadBurstActive) {
            serverReadBurstActive = false;
            endEventBatch();
        }
    }

    private void handleUdpPacketOnLoop(Channel ingressChannel, InetSocketAddress sender, ByteBuf packetBytes) {
        try {
            if (closed || packetAuth == null) {
                return;
            }
            if (!packetAuth.open(ByteBufAllocator.DEFAULT, packetBytes, false, decodedScratch)) {
                return;
            }
            if (serverRole) {
                // U00a: Monotonic authenticated UDP peer migration (prevents unauthenticated spoofing AND
                // prevents out-of-order old-socket packets from reverting a completed client port-hop switch).
                boolean monotonicNewer = udpPeerPrimary == null
                        || decodedScratch.epoch > highestMigratedUdpEpoch
                        || (decodedScratch.epoch == highestMigratedUdpEpoch && decodedScratch.seq > highestMigratedUdpSeq);
                if (monotonicNewer) {
                    highestMigratedUdpEpoch = decodedScratch.epoch;
                    highestMigratedUdpSeq = decodedScratch.seq;
                    serverUdpReturnChannel = ingressChannel;
                    if (sender != null && !sender.equals(udpPeerPrimary)) {
                        udpPeerPrimary = sender;
                    }
                }
            }
            if (serverRole && !clientConfirmed) {
                clientConfirmed = true;
                antiAmp.markAddressValidated();
                // Release any safely buffered warm 0-RTT early data now that client address & session key are proven!
                for (StreamEntry s : streams.values()) {
                    if (s.bufferedEarlyData != null && s.openConfirmed) {
                        deliverBufferedEarlyData(s);
                    }
                }
                for (DatagramFlowEntry f : flows.values()) {
                    if (f.bufferedEarlyDatagram != null && f.openConfirmed) {
                        deliverBufferedEarlyDatagram(f);
                    }
                }
            }
            beginEventBatch();
            try {
                dispatchAuthenticatedPacket(false, sender);
                batchNeedsReschedule = true;
            } finally {
                endEventBatch();
            }
        } finally {
            packetBytes.release();
        }
    }

    private void handleFallbackTcpFrameOnLoop(Channel sourceTcp, ByteBuf frame) {
        try {
            if (closed) {
                return;
            }
            // Initial TCP SESSION_ACK
            if (!serverRole && lifecycleState == LifecycleState.CONNECTING && sourceTcp == pendingInitialTcpChannel) {
                NativeProtocol.SessionAck ack = NativeProtocol.decodeAndVerifySessionAck(frame, clientNonce, authSecret);
                if (ack != null) {
                    fallbackTcpChannel = sourceTcp;
                    pendingInitialTcpChannel = null;
                    completeClientSessionAck(ack, true);
                } else {
                    sourceTcp.close();
                    pendingInitialTcpChannel = null;
                    failAllPendingAndClose(new IOException("Invalid Native v4 SESSION_ACK on TCP"));
                }
                return;
            }
            // Staged TCP_BIND_ACK (T01)
            if (!serverRole && lifecycleState == LifecycleState.ACTIVE && sourceTcp == pendingFallbackTcpChannel) {
                UdpFirstProtocol.TcpBindAck bindAck = NativeProtocol.decodeAndVerifyTcpBindAck(
                        frame, clientNonce, serverNonce, authSecret);
                if (bindAck != null && bindAck.sessionId == sessionId
                        && bindAck.epoch == pendingTcpBindEpoch
                        && pendingTcpBindChallenge != null
                        && MessageDigest.isEqual(bindAck.bindChallenge, pendingTcpBindChallenge)) {
                    cancelPendingTcpBindTimeout();
                    Channel old = fallbackTcpChannel;
                    TcpPath.ConnectCallback cb = pendingTcpBindCallback;
                    fallbackTcpChannel = sourceTcp;
                    pendingFallbackTcpChannel = null;
                    pendingTcpBindChallenge = null;
                    pendingTcpBindEpoch = 0;
                    pendingTcpBindCallback = null;
                    tcpDialInFlight = false;
                    if (old != null && old != sourceTcp && old.isOpen()) {
                        old.close();
                    }
                    if (cb != null) {
                        cb.onConnected();
                    }
                } else {
                    failPendingTcpBind(sourceTcp, new IOException("Invalid Native v4 TCP_BIND_ACK"));
                }
                return;
            }
            if (sourceTcp != fallbackTcpChannel || packetAuth == null) {
                return;
            }
            if (!packetAuth.open(ByteBufAllocator.DEFAULT, frame, true, decodedScratch)) {
                return;
            }
            dispatchAuthenticatedPacket(true, null);
            rescheduleTick();
        } finally {
            frame.release();
        }
    }

    private void dispatchAuthenticatedPacket(boolean fromTcp, InetSocketAddress sender) {
        long now = clockMillis.getAsLong();
        lastActivityMillis = now;
        int pktType = decodedScratch.pktType;
        int pktEpoch = decodedScratch.epoch;
        ByteBuf payload = decodedScratch.payload;
        try {
            if (!fromTcp) {
                if (pktType == NativeProtocol.PKT_PROBE) {
                    if (payload.readableBytes() >= 8) {
                        long ch = payload.getLong(payload.readerIndex());
                        ByteBuf ack = ByteBufAllocator.DEFAULT.ioBuffer(8);
                        try {
                            ack.writeLong(ch);
                            sendSealedUdp(NativeProtocol.PKT_PROBE_ACK, Math.max(activeEpoch, pktEpoch), ack,
                                    UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, 0, false);
                        } finally {
                            ack.release();
                        }
                    }
                    if (pathState == PathState.UDP_ACTIVE || pathState == PathState.UDP_SUSPECT) {
                        health.onAuthenticatedUdpRx(now);
                        pathState = PathState.UDP_ACTIVE;
                    }
                    return;
                }
                if (pktType == NativeProtocol.PKT_PROBE_ACK) {
                    if (payload.readableBytes() >= 8) {
                        long ch = payload.getLong(payload.readerIndex());
                        boolean matched = health.onAuthenticatedProbeAck(now, ch, pathState);
                        if (matched && health.lastProbeRttMillis() > 0L) {
                            int probeRtt = (int) Math.min(Integer.MAX_VALUE, health.lastProbeRttMillis());
                            for (StreamEntry e : streams.values()) {
                                if (!e.closed && e.kcpEngine.kcp().srtt() == 0) {
                                    e.kcpEngine.kcp().seedInitialRtt(probeRtt);
                                }
                            }
                        }
                        if (matched && pathState.isUdpDataPath() && !hasLocalPendingWork(now)
                                && lastActiveProbeSentAtMillis >= 0L
                                && lastBusinessActivityMillis <= lastActiveProbeSentAtMillis) {
                            awaitingPeerActivity = false;
                        }
                        if (matched && pathState == PathState.UDP_SUSPECT) {
                            pathState = PathState.UDP_ACTIVE;
                        } else if (matched && !serverRole && pathState == PathState.TCP_ACTIVE && health.isUdpRecovered()) {
                            initiatePathSwitch(UdpFirstProtocol.PATH_UDP, now, "udp-recovered-2-probes");
                        }
                    }
                    return;
                }
            }

            if (pktType == NativeProtocol.PKT_SWITCH_PREPARE
                    || pktType == NativeProtocol.PKT_SWITCH_READY
                    || pktType == NativeProtocol.PKT_SWITCH_COMMIT
                    || pktType == NativeProtocol.PKT_SWITCH_COMMIT_ACK) {
                handleSwitchControl(pktType, pktEpoch, payload, fromTcp, now);
                return;
            }
            if (pktType == NativeProtocol.PKT_STREAM_RESUME_STATE) {
                handleStreamResumeState(payload);
                return;
            }
            if (pktType == NativeProtocol.PKT_STREAM_OPEN || pktType == NativeProtocol.PKT_DATAGRAM_OPEN) {
                if (serverRole) {
                    NativeProtocol.OpenRequest req = NativeProtocol.readOpenRequest(payload);
                    if (req != null) {
                        handleServerOpenRequestOnLoop(req, false);
                    }
                }
                return;
            }
            if (pktType == NativeProtocol.PKT_OPEN_RESULT) {
                if (!serverRole) {
                    NativeProtocol.OpenResult res = NativeProtocol.decodeOpenResult(payload);
                    handleOpenResultOnLoop(res);
                }
                return;
            }
            if (pktType == NativeProtocol.PKT_STREAM_RESET) {
                if (payload.readableBytes() >= 8) {
                    int sid = payload.readInt();
                    int code = payload.readInt();
                    StreamEntry e = streams.get(sid);
                    if (e != null && !e.closed) {
                        e.channel.onStreamReset(code);
                    }
                }
                return;
            }
            if (pktType == NativeProtocol.PKT_DATAGRAM_CLOSE) {
                if (payload.readableBytes() >= 8) {
                    int fid = payload.readInt();
                    int code = payload.readInt();
                    closeDatagramFlow(fid, code, false);
                }
                return;
            }
            if (pktType == NativeProtocol.PKT_GOAWAY) {
                if (lifecycleState == LifecycleState.ACTIVE) {
                    lifecycleState = LifecycleState.DRAINING;
                    if (streams.isEmpty() && flows.isEmpty()) {
                        closeInternal();
                    }
                }
                return;
            }
            if (pktType == NativeProtocol.PKT_SESSION_CLOSE) {
                closeInternal();
                return;
            }

            // Data plane packets strictly obey activeEpoch and path exclusivity!
            if (pktEpoch != activeEpoch) {
                return;
            }
            if (!fromTcp) {
                if (!pathState.isUdpDataPath()) {
                    return;
                }
                health.onAuthenticatedUdpRx(now);
                if (pathState == PathState.UDP_SUSPECT) {
                    pathState = PathState.UDP_ACTIVE;
                }
                if (payload.readableBytes() < 4) {
                    return;
                }
                int id = payload.readInt();
                if (pktType == NativeProtocol.PKT_STREAM_KCP_DATA) {
                    StreamEntry e = streams.get(id);
                    if (e != null && !e.closed) {
                        if (!serverRole) {
                            lastBusinessActivityMillis = now;
                            awaitingPeerActivity = true;
                            health.updateActivity(now, true);
                        }
                        e.streamFec.decode(payload, e.fecAppOut, e.fecCtrlOut);
                    }
                } else if (pktType == NativeProtocol.PKT_STREAM_KCP_CTRL) {
                    StreamEntry e = streams.get(id);
                    if (e != null && !e.closed) {
                        e.kcpEngine.inputWire(payload);
                        e.channel.checkCloseDrain();
                    }
                } else if (pktType == NativeProtocol.PKT_STREAM_FEC_CTRL) {
                    StreamEntry e = streams.get(id);
                    if (e != null && !e.closed) {
                        e.streamFec.onControl(payload, e.fecWireOut);
                    }
                } else if (pktType == NativeProtocol.PKT_DATAGRAM_DATA) {
                    DatagramFlowEntry f = flows.get(id);
                    if (f != null && !f.closed) {
                        if (!serverRole) {
                            lastBusinessActivityMillis = now;
                            awaitingPeerActivity = true;
                            health.updateActivity(now, true);
                        }
                        f.datagramFec.decode(payload, f.fecAppOut, f.fecCtrlOut);
                    }
                } else if (pktType == NativeProtocol.PKT_DATAGRAM_FEC_CTRL) {
                    DatagramFlowEntry f = flows.get(id);
                    if (f != null && !f.closed) {
                        f.datagramFec.onControl(payload, f.fecWireOut);
                    }
                }
            } else {
                if (pathState != PathState.TCP_ACTIVE || payload.readableBytes() < 4) {
                    return;
                }
                int id = payload.readInt();
                if (pktType == NativeProtocol.PKT_STREAM_TCP_DATA) {
                    StreamEntry e = streams.get(id);
                    if (e != null && !e.closed) {
                        e.tcpStreamDecoder.feed(payload, e.tcpStreamListener, e.canDeliverTcpInbound);
                        e.channel.checkCloseDrain();
                    }
                } else if (pktType == NativeProtocol.PKT_DATAGRAM_TCP_DATA) {
                    DatagramFlowEntry f = flows.get(id);
                    if (f != null && !f.closed && payload.readableBytes() >= 4) {
                        payload.readUnsignedShort(); // ttl
                        int len = payload.readUnsignedShort();
                        if (len > 0 && payload.readableBytes() >= len) {
                            ByteBuf copy = ByteBufAllocator.DEFAULT.ioBuffer(len);
                            copy.writeBytes(payload, payload.readerIndex(), len);
                            if (f.wireAdapter != null) {
                                try {
                                    f.wireAdapter.decodeFromTcp(copy, f.handle::deliverInbound);
                                } finally {
                                    copy.release();
                                }
                            } else {
                                f.handle.deliverInbound(copy);
                            }
                        }
                    }
                }
            }
        } finally {
            payload.release();
            decodedScratch.payload = null;
        }
    }

    // ---- Shared Session-Level 4-Phase Path Switch (UDP <-> TCP with Batched STREAM_RESUME_STATE) ----

    /** Test/admin hook to force path evaluation or simulate dead timeout immediately. */
    public void forcePathSwitchToTcpForTest(String reason) {
        Runnable task = () -> {
            if (!closed && !serverRole && pathState.isUdpDataPath()) {
                initiatePathSwitch(UdpFirstProtocol.PATH_TCP, clockMillis.getAsLong(), reason);
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    private static String normalizeSwitchReason(String rawReason, int targetPath) {
        if (targetPath == UdpFirstProtocol.PATH_UDP) {
            return "udp_recovered";
        }
        if (rawReason != null && rawReason.contains("carrier")) {
            return "carrier_unavailable";
        }
        return "active_blackhole";
    }

    private void initiatePathSwitch(int targetPath, long now, String reason) {
        if (closed || serverRole || pathState.isSwitching()) {
            return;
        }
        // S01d: Check TCP dial guard BEFORE mutating switchPhase/pathState/pacingScheduler!
        if (targetPath == UdpFirstProtocol.PATH_TCP && !tcpPath.isConnected()
                && (tcpConnecting || now < nextTcpDialAllowedMillis)) {
            return;
        }
        int nextEpoch = activeEpoch + 1;
        this.pendingEpoch = nextEpoch;
        this.pendingTargetPath = targetPath;
        this.pendingSwitchChallenge = nextOpenId();
        this.pendingServerChallenge = 0L;
        this.switchAttempts = 0;
        this.switchPhase = SWITCH_PHASE_PREPARE;
        this.pathState = targetPath == UdpFirstProtocol.PATH_TCP ? PathState.TCP_PREPARE : PathState.UDP_PREPARE;
        if (DiagnosticMetrics.isEnabled()) {
            String reasonTag = normalizeSwitchReason(reason, targetPath);
            DiagnosticMetrics.record("rx.core.path.switch.count", 1D,
                    "reason=" + reasonTag + ",role=" + MultiplexSessionPool.roleMetricTag(config == null ? null : config.roleTag));
        }
        pacingScheduler.clear();
        notifyAllStreamsWritability();

        if (targetPath == UdpFirstProtocol.PATH_TCP && !tcpPath.isConnected()) {
            tcpConnecting = true;
            tcpPath.connect(new TcpPath.ConnectCallback() {
                @Override
                public void onConnected() {
                    tcpConnecting = false;
                    if (!closed && switchPhase == SWITCH_PHASE_PREPARE && pendingTargetPath == UdpFirstProtocol.PATH_TCP) {
                        sendSwitchPrepare(clockMillis.getAsLong());
                    }
                }

                @Override
                public void onFailed(Throwable cause) {
                    tcpConnecting = false;
                    long cooldown = controlPolicy != null ? controlPolicy.tcpDialCooldownMillis : 3_000L;
                    nextTcpDialAllowedMillis = clockMillis.getAsLong() + cooldown;
                    abortSwitchTo(PathState.UDP_SUSPECT);
                }
            });
            return;
        }
        sendSwitchPrepare(now);
    }

    private void sendSwitchPrepare(long now) {
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(13);
        try {
            body.writeInt(pendingEpoch);
            body.writeByte(pendingTargetPath);
            body.writeLong(pendingSwitchChallenge);
            sendSwitchControl(NativeProtocol.PKT_SWITCH_PREPARE, pendingEpoch, pendingTargetPath, body);
            switchAttempts++;
            nextSwitchRetryMillis = now + (controlPolicy != null ? controlPolicy.switchRetryMillis : SWITCH_RETRY_MILLIS);
            rescheduleTick();
        } finally {
            body.release();
        }
    }

    private void sendSwitchControl(int pktType, int epoch, int targetPath, ByteBuf body) {
        if (targetPath == UdpFirstProtocol.PATH_TCP && tcpPath.isConnected()) {
            ByteBuf sealed = packetAuth.seal(ByteBufAllocator.DEFAULT, pktType, epoch, body);
            tcpPath.sendTcpFrame(sealed);
        } else {
            sendSealedUdp(pktType, epoch, body, UdpPacingScheduler.Lane.CONTROL,
                    UdpPacingScheduler.WireKind.CONTROL, 0, true);
        }
    }

    private void sendBatchedStreamResumeStates(int targetEpoch, int targetPath) {
        if (streams.isEmpty()) {
            return;
        }
        // Pack up to 64 streams per frame: [targetEpoch:4][count:2][{streamId:4, deliveredOffset:8, finFlag:1}...]
        List<StreamEntry> all = new ArrayList<>(streams.size());
        for (StreamEntry s : streams.values()) {
            if (!s.closed) {
                all.add(s);
            }
        }
        int maxPerPacket = Math.max(1, (negotiatedMtu - NativeProtocol.ENVELOPE_OVERHEAD_BYTES - 16) / 13);
        int idx = 0;
        while (idx < all.size()) {
            int batch = Math.min(maxPerPacket, all.size() - idx);
            ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(6 + batch * 13);
            try {
                body.writeInt(targetEpoch);
                body.writeShort(batch);
                for (int i = 0; i < batch; i++) {
                    StreamEntry s = all.get(idx + i);
                    body.writeInt(s.streamId);
                    body.writeLong(s.kcpEngine.resumeBuffer().rxDeliveredOffset());
                    body.writeByte(s.kcpEngine.resumeBuffer().isRemoteFinDelivered() ? 1 : 0);
                }
                sendSwitchControl(NativeProtocol.PKT_STREAM_RESUME_STATE, targetEpoch, targetPath, body);
            } finally {
                body.release();
            }
            idx += batch;
        }
    }

    private void handleStreamResumeState(ByteBuf payload) {
        if (payload.readableBytes() < 6) {
            return;
        }
        payload.readInt(); // targetEpoch
        int count = payload.readUnsignedShort();
        for (int i = 0; i < count && payload.readableBytes() >= 13; i++) {
            int sid = payload.readInt();
            long delivered = payload.readLong();
            boolean finAck = payload.readUnsignedByte() != 0;
            StreamEntry e = streams.get(sid);
            if (e != null && !e.closed) {
                e.kcpEngine.confirmDelivered(delivered);
                if (finAck) {
                    e.kcpEngine.resumeBuffer().confirmLocalFin();
                }
            }
        }
    }

    private void handleSwitchControl(int pktType, int pktEpoch, ByteBuf payload, boolean fromTcp, long now) {
        if (pktType == NativeProtocol.PKT_SWITCH_PREPARE && serverRole && payload.readableBytes() >= 13) {
            int targetEpoch = payload.readInt();
            int targetPath = payload.readUnsignedByte();
            long clientCh = payload.readLong();
            if (targetEpoch <= activeEpoch) {
                return;
            }
            if (switchPhase == SWITCH_PHASE_NONE || pendingEpoch < targetEpoch) {
                pendingEpoch = targetEpoch;
                pendingTargetPath = targetPath;
                pendingSwitchChallenge = clientCh;
                pendingServerChallenge = nextOpenId();
                switchPhase = SWITCH_PHASE_PREPARE;
                pathState = targetPath == UdpFirstProtocol.PATH_TCP ? PathState.TCP_PREPARE : PathState.UDP_PREPARE;
                pacingScheduler.clear();
                notifyAllStreamsWritability();
            }
            // Exchange server's per-stream delivered offsets BEFORE READY!
            sendBatchedStreamResumeStates(pendingEpoch, pendingTargetPath);
            ByteBuf ready = ByteBufAllocator.DEFAULT.ioBuffer(21);
            try {
                ready.writeInt(pendingEpoch);
                ready.writeByte(pendingTargetPath);
                ready.writeLong(clientCh);
                ready.writeLong(pendingServerChallenge);
                sendSwitchControl(NativeProtocol.PKT_SWITCH_READY, pendingEpoch, pendingTargetPath, ready);
            } finally {
                ready.release();
            }
            return;
        }

        if (pktType == NativeProtocol.PKT_SWITCH_READY && !serverRole && payload.readableBytes() >= 21) {
            int targetEpoch = payload.readInt();
            int targetPath = payload.readUnsignedByte();
            long clientCh = payload.readLong();
            long serverCh = payload.readLong();
            if (switchPhase == SWITCH_PHASE_PREPARE && targetEpoch == pendingEpoch
                    && targetPath == pendingTargetPath && clientCh == pendingSwitchChallenge) {
                this.pendingServerChallenge = serverCh;
                this.switchPhase = SWITCH_PHASE_COMMITTING;
                this.switchAttempts = 0;
                sendBatchedStreamResumeStates(pendingEpoch, pendingTargetPath);
                sendSwitchCommit(now);
            }
            return;
        }

        if (pktType == NativeProtocol.PKT_SWITCH_COMMIT && serverRole && payload.readableBytes() >= 13) {
            int targetEpoch = payload.readInt();
            int targetPath = payload.readUnsignedByte();
            long serverCh = payload.readLong();
            if (targetEpoch == activeEpoch && serverCh == lastCommittedServerChallenge) {
                // Idempotent COMMIT_ACK retransmit
                sendSwitchCommitAck(targetEpoch, targetPath, serverCh);
                return;
            }
            if (switchPhase == SWITCH_PHASE_PREPARE && targetEpoch == pendingEpoch
                    && targetPath == pendingTargetPath && serverCh == pendingServerChallenge) {
                commitEpochTransition(targetEpoch, targetPath, serverCh, now,
                        () -> sendSwitchCommitAck(targetEpoch, targetPath, serverCh));
            }
            return;
        }

        if (pktType == NativeProtocol.PKT_SWITCH_COMMIT_ACK && !serverRole && payload.readableBytes() >= 12) {
            int targetEpoch = payload.readInt();
            long serverCh = payload.readLong();
            if (switchPhase == SWITCH_PHASE_COMMITTING && targetEpoch == pendingEpoch
                    && serverCh == pendingServerChallenge) {
                commitEpochTransition(targetEpoch, pendingTargetPath, serverCh, now, null);
            }
        }
    }

    private void sendSwitchCommit(long now) {
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(13);
        try {
            body.writeInt(pendingEpoch);
            body.writeByte(pendingTargetPath);
            body.writeLong(pendingServerChallenge);
            sendSwitchControl(NativeProtocol.PKT_SWITCH_COMMIT, pendingEpoch, pendingTargetPath, body);
            switchAttempts++;
            nextSwitchRetryMillis = now + (controlPolicy != null ? controlPolicy.switchRetryMillis : SWITCH_RETRY_MILLIS);
            rescheduleTick();
        } finally {
            body.release();
        }
    }

    private void sendSwitchCommitAck(int epoch, int targetPath, long serverCh) {
        ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(12);
        try {
            body.writeInt(epoch);
            body.writeLong(serverCh);
            sendSwitchControl(NativeProtocol.PKT_SWITCH_COMMIT_ACK, epoch, targetPath, body);
        } finally {
            body.release();
        }
    }

    private void commitEpochTransition(int newEpoch, int targetPath, long serverCh, long now, Runnable sendCommitAckBeforeReplay) {
        this.activeEpoch = newEpoch;
        this.lastCommittedServerChallenge = serverCh;
        this.switchPhase = SWITCH_PHASE_NONE;
        this.nextSwitchRetryMillis = -1L;
        packetAuth.advanceTxEpoch(newEpoch);
        packetAuth.advanceRxEpoch(newEpoch);
        pacingScheduler.clear();
        // CRITICAL: On server, emit PKT_SWITCH_COMMIT_ACK BEFORE replaying any epoch=newEpoch data frames
        // so the client transitions activeEpoch first and never drops replayed TCP/UDP data!
        if (sendCommitAckBeforeReplay != null) {
            sendCommitAckBeforeReplay.run();
        }

        if (targetPath == UdpFirstProtocol.PATH_TCP) {
            this.pathState = PathState.TCP_ACTIVE;
            this.tcpLostSinceMillis = -1L;
            this.fallbackSwitchCount++;
            health.enterTcpActive(now);
            // Replay every active stream's unconfirmed bytes (and unconfirmed hot STREAM_OPEN requests) over TCP_ACTIVE!
            for (StreamEntry e : streams.values()) {
                if (e.closed) {
                    continue;
                }
                e.streamFec.resetEpoch();
                if (!serverRole && !e.openConfirmed && e.openRequest != null) {
                    sendHotOpenRequest(e.openRequest, false);
                    continue;
                }
                e.tcpNeedExplicitOffset = true;
                replayStreamUnconfirmedOverTcp(e);
            }
        } else {
            this.pathState = PathState.UDP_ACTIVE;
            this.tcpLostSinceMillis = -1L;
            this.recoverySwitchCount++;
            health.resetOnUdpActive(now);
            // Reset each stream's KCP for the new epoch and replay only unconfirmed bytes over UDP!
            for (StreamEntry e : streams.values()) {
                if (e.closed) {
                    continue;
                }
                e.streamFec.resetEpoch();
                if (DiagnosticMetrics.isEnabled()) {
                    e.kcpEngine.recordDiagnostics(diagnosticTags());
                }
                e.kcpEngine.resetForNewUdpEpoch(e.kcpEngine.resumeBuffer().txConfirmedOffset(), now);
            }
            // Genuine fallback TCP teardown once UDP is back (zero idle TCP socket on healthy UDP!)
            if (!serverRole) {
                tcpPath.disconnect();
            }
        }
        notifyAllStreamsWritability();
        rescheduleTick();
    }

    private void replayStreamUnconfirmedOverTcp(StreamEntry e) {
        StreamResumeBuffer rb = e.kcpEngine.resumeBuffer();
        long start = rb.txConfirmedOffset();
        long end = rb.txNextOffset();
        if (end > start) {
            rb.replayFrom(start, (off, slice, sliceStart, sliceLen) -> {
                int ridx = sliceStart;
                int rem = sliceLen;
                long curOff = off;
                int maxChunk = StreamFrameCodec.MAX_CHUNK_BYTES - 16;
                while (rem > 0) {
                    int take = Math.min(rem, maxChunk);
                    sendStreamTcpChunk(e, curOff, slice, ridx, take);
                    ridx += take;
                    curOff += take;
                    rem -= take;
                }
            });
        }
        if (rb.isLocalFin() && !rb.isLocalFinConfirmed()) {
            ByteBuf frame = ByteBufAllocator.DEFAULT.ioBuffer(4 + 9);
            try {
                frame.writeInt(e.streamId);
                StreamFrameCodec.writeFin(frame, rb.localFinOffset());
                sendTcpBusinessFrame(NativeProtocol.PKT_STREAM_TCP_DATA, frame);
            } finally {
                frame.release();
            }
        }
    }

    private void abortSwitchTo(PathState fallbackState) {
        this.switchPhase = SWITCH_PHASE_NONE;
        this.nextSwitchRetryMillis = -1L;
        this.pathState = fallbackState;
        notifyAllStreamsWritability();
        rescheduleTick();
    }

    private void notifyAllStreamsWritability() {
        if (streams.isEmpty()) {
            return;
        }
        List<StreamEntry> snapshot;
        boolean usingScratch = writabilityScratch.isEmpty();
        if (usingScratch) {
            for (StreamEntry e : streams.values()) {
                if (!e.closed) {
                    writabilityScratch.add(e);
                }
            }
            snapshot = writabilityScratch;
        } else {
            snapshot = new ArrayList<>(streams.values());
        }
        try {
            for (int i = 0, n = snapshot.size(); i < n; i++) {
                if (closed) {
                    break;
                }
                StreamEntry e = snapshot.get(i);
                if (e.closed || !e.channel.isOpen() || !e.channel.isActive()) {
                    continue;
                }
                try {
                    e.channel.onStreamWritabilityChanged(isStreamWritableInternal(e));
                } catch (Throwable err) {
                    log.debug("Stream {} writability notification error on closing channel: {}", e.streamId, err.toString());
                }
            }
        } finally {
            if (usingScratch) {
                writabilityScratch.clear();
            }
        }
    }

    // ---- Server-side T01 TCP_BIND Staging & Half-Open Recovery ----

    public void stageAndVerifyServerFallbackTcp(Channel tcpChannel, int bindEpoch, byte[] bindChallenge) {
        stageAndVerifyServerFallbackTcp(tcpChannel, bindEpoch, bindChallenge, null);
    }

    public void stageAndVerifyServerFallbackTcp(Channel tcpChannel, int bindEpoch, byte[] bindChallenge, ByteBuf leftover) {
        Runnable task = () -> {
            if (closed || !tcpChannel.isActive()
                    || bindChallenge == null || bindChallenge.length != NativeProtocol.BIND_CHALLENGE_BYTES
                    || bindEpoch < activeEpoch
                    || hasSeenBindChallenge(bindChallenge)
                    || (fallbackTcpChannel != null && fallbackTcpChannel.isActive() && bindEpoch <= lastAcceptedTcpBindEpoch)) {
                if (leftover != null) {
                    leftover.release();
                }
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            recordBindChallenge(bindChallenge);
            lastAcceptedTcpBindEpoch = Math.max(lastAcceptedTcpBindEpoch, bindEpoch);
            clientConfirmed = true;
            antiAmp.markAddressValidated();

            Channel old = this.fallbackTcpChannel;
            this.fallbackTcpChannel = tcpChannel;
            this.tcpLostSinceMillis = -1L;
            installFallbackTcpHandlers(tcpChannel, this);

            ByteBuf ack = NativeProtocol.encodeTcpBindAck(tcpChannel.alloc(),
                    new UdpFirstProtocol.TcpBindAck(sessionId, bindEpoch, bindChallenge),
                    clientNonce, serverNonce, authSecret);
            int len = ack.readableBytes();
            ByteBuf framed = tcpChannel.alloc().ioBuffer(2 + len, 2 + len);
            framed.writeShort(len);
            framed.writeBytes(ack);
            ack.release();
            tcpChannel.writeAndFlush(framed);
            if (leftover != null) {
                tcpChannel.pipeline().fireChannelRead(leftover);
            }
            tcpChannel.config().setAutoRead(true);
            if (old != null && old != tcpChannel && old.isOpen()) {
                old.close();
            }
            notifyAllStreamsWritability();
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            try {
                sessionLoop.execute(task);
            } catch (RuntimeException rejected) {
                if (leftover != null) {
                    leftover.release();
                }
            }
        }
    }

    private boolean hasSeenBindChallenge(byte[] c) {
        for (byte[] seen : seenTcpBindChallenges) {
            if (MessageDigest.isEqual(seen, c)) {
                return true;
            }
        }
        return false;
    }

    private void recordBindChallenge(byte[] c) {
        while (seenTcpBindChallenges.size() >= MAX_SEEN_BIND_CHALLENGES) {
            seenTcpBindChallenges.pollFirst();
        }
        seenTcpBindChallenges.addLast(Arrays.copyOf(c, c.length));
    }

    // ---- Shared Dynamic Deadline Tick & Bounded DRR Fair Scheduling (T07 / T08) ----

    private void startTickTimer() {
        rescheduleTick();
    }

    /**
     * Computes milliseconds until the earliest required session tick (KCP, FEC, fragment expiry,
     * pacing drain, hot-OPEN retry, path health probe, or switch retry), or {@code -1L} when completely idle.
     */
    public long nextDelayMillis(long now) {
        if (closed || lifecycleState != LifecycleState.ACTIVE) {
            return -1L;
        }
        nextDelayScanCount++;
        long min = Long.MAX_VALUE;
        long openTimeoutMs = hotOpenTimeoutMillis();
        if (pathState.isUdpDataPath()) {
            for (StreamEntry e : streams.values()) {
                if (e.closed) {
                    continue;
                }
                long kd = e.kcpEngine.nextDelayMillis(now);
                if (kd >= 0L) {
                    min = Math.min(min, kd);
                }
                long fd = e.streamFec.nextDelayMillis(now);
                if (fd >= 0L) {
                    min = Math.min(min, fd);
                }
                if (!serverRole && !e.openConfirmed && e.openSentMillis > 0L) {
                    if (e.openRetries < MAX_HOT_OPEN_RETRIES) {
                        long rem = (e.openSentMillis + openRetryDelayMillis(e.openRetries)) - now;
                        min = Math.min(min, Math.max(0L, rem));
                    }
                    long start = e.openStartMillis > 0L ? e.openStartMillis : e.openSentMillis;
                    min = Math.min(min, Math.max(0L, (start + openTimeoutMs) - now));
                    if (e.openDeadlineNanos != 0L) {
                        long dlRemMs = Math.max(0L, (e.openDeadlineNanos - System.nanoTime() + 999_999L) / 1_000_000L);
                        min = Math.min(min, dlRemMs);
                    }
                }
            }
            for (DatagramFlowEntry f : flows.values()) {
                if (f.closed) {
                    continue;
                }
                long dfd = f.datagramFec.nextDelayMillis(now);
                if (dfd >= 0L) {
                    min = Math.min(min, dfd);
                }
                if (f.wireAdapter instanceof org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) {
                    long fragDelay = ((org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) f.wireAdapter).nextDelayMillis();
                    if (fragDelay >= 0L) {
                        min = Math.min(min, fragDelay);
                    }
                }
                if (!serverRole && !f.openConfirmed && f.openSentMillis > 0L) {
                    if (f.openRetries < MAX_HOT_OPEN_RETRIES) {
                        long rem = (f.openSentMillis + openRetryDelayMillis(f.openRetries)) - now;
                        min = Math.min(min, Math.max(0L, rem));
                    }
                    long start = f.openStartMillis > 0L ? f.openStartMillis : f.openSentMillis;
                    min = Math.min(min, Math.max(0L, (start + openTimeoutMs) - now));
                }
            }
            long paceDelay = pacingScheduler.nextDelayMillis(now);
            if (paceDelay >= 0L) {
                min = Math.min(min, paceDelay);
            }
            if (!serverRole) {
                boolean active = hasActiveTrafficOrUnacked(now);
                if (controlPolicy != null) {
                    health.updateActivity(now, active);
                }
                long hDelay = health.nextDeadlineMillis(now, pathState, active);
                if (hDelay >= 0L) {
                    min = Math.min(min, hDelay);
                }
                if (udpPreviousChannel != null && udpPreviousChannelExpireMillis > 0L) {
                    min = Math.min(min, Math.max(0L, udpPreviousChannelExpireMillis - now));
                }
                if (isUdpHopEnabled() && !hopSwitchInFlight && (active || !streams.isEmpty() || !flows.isEmpty())) {
                    long hopDue = lastHopSwitchMillis > 0L ? (lastHopSwitchMillis + hopIntervalMillis) : now;
                    min = Math.min(min, Math.max(0L, hopDue - now));
                }
            }
        } else if (pathState == PathState.TCP_ACTIVE) {
            if (!serverRole) {
                for (StreamEntry e : streams.values()) {
                    if (!e.closed && !e.openConfirmed && e.openSentMillis > 0L) {
                        long start = e.openStartMillis > 0L ? e.openStartMillis : e.openSentMillis;
                        min = Math.min(min, Math.max(0L, (start + openTimeoutMs) - now));
                        if (e.openDeadlineNanos != 0L) {
                            long dlRemMs = Math.max(0L, (e.openDeadlineNanos - System.nanoTime() + 999_999L) / 1_000_000L);
                            min = Math.min(min, dlRemMs);
                        }
                    }
                }
            }
            for (DatagramFlowEntry f : flows.values()) {
                if (f.closed) {
                    continue;
                }
                if (f.wireAdapter instanceof org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) {
                    long fragDelay = ((org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) f.wireAdapter).nextDelayMillis();
                    if (fragDelay >= 0L) {
                        min = Math.min(min, fragDelay);
                    }
                }
                if (!serverRole && !f.openConfirmed && f.openSentMillis > 0L) {
                    long start = f.openStartMillis > 0L ? f.openStartMillis : f.openSentMillis;
                    min = Math.min(min, Math.max(0L, (start + openTimeoutMs) - now));
                }
            }
            if (tcpLostSinceMillis >= 0L) {
                min = Math.min(min, Math.max(0L, (tcpLostSinceMillis + tcpLostGraceMillis()) - now));
            }
            if (!serverRole) {
                long hDelay = health.nextDeadlineMillis(now, pathState, true);
                if (hDelay >= 0L) {
                    min = Math.min(min, hDelay);
                }
            }
        }
        if (switchPhase != SWITCH_PHASE_NONE && !serverRole && nextSwitchRetryMillis > 0L) {
            min = Math.min(min, Math.max(0L, nextSwitchRetryMillis - now));
        }
        return min == Long.MAX_VALUE ? -1L : min;
    }

    private boolean hasLocalPendingWork(long now) {
        for (StreamEntry e : streams.values()) {
            if (e.closed) {
                continue;
            }
            StreamResumeBuffer rb = e.kcpEngine.resumeBuffer();
            if (!e.openConfirmed || rb.hasUnconfirmedData() || (rb.isLocalFin() && !rb.isLocalFinConfirmed())) {
                return true;
            }
            KcpCore k = e.kcpEngine.kcp();
            if (controlPolicy != null) {
                if (k.waitSnd() > 0) {
                    return true;
                }
            } else if (k.hasPendingWork()) {
                return true;
            }
        }
        for (DatagramFlowEntry f : flows.values()) {
            if (!f.closed && !f.openConfirmed) {
                return true;
            }
        }
        return lastDatagramTxMillis > 0L && (now - lastDatagramTxMillis) <= (health.udpDeadTimeoutMillis() + 2_000L);
    }

    private boolean hasActiveTrafficOrUnacked(long now) {
        if (controlPolicy != null) {
            return pendingPeerResponseCount.get() > 0 || hasLocalPendingWork(now);
        }
        return hasLocalPendingWork(now) || (awaitingPeerActivity && (!streams.isEmpty() || !flows.isEmpty()));
    }

    /**
     * EventLoop dynamic one-shot deadline scheduler (T07): replaces fixed 10ms polling so idle sessions
     * arm ZERO timers while active KCP/FEC/pacing deadlines fire accurately without churn.
     */
    private void rescheduleTick() {
        rescheduleTickCallCount++;
        if (closed || lifecycleState != LifecycleState.ACTIVE) {
            cancelTickTimer();
            return;
        }
        long now = clockMillis.getAsLong();
        // P02 O(1) fast path: an already-armed timer firing at or before now+1ms cannot be beaten by any stream/flow!
        if (tickTimer != null && !tickTimer.isDone() && armedTickDeadlineMillis <= now + 1L) {
            return;
        }
        long delay = nextDelayMillis(now);
        if (delay < 0L) {
            cancelTickTimer();
            return;
        }
        long clampedDelay = Math.max(1L, delay);
        long desiredDeadline = now + clampedDelay;
        if (tickTimer != null && !tickTimer.isDone() && armedTickDeadlineMillis <= desiredDeadline) {
            return;
        }
        cancelTickTimer();
        armedTickDeadlineMillis = desiredDeadline;
        tickTimer = sessionLoop.schedule(this::onDynamicTick, clampedDelay, TimeUnit.MILLISECONDS);
    }

    private void onDynamicTick() {
        tickTimer = null;
        armedTickDeadlineMillis = Long.MAX_VALUE;
        if (closed) {
            return;
        }
        dynamicTickCount++;
        long now = clockMillis.getAsLong();
        beginEventBatch();
        try {
            tickOnLoop(now);
            batchNeedsReschedule = true;
        } finally {
            endEventBatch(now);
        }
    }

    private void cancelTickTimer() {
        armedTickDeadlineMillis = Long.MAX_VALUE;
        ScheduledFuture<?> t = tickTimer;
        if (t != null) {
            tickTimer = null;
            t.cancel(false);
        }
    }

    private void tickOnLoop(long now) {
        // 0. Drain shared UDP pacing scheduler first to reclaim budget before pushing new segments
        if (pathState.isUdpDataPath()) {
            drainPacingAndNotify(now);
            if (!serverRole) {
                maybePerformUdpHop(now);
            }
        }

        // 1. Bounded DRR fair tick across active reliable streams (T08 + P04 pre-emission byte quota & O(1) active bulk count)
        if (pathState.isUdpDataPath() && !streams.isEmpty()) {
            tickStreamsScratch.clear();
            for (StreamEntry e : streams.values()) {
                if (!e.closed) {
                    tickStreamsScratch.add(e);
                }
            }
            int n = tickStreamsScratch.size();
            if (n > 0) {
                int start = Math.floorMod(drrCursor, n);
                drrCursor = (start + 1) % n;
                double deliveryRate = sharedCc != null ? sharedCc.deliveryRateBytesPerSec() : 0.0;
                int effectiveSrtt = sharedCc != null ? sharedCc.effectiveSrttMillis() : 0;
                boolean enforcePreQuota = activeBulkStreams > 1;
                for (int i = 0; i < n; i++) {
                    StreamEntry e = tickStreamsScratch.get((start + i) % n);
                    e.drrDeficit = Math.min(DRR_MAX_DEFICIT_BYTES, e.drrDeficit + DRR_QUANTUM_BYTES);
                    boolean skipBulkEmit = e.drrDeficit <= 0 && pacingScheduler.isBulkBackpressured();
                    if (!skipBulkEmit || e.kcpEngine.kcp().ackCount() > 0) {
                        e.tickEmittedBytes = 0;
                        e.tickBulkQuotaBytes = enforcePreQuota
                                ? Math.max(DRR_QUANTUM_BYTES, e.drrDeficit) : 0;
                        try {
                            e.kcpEngine.tick(now);
                            e.streamFec.tick(now, e.fecWireOut, e.fecCtrlOut);
                        } finally {
                            e.tickBulkQuotaBytes = 0;
                        }
                        e.drrDeficit = Math.max(-DRR_QUANTUM_BYTES, e.drrDeficit - e.tickEmittedBytes);
                    } else {
                        e.streamFec.tick(now, e.fecWireOut, e.fecCtrlOut);
                    }
                    if (sharedCc != null) {
                        e.kcpEngine.coordinateBdpWindow(deliveryRate, effectiveSrtt, now);
                    } else {
                        e.kcpEngine.coordinateBdpWindow(0.0, e.kcpEngine.kcp().srtt(), now);
                    }
                    boolean shouldBeWritable = isStreamWritableInternal(e);
                    if (e.channel.isStreamWritableFlag() != shouldBeWritable
                            || (e.channel.isClosingGracefully() && shouldBeWritable)) {
                        e.channel.onStreamWritabilityChanged(shouldBeWritable);
                    }
                    e.channel.checkCloseDrain();
                }
                tickStreamsScratch.clear();
            }
        }
        // 2. Tick datagram flow FEC timers & fragment reassembly expiration
        if (!flows.isEmpty()) {
            for (DatagramFlowEntry f : flows.values()) {
                if (!f.closed) {
                    if (pathState.isUdpDataPath()) {
                        f.datagramFec.tick(now, f.fecWireOut, f.fecCtrlOut);
                    }
                    if (f.wireAdapter instanceof org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) {
                        ((org.rx.net.transport.core.datagram.CoreDatagramWireAdapter) f.wireAdapter).expire();
                    }
                }
            }
        }
        // 3. Enforce hot-OPEN timeouts (UDP & TCP_ACTIVE) and retry unconfirmed client hot OPENs on UDP loss (idempotent via openId!)
        if (!serverRole && lifecycleState == LifecycleState.ACTIVE) {
            long openTimeoutMs = hotOpenTimeoutMillis();
            List<StreamEntry> timedOutStreams = null;
            for (StreamEntry e : streams.values()) {
                if (e.closed || e.openConfirmed || e.openSentMillis <= 0L) {
                    continue;
                }
                long start = e.openStartMillis > 0L ? e.openStartMillis : e.openSentMillis;
                boolean deadlineExpired = e.openDeadlineNanos != 0L && (e.openDeadlineNanos - System.nanoTime()) <= 0L;
                if (deadlineExpired || (now - start) >= openTimeoutMs) {
                    if (timedOutStreams == null) {
                        timedOutStreams = new ArrayList<>();
                    }
                    timedOutStreams.add(e);
                } else if (pathState.isUdpDataPath()
                        && (now - e.openSentMillis) >= openRetryDelayMillis(e.openRetries)
                        && e.openRetries < MAX_HOT_OPEN_RETRIES) {
                    e.openSentMillis = now;
                    e.openRetries++;
                    sendHotOpenRequest(e.openRequest, false);
                }
            }
            if (timedOutStreams != null) {
                for (StreamEntry e : timedOutStreams) {
                    streams.remove(e.streamId);
                    ChannelPromise p = e.openPromise;
                    e.openPromise = null;
                    e.closeResources();
                    if (p != null && !p.isDone()) {
                        p.tryFailure(new java.net.SocketTimeoutException("Native v4 STREAM_OPEN timed out id=" + e.streamId));
                    }
                    if (e.channel.isOpen()) {
                        e.channel.close();
                    }
                }
                if (streams.isEmpty() && flows.isEmpty()) {
                    awaitingPeerActivity = false;
                }
            }
            List<DatagramFlowEntry> timedOutFlows = null;
            for (DatagramFlowEntry f : flows.values()) {
                if (f.closed || f.openConfirmed || f.openSentMillis <= 0L) {
                    continue;
                }
                long start = f.openStartMillis > 0L ? f.openStartMillis : f.openSentMillis;
                if ((now - start) >= openTimeoutMs) {
                    if (timedOutFlows == null) {
                        timedOutFlows = new ArrayList<>();
                    }
                    timedOutFlows.add(f);
                } else if (pathState.isUdpDataPath()
                        && (now - f.openSentMillis) >= openRetryDelayMillis(f.openRetries)
                        && f.openRetries < MAX_HOT_OPEN_RETRIES) {
                    f.openSentMillis = now;
                    f.openRetries++;
                    sendHotOpenRequest(f.openRequest, true);
                }
            }
            if (timedOutFlows != null) {
                for (DatagramFlowEntry f : timedOutFlows) {
                    flows.remove(f.flowId);
                    CompletableFuture<DatagramFlowHandle> fut = f.openFuture;
                    f.openFuture = null;
                    f.closeResources();
                    if (fut != null && !fut.isDone()) {
                        fut.completeExceptionally(new java.net.SocketTimeoutException("Native v4 DATAGRAM_OPEN timed out id=" + f.flowId));
                    }
                }
                if (streams.isEmpty() && flows.isEmpty()) {
                    awaitingPeerActivity = false;
                }
            }
        }
        // 3b. Evict zombie TCP_ACTIVE session if fallback TCP died and UDP did not recover within bounded grace (S3)
        if (pathState == PathState.TCP_ACTIVE && tcpLostSinceMillis >= 0L
                && (fallbackTcpChannel == null || !fallbackTcpChannel.isActive())
                && (now - tcpLostSinceMillis) >= tcpLostGraceMillis()) {
            failAllPendingAndClose(new IOException("Fallback TCP closed while in TCP_ACTIVE without UDP recovery"));
            return;
        }
        // 4. Drain shared UDP pacing scheduler & wake streams if bulk backpressure cleared
        drainPacingAndNotify(now);

        // 5. Switch retry & path health monitoring
        if (switchPhase != SWITCH_PHASE_NONE && !serverRole && nextSwitchRetryMillis > 0L && now >= nextSwitchRetryMillis) {
            if (switchAttempts >= MAX_SWITCH_ATTEMPTS) {
                abortSwitchTo(pendingTargetPath == UdpFirstProtocol.PATH_TCP ? PathState.UDP_SUSPECT : PathState.TCP_ACTIVE);
            } else if (switchPhase == SWITCH_PHASE_PREPARE) {
                sendSwitchPrepare(now);
            } else if (switchPhase == SWITCH_PHASE_COMMITTING) {
                sendSwitchCommit(now);
            }
        }
        if (!serverRole && lifecycleState == LifecycleState.ACTIVE && !pathState.isSwitching()) {
            boolean hasActivity = hasActiveTrafficOrUnacked(now);
            if (controlPolicy != null && pathState.isUdpDataPath()) {
                health.updateActivity(now, hasActivity);
            }
            if (pathState.isUdpDataPath() && hasActivity) {
                if (udpPrimaryChannel == null && controlPolicy != null) {
                    initiatePathSwitch(UdpFirstProtocol.PATH_TCP, now, "udp-carrier-lost");
                } else if (health.shouldFallbackToTcp(now, true)) {
                    initiatePathSwitch(UdpFirstProtocol.PATH_TCP, now, "udp-dead-timeout");
                } else {
                    if (health.shouldSendActiveProbe(now, true)) {
                        lastActiveProbeSentAtMillis = now;
                        sendProbe(health.recordActiveProbeSent(now));
                    }
                    if (health.shouldEnterSuspect(now, true)) {
                        pathState = PathState.UDP_SUSPECT;
                    }
                }
            } else if (pathState == PathState.TCP_ACTIVE) {
                if (udpPrimaryChannel == null && controlPolicy != null && config != null && !config.udpCarrierDisabled) {
                    scheduleUdpRebuild();
                } else if (udpPrimaryChannel != null && health.shouldSendTcpRecoveryProbe(now)) {
                    sendProbe(health.recordTcpRecoveryProbeSent(now));
                }
            }
        }
    }

    // ---- GOAWAY & Lifecycle Cleanup ----

    public void sendGoAwayAndDrain(int reasonCode) {
        Runnable task = () -> {
            if (closed || lifecycleState == LifecycleState.DRAINING) {
                return;
            }
            lifecycleState = LifecycleState.DRAINING;
            if (packetAuth != null) {
                ByteBuf body = ByteBufAllocator.DEFAULT.ioBuffer(12);
                try {
                    body.writeInt(lastAcceptedStreamId);
                    body.writeInt(lastAcceptedFlowId);
                    body.writeInt(reasonCode);
                    sendControlPacket(NativeProtocol.PKT_GOAWAY, activeEpoch, body, true);
                } finally {
                    body.release();
                }
            }
            if (streams.isEmpty() && flows.isEmpty()) {
                closeInternal();
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    public void close() {
        if (sessionLoop.inEventLoop()) {
            closeInternal();
        } else {
            try {
                sessionLoop.execute(this::closeInternal);
            } catch (RuntimeException ignored) {
                closeInternal();
            }
        }
    }

    public void closeAndWait(long timeoutMillis) {
        if (sessionLoop.inEventLoop()) {
            closeInternal();
            return;
        }
        try {
            sessionLoop.submit(this::closeInternal).await(Math.max(50L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            closeInternal();
        }
    }

    private void failAllPendingAndClose(Throwable cause) {
        Throwable err = cause != null ? cause : new ClosedChannelException();
        for (StreamEntry e : new ArrayList<>(streams.values())) {
            if (e.openPromise != null && !e.openPromise.isDone()) {
                e.openPromise.tryFailure(err);
                e.openPromise = null;
            }
        }
        for (DatagramFlowEntry f : new ArrayList<>(flows.values())) {
            if (f.openFuture != null && !f.openFuture.isDone()) {
                f.openFuture.completeExceptionally(err);
                f.openFuture = null;
            }
        }
        PendingClientStreamOpen ps;
        while ((ps = queuedClientStreams.pollFirst()) != null) {
            ps.promise.tryFailure(err);
            ps.channel.close();
        }
        PendingClientFlowOpen pf;
        while ((pf = queuedClientFlows.pollFirst()) != null) {
            pf.future.completeExceptionally(err);
        }
        closeInternal();
    }

    private void closeInternal() {
        if (closed) {
            return;
        }
        closed = true;
        lifecycleState = LifecycleState.CLOSED;
        pathState = PathState.CLOSED;
        cancelOpenRetryTimer();
        cancelUdpRebuildTimer();
        cancelTickTimer();
        cancelPendingTcpBindTimeout();

        for (StreamEntry e : new ArrayList<>(streams.values())) {
            if (e.openPromise != null && !e.openPromise.isDone()) {
                e.openPromise.tryFailure(new ClosedChannelException());
            }
            e.closeResources();
            if (e.channel.isOpen()) {
                e.channel.close();
            }
        }
        streams.clear();

        for (DatagramFlowEntry f : new ArrayList<>(flows.values())) {
            if (f.openFuture != null && !f.openFuture.isDone()) {
                f.openFuture.completeExceptionally(new ClosedChannelException());
            }
            f.closeResources();
        }
        flows.clear();

        PendingClientStreamOpen ps;
        while ((ps = queuedClientStreams.pollFirst()) != null) {
            ps.promise.tryFailure(new ClosedChannelException());
            ps.channel.close();
        }
        PendingClientFlowOpen pf;
        while ((pf = queuedClientFlows.pollFirst()) != null) {
            pf.future.completeExceptionally(new ClosedChannelException());
        }

        if (DiagnosticMetrics.isEnabled()) {
            pacingScheduler.recordDiagnostics(diagnosticTags());
        }
        pacingScheduler.close();
        sessionBudgetSlice.releaseAll();

        if (!serverRole) {
            closeActiveUdpCarrier();
        } else {
            udpPrimaryChannel = null;
        }
        closeChannelQuietly(udpPreviousChannel);
        udpPreviousChannel = null;
        udpPreviousChannelExpireMillis = 0L;
        closeChannelQuietly(pendingInitialTcpChannel);
        pendingInitialTcpChannel = null;
        closeChannelQuietly(pendingFallbackTcpChannel);
        pendingFallbackTcpChannel = null;
        closeChannelQuietly(fallbackTcpChannel);
        fallbackTcpChannel = null;

        Arrays.fill(authSecret, (byte) 0);
        Runnable cb = onClosedCallback;
        onClosedCallback = null;
        if (cb != null) {
            cb.run();
        }
    }

    private static void closeChannelQuietly(Channel ch) {
        if (ch != null && ch.isOpen()) {
            ch.close();
        }
    }

    private void cancelPendingTcpBindTimeout() {
        ScheduledFuture<?> t = pendingTcpBindTimeout;
        if (t != null) {
            pendingTcpBindTimeout = null;
            t.cancel(false);
        }
    }

    private void failPendingTcpBind(Channel candidate, Throwable cause) {
        if (candidate != null && candidate == pendingFallbackTcpChannel) {
            cancelPendingTcpBindTimeout();
            TcpPath.ConnectCallback cb = pendingTcpBindCallback;
            pendingFallbackTcpChannel = null;
            pendingTcpBindChallenge = null;
            pendingTcpBindEpoch = 0;
            pendingTcpBindCallback = null;
            tcpDialInFlight = false;
            closeChannelQuietly(candidate);
            if (cb != null) {
                cb.onFailed(cause != null ? cause : new IOException("Native v4 TCP_BIND failed"));
            }
        }
    }

    private void dialRawTcpChannel(Consumer<Channel> onConnected, Consumer<Throwable> onFailed) {
        if (closed || config == null) {
            onFailed.accept(new ClosedChannelException());
            return;
        }
        long remainingMs = lifecycleState == LifecycleState.CONNECTING
                ? remainingColdConnectMillis()
                : config.connectTimeoutMillis;
        if (controlPolicy != null && remainingMs <= 0L) {
            onFailed.accept(new java.util.concurrent.TimeoutException("Native v4 TCP dial deadline exceeded"));
            return;
        }
        final int effectiveConnectTimeoutMs = (int) Math.max(controlPolicy == null ? 200L : 1L, Math.min(config.connectTimeoutMillis, remainingMs));
        final InetSocketAddress dst = config.tcpServerEndpoint;
        org.rx.net.SocketConfig sc = socketSnapshot.socketConfig;
        Bootstrap b = Sockets.bootstrap(sessionLoop, sc, dst, ch -> {
            TransportPipeline.installPhysicalClientEgress(ch.pipeline(), config.egressConfig);
            if (carrierAdapter != null) {
                carrierAdapter.installTcp(ch, dst, effectiveConnectTimeoutMs);
            }
        });
        b.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, effectiveConnectTimeoutMs);
        if (tcpFallbackDialCount == 0) {
            firstTcpDialNanos = System.nanoTime();
        }
        tcpFallbackDialCount++;
        b.connect(dst).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                onFailed.accept(f.cause() != null ? f.cause() : new IOException("Native v4 fallback TCP connect failed"));
                return;
            }
            Channel ch = f.channel();
            if (closed) {
                ch.close();
                onFailed.accept(new ClosedChannelException());
                return;
            }
            onConnected.accept(ch);
        });
    }

    public static void installFallbackTcpHandlers(Channel tcpChannel, MultiplexTransportSession session) {
        ChannelPipeline p = tcpChannel.pipeline();
        if (p.get(TCP_LEN_DEC) == null) {
            p.addLast(TCP_LEN_DEC, new LengthFieldBasedFrameDecoder(MAX_TCP_FRAME + 2, 0, 2, 0, 2));
        }
        if (p.get(TCP_IN_HANDLER) == null) {
            p.addLast(TCP_IN_HANDLER, new TcpFallbackInboundHandler(session, tcpChannel));
        }
    }

    // ---- Inner Path Adapters & Netty Handlers ----

    private final class SessionUdpPath implements UdpPath {
        private Channel pendingFlushChannel;

        @Override
        public UdpCarrierMode carrierMode() {
            return carrierMode;
        }

        @Override
        public int wireMtu() {
            return negotiatedMtu;
        }

        @Override
        public boolean isActive() {
            if (closed) {
                return false;
            }
            Channel out = serverRole ? serverUdpReturnChannel : udpPrimaryChannel;
            return out != null && out.isActive();
        }

        @Override
        public boolean isWritable() {
            if (closed) {
                return false;
            }
            Channel out = serverRole ? serverUdpReturnChannel : udpPrimaryChannel;
            return out != null && out.isActive() && out.isWritable();
        }

        @Override
        public boolean sendUdp(ByteBuf packet) {
            if (closed) {
                packet.release();
                return false;
            }
            if (packet.readableBytes() > negotiatedMtu) {
                mtuDropCount++;
                packet.release();
                return false;
            }
            Channel out = serverRole ? serverUdpReturnChannel : udpPrimaryChannel;
            InetSocketAddress dst = udpPeerPrimary;
            if (out == null || !out.isActive() || dst == null) {
                packet.release();
                return false;
            }
            nettyWriteCount++;
            if (eventBatchDepth > 0 || pacingScheduler.isDraining()) {
                if (pendingFlushChannel != null && pendingFlushChannel != out && pendingFlushChannel.isActive()) {
                    pendingFlushChannel.flush();
                    nettyFlushCount++;
                }
                out.write(new DatagramPacket(packet, dst), out.voidPromise());
                pendingFlushChannel = out;
            } else {
                if (pendingFlushChannel != null && pendingFlushChannel != out && pendingFlushChannel.isActive()) {
                    pendingFlushChannel.flush();
                    nettyFlushCount++;
                    pendingFlushChannel = null;
                }
                out.writeAndFlush(new DatagramPacket(packet, dst), out.voidPromise());
                nettyFlushCount++;
                if (pendingFlushChannel == out) {
                    pendingFlushChannel = null;
                }
            }
            return true;
        }

        @Override
        public void flushUdp() {
            Channel ch = pendingFlushChannel;
            if (ch != null) {
                pendingFlushChannel = null;
                if (ch.isActive()) {
                    ch.flush();
                    nettyFlushCount++;
                }
            }
        }
    }

    private final class SessionTcpPath implements TcpPath {
        @Override
        public boolean isConnected() {
            Channel ch = fallbackTcpChannel;
            return ch != null && ch.isActive();
        }

        @Override
        public boolean isWritable() {
            Channel ch = fallbackTcpChannel;
            return ch != null && ch.isActive() && ch.isWritable();
        }

        @Override
        public void setAutoRead(boolean autoRead) {
            Channel ch = fallbackTcpChannel;
            if (ch != null && ch.isOpen()) {
                ch.config().setAutoRead(autoRead);
            }
        }

        @Override
        public void connect(ConnectCallback callback) {
            if (closed) {
                callback.onFailed(new ClosedChannelException());
                return;
            }
            if (isConnected()) {
                callback.onConnected();
                return;
            }
            if (serverRole || serverNonce == null || tcpDialInFlight) {
                callback.onFailed(new IllegalStateException("Cannot dial Native v4 fallback TCP"));
                return;
            }
            tcpDialInFlight = true;
            dialRawTcpChannel(ch -> {
                if (closed) {
                    tcpDialInFlight = false;
                    ch.close();
                    callback.onFailed(new ClosedChannelException());
                    return;
                }
                int bindEpoch = Math.max(1, pendingEpoch > activeEpoch ? pendingEpoch : activeEpoch + 1);
                byte[] challenge = new byte[NativeProtocol.BIND_CHALLENGE_BYTES];
                SECURE_RANDOM.nextBytes(challenge);
                pendingFallbackTcpChannel = ch;
                pendingTcpBindChallenge = challenge;
                pendingTcpBindEpoch = bindEpoch;
                pendingTcpBindCallback = callback;
                long ackTimeout = Math.max(1_500L, config.connectTimeoutMillis);
                pendingTcpBindTimeout = sessionLoop.schedule(
                        () -> failPendingTcpBind(ch, new IOException("Timed out waiting for Native v4 TCP_BIND_ACK")),
                        ackTimeout, TimeUnit.MILLISECONDS);
                installFallbackTcpHandlers(ch, MultiplexTransportSession.this);
                UdpFirstProtocol.TcpBind bind = new UdpFirstProtocol.TcpBind(
                        sessionId, bindEpoch, clientNonce, challenge, peerId);
                ByteBuf preface = NativeProtocol.encodeTcpBind(ch.alloc(), bind, serverNonce, authSecret);
                ch.writeAndFlush(preface).addListener((ChannelFutureListener) wf -> {
                    if (!wf.isSuccess()) {
                        failPendingTcpBind(ch, wf.cause());
                    }
                });
            }, err -> {
                tcpDialInFlight = false;
                callback.onFailed(err);
            });
        }

        @Override
        public boolean sendTcpFrame(ByteBuf frame) {
            Channel ch = fallbackTcpChannel;
            if (closed || ch == null || !ch.isActive()) {
                frame.release();
                return false;
            }
            int len = frame.readableBytes();
            if (len > MAX_TCP_FRAME) {
                frame.release();
                return false;
            }
            ByteBuf framed = ch.alloc().ioBuffer(2 + len, 2 + len);
            framed.writeShort(len);
            framed.writeBytes(frame);
            frame.release();
            ch.writeAndFlush(framed);
            return true;
        }

        @Override
        public void disconnect() {
            Channel ch = fallbackTcpChannel;
            fallbackTcpChannel = null;
            if (ch != null && ch.isOpen()) {
                tcpFallbackCloseCount++;
                ch.close();
            }
        }
    }

    private final class ClientUdpInboundHandler extends SimpleChannelInboundHandler<DatagramPacket> {
        private boolean readBurstActive;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
            if (closed) {
                return;
            }
            ByteBuf content = packet.content();
            if (lifecycleState == LifecycleState.CONNECTING) {
                if (udpAttemptInvalidated) {
                    return;
                }
                NativeProtocol.SessionAck ack = NativeProtocol.decodeAndVerifySessionAck(content, clientNonce, authSecret);
                if (ack != null) {
                    completeClientSessionAck(ack, false);
                }
                return;
            }
            if (!readBurstActive) {
                readBurstActive = true;
                beginEventBatch();
            }
            handleUdpPacketOnLoop(ctx.channel(), packet.sender(), content.retain());
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            if (readBurstActive) {
                readBurstActive = false;
                endEventBatch();
            }
            super.channelReadComplete(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            if (readBurstActive) {
                readBurstActive = false;
                endEventBatch();
            }
            if (!closed && controlPolicy != null && ctx.channel() == udpPrimaryChannel) {
                closeActiveUdpCarrier();
                if (lifecycleState == LifecycleState.ACTIVE) {
                    long now = clockMillis.getAsLong();
                    if (pathState.isUdpDataPath() && hasActiveTrafficOrUnacked(now)) {
                        initiatePathSwitch(UdpFirstProtocol.PATH_TCP, now, "udp-carrier-lost");
                    } else {
                        scheduleUdpRebuild();
                    }
                }
            }
            super.channelInactive(ctx);
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            if (!closed && ctx.channel() == udpPrimaryChannel) {
                if (ctx.channel().isWritable()) {
                    drainPacingAndNotify(clockMillis.getAsLong());
                }
                notifyAllStreamsWritability();
                rescheduleTick();
            }
            super.channelWritabilityChanged(ctx);
        }
    }

    private static final class TcpFallbackInboundHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private final MultiplexTransportSession session;
        private final Channel tcpChannel;

        TcpFallbackInboundHandler(MultiplexTransportSession session, Channel tcpChannel) {
            this.session = session;
            this.tcpChannel = tcpChannel;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            ByteBuf retained = msg.retain();
            if (session.sessionLoop.inEventLoop()) {
                session.handleFallbackTcpFrameOnLoop(tcpChannel, retained);
            } else {
                try {
                    session.sessionLoop.execute(() -> session.handleFallbackTcpFrameOnLoop(tcpChannel, retained));
                } catch (RuntimeException rejected) {
                    retained.release();
                }
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            Runnable task = () -> {
                if (!session.closed && tcpChannel == session.fallbackTcpChannel) {
                    session.notifyAllStreamsWritability();
                }
            };
            if (session.sessionLoop.inEventLoop()) {
                task.run();
            } else {
                session.sessionLoop.execute(task);
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            Runnable task = () -> {
                if (session.closed) {
                    return;
                }
                if (tcpChannel == session.pendingFallbackTcpChannel) {
                    session.failPendingTcpBind(tcpChannel, new IOException("Candidate TCP closed before TCP_BIND_ACK"));
                    return;
                }
                if (tcpChannel == session.pendingInitialTcpChannel) {
                    session.pendingInitialTcpChannel = null;
                    if (session.lifecycleState == LifecycleState.CONNECTING) {
                        session.failAllPendingAndClose(new IOException("Initial TCP closed before SESSION_ACK"));
                    }
                    return;
                }
                if (tcpChannel != session.fallbackTcpChannel) {
                    // Stale/retired TCP socket closing while on healthy UDP MUST NOT disturb the session!
                    return;
                }
                session.fallbackTcpChannel = null;
                if (session.pathState == PathState.TCP_ACTIVE) {
                    long now = session.clockMillis.getAsLong();
                    if (session.streams.isEmpty() && session.flows.isEmpty()) {
                        session.failAllPendingAndClose(new IOException("Fallback TCP closed while idle in TCP_ACTIVE"));
                        return;
                    }
                    if (session.tcpLostSinceMillis < 0L) {
                        session.tcpLostSinceMillis = now;
                    }
                    if (!session.serverRole) {
                        session.health.scheduleImmediateRecoveryProbe(now);
                    }
                    session.rescheduleTick();
                }
            };
            if (session.sessionLoop.inEventLoop()) {
                task.run();
            } else {
                session.sessionLoop.execute(task);
            }
            super.channelInactive(ctx);
        }
    }

    // ---- Helpers ----

    private long hotOpenTimeoutMillis() {
        long override = Long.getLong("app.rss.native.openTimeoutMillis", -1L);
        if (override > 0L) {
            return Math.max(200L, override);
        }
        long cfg = config != null ? config.connectTimeoutMillis : 8_000L;
        if (controlPolicy != null) {
            return Math.max(500L, Math.min(30_000L, cfg));
        }
        return Math.max(5_000L, Math.min(30_000L, cfg));
    }

    private static long tcpLostGraceMillis() {
        return Math.max(200L, Long.getLong("app.rss.native.tcpLostGraceMillis", TCP_LOST_GRACE_MILLIS));
    }

    /** P06a: Safe outer UDP payload ceiling for udp2raw FakeTCP+HMAC over 1492/1500 IPv4/IPv6 WAN paths. */
    static final int UDP2RAW_SAFE_WIRE_MTU_CAP = 1360;

    int effectiveWireMtu() {
        return computeEffectiveWireMtu(negotiatedMtu, carrierMode);
    }

    static int computeEffectiveWireMtu(int negotiatedMtu, UdpCarrierMode carrierMode) {
        if (carrierMode == UdpCarrierMode.UDP2RAW && negotiatedMtu > UDP2RAW_SAFE_WIRE_MTU_CAP) {
            return UDP2RAW_SAFE_WIRE_MTU_CAP;
        }
        return negotiatedMtu;
    }

    private int configureFecPayloadLimit(FecEngine fec, boolean datagram) {
        int available = effectiveWireMtu() - NativeProtocol.ENVELOPE_OVERHEAD_BYTES
                - NativeProtocol.STREAM_PREFIX_BYTES - fec.maxOverheadBytes();
        int limit = datagram ? Math.max(128, available)
                : Math.max(KcpCore.IKCP_OVERHEAD + 64, Math.min(1380, available));
        fec.updateMaxPayloadBytes(limit);
        return limit;
    }

    private static int defaultDatagramTtlMillis(RssProfile profile) {
        if (profile == RssProfile.GAME_FEC || profile == RssProfile.GAME_REPLICATION) {
            return 150;
        }
        return profile == RssProfile.WEAK ? 1000 : 500;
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
}
