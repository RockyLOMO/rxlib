package org.rx.net.rss.tcp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.fec.ReedSolomonFecEngine;
import org.rx.net.transport.core.fec.ReplicationFecEngine;
import org.rx.net.transport.core.fec.RsFecProfile;
import org.rx.net.transport.core.fec.XorFecEngine;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.StreamFrameCodec;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * UDP-first reliable byte stream for enhanced RSS profiles ({@code daily}, {@code weak},
 * {@code game-fec}, {@code game-replication}) backed by vendored MIT KCP, profile-matched FEC/replication,
 * and a mutually exclusive epoch-guarded path state machine ({@link TransportPathManager}).
 *
 * <p>Hard invariants (§4, §5):
 * <ul>
 *   <li>Zero parallel TCP repair lane, zero bulk overflow to TCP, zero isolated-tail TCP probing.</li>
 *   <li>While UDP receives authenticated responses, {@code tcpBusinessBytes == 0}; high loss, high RTT,
 *       window full, KCP timeout, or FEC failures NEVER trigger TCP fallback (backpressure instead).</li>
 *   <li>TCP fallback occurs ONLY on sustained dead UDP ({@code udpDeadTimeoutMillis} in {@code [10000, 30000]},
 *       default {@code 20000ms}) or deterministic unrecoverable local UDP unavailability.</li>
 *   <li>Recovery back to UDP requires 2 consecutive independent authenticated challenge-response probes.</li>
 * </ul>
 * Confined to one Netty {@code EventLoop}.
 * </p>
 */
public final class AdaptiveTcpStream implements AutoCloseable {
    public static final int DAILY = RssProfile.DAILY_ID;
    public static final int WEAK = RssProfile.WEAK_ID;
    public static final int GAME_FEC = RssProfile.GAME_FEC_ID;
    public static final int GAME_REPLICATION = RssProfile.GAME_REPLICATION_ID;
    /** Legacy constant alias kept for source compatibility with tests; maps to {@link #GAME_REPLICATION}. */
    public static final int GAME = RssProfile.GAME_REPLICATION_ID;

    public static final int MAX_UDP_FRAME = AdaptiveUdpPort.MAX_FRAME_BYTES;
    public static final int MAX_TCP_FRAME = StreamFrameCodec.MAX_CHUNK_BYTES + 128;
    public static final int UDP_TAIL = 32;

    private static final byte[] FIXED_CLIENT_NONCE = "rxlib-adaptive-c-v3!".getBytes(StandardCharsets.US_ASCII); // 20B
    private static final byte[] FIXED_SERVER_NONCE = "rxlib-adaptive-s".getBytes(StandardCharsets.US_ASCII);     // 16B
    private static final byte[] DEFAULT_TEST_KEY = "rxlib-adaptive-default-test-key!".getBytes(StandardCharsets.US_ASCII);

    private final RssProfile policy;
    private final LongSupplier clockMillis;
    private final TransportPathManager manager;
    private final Runnable onWritabilityChanged;
    private final Consumer<PathState> onStateChanged;
    private final Runnable onRemoteFin;
    private final IntConsumer onReset;
    private final Consumer<Throwable> onFatalError;

    public static long configuredDeadTimeoutMillis() {
        long raw = Long.getLong("app.rss.udp.deadTimeoutMillis", PathHealthMonitor.DEFAULT_UDP_DEAD_TIMEOUT_MILLIS);
        return Math.max(PathHealthMonitor.MIN_UDP_DEAD_TIMEOUT_MILLIS,
                Math.min(PathHealthMonitor.MAX_UDP_DEAD_TIMEOUT_MILLIS, raw));
    }

    public static long configuredProbeIntervalMillis() {
        long raw = Long.getLong("app.rss.udp.probeIntervalMillis", PathHealthMonitor.DEFAULT_ACTIVE_PROBE_INTERVAL_MILLIS);
        return Math.max(PathHealthMonitor.MIN_ACTIVE_PROBE_INTERVAL_MILLIS,
                Math.min(PathHealthMonitor.MAX_ACTIVE_PROBE_INTERVAL_MILLIS, raw));
    }

    public static PathHealthMonitor defaultHealthMonitor() {
        return new PathHealthMonitor(configuredDeadTimeoutMillis(), configuredProbeIntervalMillis(), new Random());
    }

    /** Convenience constructor for unit tests with default test key and client role. */
    public AdaptiveTcpStream(ByteBufAllocator alloc, Consumer<ByteBuf> tcpOut, Consumer<ByteBuf> udpOut,
                             Consumer<ByteBuf> deliver, LongSupplier nanoClock, int profile) {
        this(alloc, tcpOut, udpOut, deliver, nanoClock, profile, MAX_UDP_FRAME, false,
                1L, DEFAULT_TEST_KEY, UdpCarrierMode.DIRECT, false, null, null, null);
    }

    /** Convenience constructor for unit tests specifying client/server role. */
    public AdaptiveTcpStream(ByteBufAllocator alloc, Consumer<ByteBuf> tcpOut, Consumer<ByteBuf> udpOut,
                             Consumer<ByteBuf> deliver, LongSupplier nanoClock, int profile, boolean serverRole) {
        this(alloc, tcpOut, udpOut, deliver, nanoClock, profile, MAX_UDP_FRAME, serverRole,
                1L, DEFAULT_TEST_KEY, UdpCarrierMode.DIRECT, false, null, null, null);
    }

    /** Full production & test constructor. */
    public AdaptiveTcpStream(ByteBufAllocator alloc,
                             Consumer<ByteBuf> tcpOut,
                             Consumer<ByteBuf> udpOut,
                             Consumer<ByteBuf> deliver,
                             LongSupplier nanoClock,
                             int profile,
                             int maxUdpFrame,
                             boolean serverRole,
                             long sessionId,
                             byte[] sessionKey,
                             UdpCarrierMode carrierMode,
                             boolean deferredTcpOnly,
                             PathHealthMonitor health,
                             Runnable onWritabilityChanged,
                             Consumer<PathState> onStateChanged) {
        this(alloc, tcpOut, null, null, udpOut, deliver, nanoClock, profile, maxUdpFrame,
                serverRole, sessionId, sessionKey, carrierMode, deferredTcpOnly, health,
                RecoveryMemoryBudget.GLOBAL, onWritabilityChanged, onStateChanged);
    }

    /** Extended constructor with explicit TCP writability/autoRead hooks and isolated memory budget. */
    public AdaptiveTcpStream(ByteBufAllocator alloc,
                             Consumer<ByteBuf> tcpOut,
                             BooleanSupplier tcpWritable,
                             Consumer<Boolean> tcpAutoRead,
                             Consumer<ByteBuf> udpOut,
                             Consumer<ByteBuf> deliver,
                             LongSupplier nanoClock,
                             int profile,
                             int maxUdpFrame,
                             boolean serverRole,
                             long sessionId,
                             byte[] sessionKey,
                             UdpCarrierMode carrierMode,
                             boolean deferredTcpOnly,
                             PathHealthMonitor health,
                             RecoveryMemoryBudget budget,
                             Runnable onWritabilityChanged,
                             Consumer<PathState> onStateChanged) {
        this(alloc, tcpOut, tcpWritable, tcpAutoRead, udpOut, deliver, nanoClock, profile, maxUdpFrame,
                serverRole, sessionId, sessionKey, carrierMode, deferredTcpOnly, health, budget,
                onWritabilityChanged, onStateChanged, null, null, null);
    }

    /** Full constructor including FIN / RESET / fatal lifecycle callbacks. */
    public AdaptiveTcpStream(ByteBufAllocator alloc,
                             Consumer<ByteBuf> tcpOut,
                             BooleanSupplier tcpWritable,
                             Consumer<Boolean> tcpAutoRead,
                             Consumer<ByteBuf> udpOut,
                             Consumer<ByteBuf> deliver,
                             LongSupplier nanoClock,
                             int profile,
                             int maxUdpFrame,
                             boolean serverRole,
                             long sessionId,
                             byte[] sessionKey,
                             UdpCarrierMode carrierMode,
                             boolean deferredTcpOnly,
                             PathHealthMonitor health,
                             RecoveryMemoryBudget budget,
                             Runnable onWritabilityChanged,
                             Consumer<PathState> onStateChanged,
                             Runnable onRemoteFin,
                             IntConsumer onReset,
                             Consumer<Throwable> onFatalError) {
        this.policy = RssProfile.negotiated(profile);
        ByteBufAllocator safeAlloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        LongSupplier safeNanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        this.clockMillis = () -> TimeUnit.NANOSECONDS.toMillis(safeNanoClock.getAsLong());
        this.onWritabilityChanged = onWritabilityChanged;
        this.onStateChanged = onStateChanged;
        this.onRemoteFin = onRemoteFin;
        this.onReset = onReset;
        this.onFatalError = onFatalError;

        RecoveryMemoryBudget effectiveBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        UdpCarrierMode effectiveCarrier = carrierMode == null ? UdpCarrierMode.DIRECT : carrierMode;
        long effectiveSessionId = sessionId == 0L ? 1L : sessionId;
        byte[] effectiveKey = (sessionKey == null || sessionKey.length == 0) ? DEFAULT_TEST_KEY : sessionKey;
        int effectiveWireMtu = Math.max(256, Math.min(MAX_UDP_FRAME, maxUdpFrame <= 0 ? MAX_UDP_FRAME : maxUdpFrame));

        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                effectiveKey, effectiveSessionId, policy.adaptiveId, effectiveCarrier,
                false, serverRole, FIXED_CLIENT_NONCE, FIXED_SERVER_NONCE);

        FecEngine streamFec = createStreamFec(policy, safeAlloc, this.clockMillis, nanoClock != null, effectiveBudget);
        KcpProfileParams kcpParams = KcpProfileParams.forProfile(policy);
        PathHealthMonitor effectiveHealth = health != null ? health : defaultHealthMonitor();

        UdpPath udpPath = new UdpPath() {
            @Override
            public UdpCarrierMode carrierMode() {
                return effectiveCarrier;
            }

            @Override
            public int wireMtu() {
                return effectiveWireMtu;
            }

            @Override
            public boolean sendUdp(ByteBuf packet) {
                if (udpOut == null) {
                    packet.release();
                    return false;
                }
                udpOut.accept(packet);
                return true;
            }

            @Override
            public void updateVerifiedPeer(InetSocketAddress newPeer) {
                // Handled by AdaptiveUdpPort outer authentication layer.
            }

            @Override
            public void close() {
                // Owned by AdaptiveTcpHandler.
            }
        };

        TcpPath tcpPath = new TcpPath() {
            @Override
            public boolean isConnected() {
                return tcpOut != null;
            }

            @Override
            public boolean isWritable() {
                return tcpOut != null && (tcpWritable == null || tcpWritable.getAsBoolean());
            }

            @Override
            public void setAutoRead(boolean autoRead) {
                if (tcpAutoRead != null) {
                    tcpAutoRead.accept(autoRead);
                }
            }

            @Override
            public void connect(ConnectCallback callback) {
                if (tcpOut != null) {
                    callback.onConnected();
                } else {
                    callback.onFailed(new IllegalStateException("TCP fallback path unavailable"));
                }
            }

            @Override
            public boolean sendTcpFrame(ByteBuf frame) {
                if (tcpOut == null) {
                    frame.release();
                    return false;
                }
                tcpOut.accept(frame);
                return true;
            }

            @Override
            public void disconnect() {
                // Never close the underlying RSS/SOCKS5 TCP control channel when returning to UDP_ACTIVE.
            }

            @Override
            public void close() {
                // Owned by AdaptiveTcpHandler.
            }
        };

        TransportPathManager.Listener listener = new TransportPathManager.Listener() {
            @Override
            public void onStreamData(ByteBuf data) {
                deliver.accept(data);
            }

            @Override
            public void onStreamRemoteFin() {
                if (AdaptiveTcpStream.this.onRemoteFin != null) {
                    AdaptiveTcpStream.this.onRemoteFin.run();
                }
            }

            @Override
            public void onStreamReset(int reasonCode) {
                if (AdaptiveTcpStream.this.onReset != null) {
                    AdaptiveTcpStream.this.onReset.accept(reasonCode);
                }
            }

            @Override
            public void onStateChanged(PathState previous, PathState current, int epoch, String reason) {
                if (AdaptiveTcpStream.this.onStateChanged != null) {
                    AdaptiveTcpStream.this.onStateChanged.accept(current);
                }
            }

            @Override
            public void onWritabilityChanged(boolean writable) {
                if (AdaptiveTcpStream.this.onWritabilityChanged != null) {
                    AdaptiveTcpStream.this.onWritabilityChanged.run();
                }
            }

            @Override
            public void onFatalError(Throwable cause) {
                if (AdaptiveTcpStream.this.onFatalError != null) {
                    AdaptiveTcpStream.this.onFatalError.accept(cause);
                }
            }
        };

        int conv = (int) (effectiveSessionId ^ (effectiveSessionId >>> 32));
        if (conv == 0) {
            conv = 1;
        }
        this.manager = new TransportPathManager(
                serverRole,
                policy.adaptiveId,
                policy.configName,
                effectiveCarrier,
                effectiveSessionId,
                conv,
                kcpParams,
                auth,
                streamFec,
                new NoopFecEngine(safeAlloc),
                udpPath,
                tcpPath,
                effectiveHealth,
                listener,
                safeAlloc,
                effectiveBudget,
                this.clockMillis,
                new Random()
        );
        if (deferredTcpOnly) {
            this.manager.startInDeferredTcpMode();
        }
    }

    static FecEngine createStreamFec(RssProfile profile, ByteBufAllocator alloc,
                                     LongSupplier msClock, boolean customClock,
                                     RecoveryMemoryBudget budget) {
        switch (profile) {
            case DAILY:
                return new XorFecEngine(alloc, msClock, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES);
            case WEAK:
                return new ReedSolomonFecEngine(alloc, RsFecProfile.weakAdaptive(), msClock, budget);
            case GAME_FEC:
                return new ReedSolomonFecEngine(alloc, RsFecProfile.gameFec2x4(), msClock, budget);
            case GAME_REPLICATION:
                return new ReplicationFecEngine(alloc, customClock ? msClock : null,
                        UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES, 1, null);
            default:
                return new NoopFecEngine(alloc);
        }
    }

    static FecEngine createDatagramFec(RssProfile profile, ByteBufAllocator alloc,
                                       LongSupplier msClock, boolean customClock,
                                       RecoveryMemoryBudget budget) {
        return createStreamFec(profile, alloc, msClock, customClock, budget);
    }

    public RssProfile profile() {
        return policy;
    }

    public TransportPathManager pathManager() {
        return manager;
    }

    public PathState pathState() {
        return manager.state();
    }

    public boolean usingUdp() {
        return manager.state().isUdpDataPath();
    }

    public boolean isWritable() {
        return manager.isWritable();
    }

    /** Writes as many bytes as accepted by the active path (zero TCP overflow while on UDP). Does not release {@code bytes}. */
    public int write(ByteBuf bytes) {
        return manager.writeStream(bytes);
    }

    public int writePreReserved(ByteBuf bytes) {
        return manager.writeStreamPreReserved(bytes);
    }

    public RecoveryMemoryBudget.Slice memorySlice() {
        return manager.memorySlice();
    }

    public void setInboundPaused(boolean paused) {
        manager.setInboundPaused(paused);
    }

    public void onTcpWritabilityChanged() {
        manager.onTcpWritabilityChanged();
    }

    public void setBudgetWakeup(Runnable wakeup) {
        manager.setBudgetWakeup(wakeup);
    }

    public void onBudgetAvailable() {
        manager.onBudgetAvailable();
    }

    public void flush() {
        manager.flushStreamNow();
    }

    public void shutdownOutput() {
        manager.shutdownStreamOutput();
    }

    public boolean isOutputDrained() {
        return manager.isOutputDrained();
    }

    public boolean hasPendingOutbound() {
        return manager.hasPendingOutbound();
    }

    public long txNextOffset() {
        return manager.resumeBuffer().txNextOffset();
    }

    public long txConfirmedOffset() {
        return manager.resumeBuffer().txConfirmedOffset();
    }

    public void udp(ByteBuf frame) {
        manager.onUdpPacket(frame, null);
    }

    public void tcp(ByteBuf frame) {
        manager.onTcpFrame(frame);
    }

    public void tick() {
        manager.tick(clockMillis.getAsLong());
    }

    public long nextDelayMillis() {
        return manager.nextDelayMillis(clockMillis.getAsLong());
    }

    public void sendInitialUdpProbe() {
        manager.sendInitialUdpProbe();
    }

    public void onUdpPathAttached() {
        manager.notifyUdpPathAttached();
    }

    public void onDeterministicUdpUnavailable(String reason) {
        manager.onDeterministicUdpUnavailable(reason);
    }

    public void onTransientUdpCarrierFailure(String reason) {
        manager.onTransientUdpCarrierFailure(reason);
    }

    public void onTcpDisconnected(Throwable cause) {
        manager.onTcpDisconnected(cause);
    }

    public void reset(int reasonCode) {
        manager.resetStream(reasonCode);
    }

    @Override
    public void close() {
        manager.close();
    }
}
