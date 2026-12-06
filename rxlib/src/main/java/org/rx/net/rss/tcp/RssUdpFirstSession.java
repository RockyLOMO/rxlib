package org.rx.net.rss.tcp;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandRequest;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.handler.codec.socksx.v5.Socks5ClientEncoder;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponseDecoder;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import io.netty.handler.codec.socksx.v5.Socks5CommandType;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.util.NetUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressCodec;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.rss.RssUdpMtuBudget;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.socks.RssSocksCarrier;
import org.rx.net.socks.SocksConfig;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.transport.core.TransportPipeline;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnsupportedAddressTypeException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Independent UDP-first RSS session (Item 01) managing a logical {@link RssUdpFirstChannel}
 * without any pre-built TCP socket dependency.
 *
 * <p>Key properties:
 * <ul>
 *   <li>Client starts in {@code UDP_CONNECTING} with zero TCP sockets, performs 1-RTT authenticated
 *       {@code PKT_HELLO}/{@code PKT_HELLO_ACK} directly over UDP, and immediately enters {@code UDP_ACTIVE}.</li>
 *   <li>On-demand native TCP sockets are dialed strictly when UDP is confirmed dead for
 *       {@code udpDeadTimeoutMillis} (or deterministic local UDP failure), and are genuinely closed via
 *       {@link TcpPath#disconnect()} once UDP recovers after 2 consecutive authenticated challenges.</li>
 *   <li>Closing an old/stale TCP socket while on {@code UDP_ACTIVE} or {@code UDP_SUSPECT} NEVER tears down
 *       the logical session.</li>
 *   <li>Supports both reliable TCP business streams ({@code datagramOnly = false}) and enhanced normal UDP
 *       sessions ({@code datagramOnly = true}) across all 4 enhanced profiles and all 3 carrier modes
 *       ({@code DIRECT}, {@code UDP_HOP}, {@code UDP2RAW}) plus nested {@link RssSocksCarrier}.</li>
 * </ul>
 * Confined to a single Netty IO {@link EventLoop}.
 * </p>
 */
@Slf4j
public final class RssUdpFirstSession {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long TICK_INTERVAL_MILLIS = 10L;
    private static final long[] HELLO_RETRY_SCHEDULE_MILLIS = {350L, 550L, 850L, 1_200L, 1_500L};
    private static final long HOP_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60L);
    private static final long UDP_REBUILD_INITIAL_BACKOFF_MILLIS = 5_000L;
    private static final long UDP_REBUILD_MAX_BACKOFF_MILLIS = 30_000L;

    private static final String SOCKS_ENC = "rssUdpFirstSocksEnc";
    private static final String SOCKS_DEC = "rssUdpFirstSocksDec";
    private static final String SOCKS_CONNECT = "rssUdpFirstSocksConnect";
    private static final String TCP_LEN_DEC = "rssUdpFirstTcpLen";
    private static final String TCP_IN_HANDLER = "rssUdpFirstTcpIn";

    private final EventLoop sessionLoop;
    private final boolean serverRole;
    private final boolean datagramOnly;
    private final SocksConfig config;
    private final AuthenticEndpoint serverEndpoint;
    private final UpstreamSupport upstreamSupport;
    private final InetSocketAddress targetDestination;
    private final RecoveryMemoryBudget memoryBudget;

    private final long sessionId;
    private final String peerId;
    private final byte[] authSecret;
    private final byte[] clientNonce;
    private byte[] serverNonce;
    private final RssProfile profile;
    private final UdpCarrierMode carrierMode;
    private int negotiatedMtu;
    private final int securityFlags;
    private final int compressionLevel;

    private final RssUdpFirstChannel logicalChannel;
    private final LongSupplier clockMillis = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());

    // Client-side handshake & connect state
    private ChannelPromise connectPromise;
    private Consumer<RssUdpFirstChannel> onHandshakeConnected;
    private boolean handshakeCompleted;
    private volatile boolean clientConfirmed;
    private long unconfirmedRxBytes;
    private boolean closedByPeer;
    private long unconfirmedTxBytes;
    private long connectStartMillis;
    private int helloAttempts;
    private long lastHelloSentMillis = -1L;
    private boolean initialTcpDialing;
    private Channel pendingInitialTcpChannel;
    private boolean udpSocketBound;
    private boolean udpUnavailableDeterministic;
    private ScheduledFuture<?> helloTimer;
    private ScheduledFuture<?> udpRebuildTimer;
    private long udpRebuildBackoffMillis = UDP_REBUILD_INITIAL_BACKOFF_MILLIS;

    // UDP transport channels & endpoints
    private final boolean fixedUdpTarget;
    private Channel udpPrimaryChannel;
    private Channel udpAliasChannel;
    private RssSocksCarrier udpPrimaryCarrier;
    private RssSocksCarrier udpAliasCarrier;
    private volatile InetSocketAddress udpPeerPrimary;
    private volatile InetSocketAddress udpPeerAlias;
    private Channel serverUdpReturnChannel;
    private final int serverPrimaryUdpPort;
    private final int serverAliasUdpPort;
    private long hopEpochStartNanos = System.nanoTime();

    // On-demand fallback TCP socket (null while UDP-only!) & T01 candidate staging
    private Channel fallbackTcpChannel;
    private boolean tcpDialInFlight;
    private Channel pendingFallbackTcpChannel;
    private byte[] pendingTcpBindChallenge;
    private int pendingTcpBindEpoch;
    private TcpPath.ConnectCallback pendingTcpBindCallback;
    private ScheduledFuture<?> pendingTcpBindTimeout;
    private int lastAcceptedTcpBindEpoch;
    private final java.util.Deque<byte[]> seenTcpBindChallenges = new java.util.ArrayDeque<>();
    private static final int MAX_SEEN_TCP_BIND_CHALLENGES = 16;

    // Core path manager & native datagram listener
    private TransportPathManager pathManager;
    private Consumer<ByteBuf> nativeDatagramListener;
    private Runnable onClosedCallback;
    private ScheduledFuture<?> tickTimer;
    private long armedTickDeadlineMillis = Long.MAX_VALUE;
    private long dynamicTickCount;
    private volatile boolean closed;

    // Metrics counters
    private volatile int tcpFallbackDialCount;
    private volatile int tcpFallbackCloseCount;

    /**
     * Initiates a client-side UDP-first RSS session (zero pre-built TCP sockets).
     *
     * @param sessionLoop       IO EventLoop compatible with DatagramChannel and SocketChannel
     * @param config            client SocksConfig with {@code isAdaptiveTcp() == true}
     * @param serverEndpoint    remote RSS server endpoint and credentials
     * @param upstreamSupport   optional upstream support for UDP endpoint overrides and health feedback
     * @param targetDestination final SOCKS5 CONNECT target (ignored when {@code datagramOnly == true})
     * @param datagramOnly      true for enhanced normal UDP sessions (R3), false for reliable TCP streams
     * @param preConnectInit    optional pipeline hook invoked on {@link RssUdpFirstChannel} before activation
     * @param onSocksConnected  optional callback invoked on {@code sessionLoop} once SOCKS5 CONNECT succeeds
     */
    public static ChannelFuture connectClient(EventLoop sessionLoop,
                                              SocksConfig config,
                                              AuthenticEndpoint serverEndpoint,
                                              UpstreamSupport upstreamSupport,
                                              InetSocketAddress targetDestination,
                                              boolean datagramOnly,
                                              Consumer<RssUdpFirstChannel> preConnectInit,
                                              Consumer<RssUdpFirstChannel> onSocksConnected) {
        return connectClient(sessionLoop, config, serverEndpoint, upstreamSupport, targetDestination,
                datagramOnly, RecoveryMemoryBudget.GLOBAL, preConnectInit, onSocksConnected);
    }

    public static ChannelFuture connectClient(EventLoop sessionLoop,
                                              SocksConfig config,
                                              AuthenticEndpoint serverEndpoint,
                                              UpstreamSupport upstreamSupport,
                                              InetSocketAddress targetDestination,
                                              boolean datagramOnly,
                                              RecoveryMemoryBudget budget,
                                              Consumer<RssUdpFirstChannel> preConnectInit,
                                              Consumer<RssUdpFirstChannel> onSocksConnected) {
        RssUdpFirstSession session;
        try {
            session = new RssUdpFirstSession(sessionLoop, config, serverEndpoint, upstreamSupport,
                    targetDestination, datagramOnly, budget, onSocksConnected);
        } catch (Throwable err) {
            RssUdpFirstChannel failedCh = new RssUdpFirstChannel(null,
                    serverEndpoint == null ? null : serverEndpoint.getConnectEndpoint());
            ChannelPromise failed = new DefaultChannelPromise(failedCh, sessionLoop);
            failed.tryFailure(err);
            return failed;
        }
        ChannelPromise promise = new DefaultChannelPromise(session.logicalChannel, sessionLoop);
        session.connectPromise = promise;
        Runnable startTask = () -> {
            if (promise.isDone()) {
                session.closeInternal();
                return;
            }
            if (preConnectInit != null) {
                try {
                    preConnectInit.accept(session.logicalChannel);
                } catch (Throwable err) {
                    session.failConnect(err);
                    return;
                }
            }
            session.startClientConnect();
        };
        if (sessionLoop.inEventLoop()) {
            startTask.run();
        } else {
            sessionLoop.execute(startTask);
        }
        return promise;
    }

    /**
     * Creates a server-side UDP-first session from an authenticated {@link UdpFirstProtocol.Hello}.
     * Must be called on {@code sessionLoop}.
     */
    public static RssUdpFirstSession createServer(EventLoop sessionLoop,
                                                  SocksConfig config,
                                                  UdpFirstProtocol.Hello hello,
                                                  byte[] authSecret,
                                                  Channel initialUdpChannel,
                                                  InetSocketAddress clientUdpAddress,
                                                  int serverPrimaryUdpPort,
                                                  int serverAliasUdpPort,
                                                  Channel initialFallbackTcp,
                                                  RecoveryMemoryBudget budget,
                                                  Consumer<RssUdpFirstChannel> channelConfigurer,
                                                  Runnable onClosed) {
        return new RssUdpFirstSession(sessionLoop, config, hello, authSecret,
                initialUdpChannel, clientUdpAddress, serverPrimaryUdpPort, serverAliasUdpPort,
                initialFallbackTcp, budget, channelConfigurer, onClosed);
    }

    // ---- Client constructor ----

    private RssUdpFirstSession(EventLoop sessionLoop,
                               SocksConfig config,
                               AuthenticEndpoint serverEndpoint,
                               UpstreamSupport upstreamSupport,
                               InetSocketAddress targetDestination,
                               boolean datagramOnly,
                               RecoveryMemoryBudget budget,
                               Consumer<RssUdpFirstChannel> onHandshakeConnected) {
        this.sessionLoop = sessionLoop;
        this.serverRole = false;
        this.datagramOnly = datagramOnly;
        this.config = config;
        this.serverEndpoint = serverEndpoint;
        this.upstreamSupport = upstreamSupport;
        this.targetDestination = targetDestination;
        this.memoryBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        this.onHandshakeConnected = onHandshakeConnected;

        if (config == null || serverEndpoint == null) {
            throw new IllegalArgumentException("config and serverEndpoint are required");
        }
        if (!datagramOnly && targetDestination == null) {
            throw new IllegalArgumentException("targetDestination is required for stream sessions");
        }

        boolean wantPsk = config.getTransportFlags() != null
                && config.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
        if (wantPsk && config.effectiveSecurityMode() == SecurityMode.NONE) {
            throw new IllegalStateException("Protected RSS UDP-first session cannot run with SecurityMode.NONE");
        }
        String rawUser = serverEndpoint.getUsername();
        this.peerId = rawUser == null ? "" : rawUser;
        String rawPwd = serverEndpoint.getPassword() != null
                ? serverEndpoint.getPassword() : config.getRssCoreAuthSecret();
        byte[] secret = wantPsk
                ? (config.getRssTcpPsk() != null ? config.getRssTcpPsk() : TransportCoreCarrier.configuredRssTcpPsk())
                : (rawPwd == null || rawPwd.isEmpty() ? null : rawPwd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (secret == null || secret.length == 0) {
            throw new IllegalStateException(wantPsk
                    ? "Missing RSS_TCP_AES_KEY for protected RSS UDP-first session"
                    : "RSS UDP-first session requires non-empty authentication secret (fail-closed)");
        }
        this.authSecret = Arrays.copyOf(secret, secret.length);

        int rawProfile = config.getAdaptiveProfile();
        this.profile = RssProfile.negotiated(rawProfile == 0 ? RssProfile.DAILY_ID : rawProfile);
        this.carrierMode = UdpCarrierMode.resolve(false, config.isUdpHop(), config.isUdp2raw());

        boolean useAead = wantPsk || config.effectiveSecurityMode() != SecurityMode.NONE;
        boolean wantCompress = config.getTransportFlags() != null
                && (config.getTransportFlags().has(TransportFlags.COMPRESS_READ)
                || config.getTransportFlags().has(TransportFlags.COMPRESS_WRITE));
        boolean wantDatagramLz4 = datagramOnly
                && (config.getDailyUdpFeatures() & org.rx.net.rss.udp.RssDatagramHandler.LZ4) != 0;
        this.compressionLevel = (wantCompress || wantDatagramLz4)
                ? Math.max(1, Math.min(9, config.getTcpCompressionLevel() > 0 ? config.getTcpCompressionLevel() : 3))
                : 0;
        int secFlags = 0;
        if (useAead) {
            secFlags |= UdpFirstProtocol.FLAG_AEAD;
        }
        if (wantCompress || wantDatagramLz4) {
            secFlags |= UdpFirstProtocol.FLAG_COMPRESS;
        }
        if (datagramOnly) {
            secFlags |= UdpFirstProtocol.FLAG_DATAGRAM_ONLY;
        }
        this.securityFlags = secFlags;

        int rawMtu = config.resolveDailyUdpMtu();
        if (rawMtu <= 0) {
            rawMtu = SocksConfig.DEFAULT_DAILY_UDP_MTU;
        }
        this.negotiatedMtu = RssUdpMtuBudget.negotiate(rawMtu, RssUdpMtuBudget.MAX_DATAGRAM);

        long sid;
        do {
            sid = SECURE_RANDOM.nextLong();
        } while (sid == 0L);
        this.sessionId = sid;
        this.clientNonce = new byte[UdpFirstProtocol.CLIENT_NONCE_BYTES];
        SECURE_RANDOM.nextBytes(this.clientNonce);
        this.serverNonce = null;

        InetSocketAddress explicitUdp = upstreamSupport == null ? null
                : datagramOnly
                ? (upstreamSupport.getUdpClient() != null ? upstreamSupport.getUdpClient() : upstreamSupport.getAdaptiveUdpClient())
                : (upstreamSupport.getAdaptiveUdpClient() != null ? upstreamSupport.getAdaptiveUdpClient() : upstreamSupport.getUdpClient());
        this.fixedUdpTarget = (carrierMode == UdpCarrierMode.UDP2RAW || (!config.isUdpHop() && explicitUdp != null))
                && explicitUdp != null;
        if (this.fixedUdpTarget) {
            this.udpPeerPrimary = explicitUdp;
            this.udpPeerAlias = explicitUdp;
        } else if (upstreamSupport != null && upstreamSupport.getUdpPort() > 0) {
            InetSocketAddress svr = serverEndpoint.requireEndpoint();
            InetSocketAddress target = svr.isUnresolved()
                    ? InetSocketAddress.createUnresolved(svr.getHostString(), upstreamSupport.getUdpPort())
                    : new InetSocketAddress(svr.getAddress(), upstreamSupport.getUdpPort());
            this.udpPeerPrimary = target;
            this.udpPeerAlias = target;
        } else {
            InetSocketAddress svr = serverEndpoint.requireEndpoint();
            this.udpPeerPrimary = svr;
            this.udpPeerAlias = svr;
        }
        this.serverPrimaryUdpPort = 0;
        this.serverAliasUdpPort = 0;

        this.logicalChannel = new RssUdpFirstChannel(null, serverEndpoint.getConnectEndpoint());
        this.logicalChannel.attachSession(this);
    }

    // ---- Server constructor ----

    private RssUdpFirstSession(EventLoop sessionLoop,
                               SocksConfig config,
                               UdpFirstProtocol.Hello hello,
                               byte[] authSecret,
                               Channel initialUdpChannel,
                               InetSocketAddress clientUdpAddress,
                               int serverPrimaryUdpPort,
                               int serverAliasUdpPort,
                               Channel initialFallbackTcp,
                               RecoveryMemoryBudget budget,
                               Consumer<RssUdpFirstChannel> channelConfigurer,
                               Runnable onClosed) {
        this.sessionLoop = sessionLoop;
        this.serverRole = true;
        this.datagramOnly = (hello.securityFlags & UdpFirstProtocol.FLAG_DATAGRAM_ONLY) != 0;
        this.config = config;
        this.serverEndpoint = null;
        this.upstreamSupport = null;
        this.targetDestination = null;
        this.memoryBudget = budget == null ? RecoveryMemoryBudget.GLOBAL : budget;
        this.onClosedCallback = onClosed;

        this.sessionId = hello.sessionId;
        this.peerId = hello.peerId;
        this.authSecret = Arrays.copyOf(authSecret, authSecret.length);
        this.clientNonce = Arrays.copyOf(hello.clientNonce, hello.clientNonce.length);
        this.serverNonce = new byte[UdpFirstProtocol.SERVER_NONCE_BYTES];
        SECURE_RANDOM.nextBytes(this.serverNonce);
        this.profile = RssProfile.negotiated(hello.profileId);
        this.carrierMode = hello.carrierMode;
        int serverMtu = config.resolveDailyUdpMtu();
        if (serverMtu <= 0) {
            serverMtu = SocksConfig.DEFAULT_DAILY_UDP_MTU;
        }
        this.negotiatedMtu = RssUdpMtuBudget.negotiate(Math.min(serverMtu, hello.udpMtu > 0 ? hello.udpMtu : serverMtu),
                RssUdpMtuBudget.MAX_DATAGRAM);
        this.securityFlags = hello.securityFlags;
        boolean allowCompress = !datagramOnly && (hello.securityFlags & UdpFirstProtocol.FLAG_COMPRESS) != 0
                && hello.compressionLevel > 0;
        this.compressionLevel = allowCompress
                ? Math.max(1, Math.min(9, config.getTcpCompressionLevel() > 0 ? config.getTcpCompressionLevel() : hello.compressionLevel))
                : 0;

        this.fixedUdpTarget = false;
        this.serverUdpReturnChannel = initialUdpChannel;
        this.udpPeerPrimary = clientUdpAddress;
        this.udpPeerAlias = clientUdpAddress;
        this.serverPrimaryUdpPort = serverPrimaryUdpPort;
        this.serverAliasUdpPort = serverAliasUdpPort > 0 ? serverAliasUdpPort : serverPrimaryUdpPort;
        this.fallbackTcpChannel = initialFallbackTcp;

        InetSocketAddress remoteAddr = clientUdpAddress != null ? clientUdpAddress
                : (initialFallbackTcp != null && initialFallbackTcp.remoteAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) initialFallbackTcp.remoteAddress() : null);
        InetSocketAddress localAddr = initialUdpChannel != null && initialUdpChannel.localAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) initialUdpChannel.localAddress()
                : (initialFallbackTcp != null && initialFallbackTcp.localAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) initialFallbackTcp.localAddress() : null);

        this.logicalChannel = new RssUdpFirstChannel(localAddr, remoteAddr);
        this.logicalChannel.attachSession(this);
        this.handshakeCompleted = true;
        this.clientConfirmed = initialFallbackTcp != null;
        if (initialFallbackTcp != null) {
            this.lastAcceptedTcpBindEpoch = 1;
        }

        // Register logical channel synchronously on sessionLoop BEFORE activating path manager or pipeline.
        sessionLoop.register(logicalChannel);

        if (channelConfigurer != null) {
            channelConfigurer.accept(logicalChannel);
        }

        if (!datagramOnly && compressionLevel > 0) {
            int maxInflate = config.getMaxBusinessInflateBytes() > 0
                    ? config.getMaxBusinessInflateBytes() : SocksConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES;
            TransportPipeline.installLogicalHeadCompression(logicalChannel.pipeline(), compressionLevel, maxInflate);
        }

        boolean aead = (securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0;
        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                this.authSecret, sessionId, profile.adaptiveId, carrierMode, aead, true, this.clientNonce, this.serverNonce);
        initPathManager(auth, initialFallbackTcp != null, initialUdpChannel != null);
        if (initialFallbackTcp != null) {
            installFallbackTcpHandlers(initialFallbackTcp, this);
        }
        logicalChannel.markActive();
        startTickTimer();
    }

    // ---- Accessors ----

    public EventLoop eventLoop() {
        return sessionLoop;
    }

    public long sessionId() {
        return sessionId;
    }

    public String peerId() {
        return peerId;
    }

    public boolean isDatagramOnly() {
        return datagramOnly;
    }

    public RssProfile profile() {
        return profile;
    }

    public int securityFlags() {
        return securityFlags;
    }

    public InetSocketAddress primaryUdpPeer() {
        return udpPeerPrimary;
    }

    public int negotiatedMtu() {
        return negotiatedMtu;
    }

    public static int defaultDatagramTtlMillis(RssProfile profile) {
        if (profile == RssProfile.GAME_FEC || profile == RssProfile.GAME_REPLICATION) {
            return 150;
        }
        if (profile == RssProfile.WEAK) {
            return 1000;
        }
        return 500;
    }

    public boolean matchesClientNonce(byte[] candidate) {
        return candidate != null && MessageDigest.isEqual(this.clientNonce, candidate);
    }

    public boolean isClientConfirmed() {
        return clientConfirmed;
    }

    public boolean matchesPendingHello(UdpFirstProtocol.Hello h) {
        return h != null
                && h.sessionId == sessionId
                && peerId.equals(h.peerId)
                && matchesClientNonce(h.clientNonce)
                && h.profileId == profile.adaptiveId
                && h.carrierMode == carrierMode
                && h.securityFlags == securityFlags
                && h.compressionLevel == compressionLevel;
    }

    public boolean verifyTcpBindMac(ByteBuf preface) {
        return serverNonce != null && UdpFirstProtocol.verifyTcpBind(preface, serverNonce, authSecret);
    }

    /**
     * Enforces 3x anti-amplification budget for unconfirmed server UDP HELLO_ACK replies (T03).
     */
    public synchronized boolean tryConsumeUnconfirmedHelloAckBudget(int rxHelloBytes, int txAckBytes) {
        if (closed || clientConfirmed) {
            return false;
        }
        if (rxHelloBytes > 0) {
            unconfirmedRxBytes += rxHelloBytes;
        }
        if (unconfirmedTxBytes + txAckBytes > unconfirmedRxBytes * 3L) {
            return false;
        }
        unconfirmedTxBytes += txAckBytes;
        return true;
    }

    public int currentEpoch() {
        return pathManager != null ? pathManager.activeEpoch() : 1;
    }

    public RssUdpFirstChannel channel() {
        return logicalChannel;
    }

    public boolean isClosed() {
        return closed;
    }

    public boolean usingUdp() {
        return pathManager != null && pathManager.state().isUdpDataPath();
    }

    public PathState pathState() {
        if (closed) {
            return PathState.CLOSED;
        }
        return pathManager == null ? PathState.UDP_CONNECTING : pathManager.state();
    }

    public TransportPathManager pathManager() {
        return pathManager;
    }

    public int tcpFallbackDialCount() {
        return tcpFallbackDialCount;
    }

    public int tcpFallbackCloseCount() {
        return tcpFallbackCloseCount;
    }

    public boolean hasFallbackTcpSocket() {
        Channel ch = fallbackTcpChannel;
        return ch != null && ch.isOpen();
    }

    public void setNativeDatagramListener(Consumer<ByteBuf> listener) {
        this.nativeDatagramListener = listener;
    }

    /**
     * Sends an unreliable native UDP business datagram (borrows {@code payload}; caller retains ownership).
     */
    public boolean sendNativeDatagram(ByteBuf payload, int ttlMillis) {
        if (closed || pathManager == null || payload == null || !payload.isReadable()) {
            return false;
        }
        if (sessionLoop.inEventLoop()) {
            boolean ok = pathManager.sendNativeDatagram(payload, ttlMillis);
            rescheduleTick();
            return ok;
        }
        ByteBuf copy = payload.retainedSlice();
        try {
            sessionLoop.execute(() -> {
                try {
                    if (!closed && pathManager != null) {
                        pathManager.sendNativeDatagram(copy, ttlMillis);
                        rescheduleTick();
                    }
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

    // ---- Package-private bridge called by RssUdpFirstChannel on sessionLoop ----

    RecoveryMemoryBudget.Slice memorySlice() {
        return pathManager == null ? null : pathManager.memorySlice();
    }

    void setInboundPaused(boolean paused) {
        if (pathManager != null) {
            pathManager.setInboundPaused(paused);
            rescheduleTick();
        }
    }

    boolean isWritable() {
        return pathManager != null && pathManager.isWritable();
    }

    int writeStream(ByteBuf buf) {
        if (closed || pathManager == null) {
            return 0;
        }
        int accepted = pathManager.writeStream(buf);
        rescheduleTick();
        return accepted;
    }

    void flushStreamNow() {
        if (!closed && pathManager != null) {
            pathManager.tick(clockMillis.getAsLong());
            rescheduleTick();
        }
    }

    void shutdownStreamOutput() {
        if (!closed && pathManager != null) {
            pathManager.shutdownStreamOutput();
            rescheduleTick();
        }
    }

    boolean hasPendingOutbound() {
        return pathManager != null && pathManager.hasPendingOutbound();
    }

    boolean isOutputDrained() {
        return pathManager == null || pathManager.isOutputDrained();
    }

    long txConfirmedOffset() {
        return pathManager == null ? 0L : pathManager.resumeBuffer().txConfirmedOffset();
    }

    void closeFromChannel() {
        closeInternal();
    }

    // ---- Server-side HELLO_ACK builder & packet/TCP entry points ----

    public ByteBuf encodeServerHelloAck(ByteBufAllocator alloc) {
        UdpFirstProtocol.HelloAck ack = new UdpFirstProtocol.HelloAck(
                profile.adaptiveId,
                carrierMode,
                securityFlags,
                compressionLevel,
                negotiatedMtu,
                serverPrimaryUdpPort,
                serverAliasUdpPort,
                sessionId,
                1,
                serverNonce
        );
        return UdpFirstProtocol.encodeHelloAck(alloc, ack, clientNonce, authSecret);
    }

    /**
     * Delivers an incoming UDP packet for this session (may be called from any thread; marshals to {@code sessionLoop}).
     * Ownership of {@code packetBytes} is transferred to this method (always released).
     */
    public void onServerUdpPacket(Channel ingressChannel, InetSocketAddress sender, ByteBuf packetBytes) {
        if (closed) {
            packetBytes.release();
            return;
        }
        if (sessionLoop.inEventLoop()) {
            handleServerUdpPacketOnLoop(ingressChannel, sender, packetBytes);
        } else {
            try {
                sessionLoop.execute(() -> handleServerUdpPacketOnLoop(ingressChannel, sender, packetBytes));
            } catch (RuntimeException rejected) {
                packetBytes.release();
            }
        }
    }

    private void handleServerUdpPacketOnLoop(Channel ingressChannel, InetSocketAddress sender, ByteBuf packetBytes) {
        try {
            if (closed || pathManager == null) {
                return;
            }
            Channel prevReturn = this.serverUdpReturnChannel;
            InetSocketAddress prevPrimary = this.udpPeerPrimary;
            InetSocketAddress prevAlias = this.udpPeerAlias;
            boolean tentativePeer = prevPrimary == null && sender != null;
            this.serverUdpReturnChannel = ingressChannel;
            if (tentativePeer) {
                udpPeerPrimary = sender;
                udpPeerAlias = sender;
            }
            boolean accepted = pathManager.onUdpPacket(packetBytes, sender);
            if (!accepted) {
                this.serverUdpReturnChannel = prevReturn;
                if (tentativePeer) {
                    udpPeerPrimary = null;
                    udpPeerAlias = prevAlias;
                }
                return;
            }
            this.clientConfirmed = true;
            if (tentativePeer) {
                logicalChannel.updateAddresses(null, sender);
            }
            logicalChannel.checkFlushBarriersAndCloseDrain();
            rescheduleTick();
        } finally {
            packetBytes.release();
        }
    }

    /**
     * Atomically verifies and stages a server-side fallback TCP channel on {@code sessionLoop} (T01):
     * rejects stale epochs, duplicate challenges, and same-epoch replays without touching the active TCP channel;
     * sends authenticated {@code PKT_TCP_BIND_ACK} before retiring any superseded TCP channel.
     */
    public void stageAndVerifyServerFallbackTcp(Channel tcpChannel, int bindEpoch, byte[] bindChallenge) {
        Runnable task = () -> {
            if (closed || !tcpChannel.isActive()
                    || bindChallenge == null || bindChallenge.length != UdpFirstProtocol.BIND_CHALLENGE_BYTES) {
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            if (pathManager != null && bindEpoch < pathManager.activeEpoch()) {
                log.debug("rss-udp-first[{}] rejecting stale TCP_BIND epoch={} active={}",
                        sessionId, bindEpoch, pathManager.activeEpoch());
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            if (hasSeenTcpBindChallenge(bindChallenge)) {
                log.debug("rss-udp-first[{}] rejecting replayed TCP_BIND challenge", sessionId);
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            if (fallbackTcpChannel != null && fallbackTcpChannel.isActive() && bindEpoch <= lastAcceptedTcpBindEpoch) {
                log.debug("rss-udp-first[{}] rejecting same/older epoch TCP_BIND epoch={} lastAccepted={}",
                        sessionId, bindEpoch, lastAcceptedTcpBindEpoch);
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            recordTcpBindChallenge(bindChallenge);
            lastAcceptedTcpBindEpoch = Math.max(lastAcceptedTcpBindEpoch, bindEpoch);
            clientConfirmed = true;

            Channel old = this.fallbackTcpChannel;
            this.fallbackTcpChannel = tcpChannel;
            installFallbackTcpHandlers(tcpChannel, this);

            ByteBuf ack = UdpFirstProtocol.encodeTcpBindAck(tcpChannel.alloc(),
                    new UdpFirstProtocol.TcpBindAck(sessionId, bindEpoch, bindChallenge),
                    clientNonce, serverNonce, authSecret);
            int ackLen = ack.readableBytes();
            ByteBuf framed = tcpChannel.alloc().ioBuffer(2 + ackLen, 2 + ackLen);
            framed.writeShort(ackLen);
            framed.writeBytes(ack);
            ack.release();
            tcpChannel.writeAndFlush(framed);
            tcpChannel.config().setAutoRead(true);

            if (old != null && old != tcpChannel && old.isOpen()) {
                old.close();
            }
            if (pathManager != null) {
                pathManager.onTcpWritabilityChanged();
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    /**
     * Recovers a half-open UDP-created server session (where client never received UDP {@code HELLO_ACK})
     * onto an authenticated initial TCP fallback channel without creating a duplicate logical session (T02).
     */
    public void promoteHalfOpenToInitialTcp(Channel tcpChannel) {
        Runnable task = () -> {
            if (closed || !tcpChannel.isActive() || clientConfirmed
                    || (fallbackTcpChannel != null && fallbackTcpChannel.isActive())) {
                Sockets.closeOnFlushed(tcpChannel);
                return;
            }
            this.clientConfirmed = true;
            this.lastAcceptedTcpBindEpoch = 1;
            this.fallbackTcpChannel = tcpChannel;
            installFallbackTcpHandlers(tcpChannel, this);
            if (pathManager != null) {
                pathManager.startInTcpFallbackMode(serverUdpReturnChannel != null);
            }
            ByteBuf ack = encodeServerHelloAck(tcpChannel.alloc());
            int len = ack.readableBytes();
            ByteBuf framed = tcpChannel.alloc().ioBuffer(2 + len, 2 + len);
            framed.writeShort(len);
            framed.writeBytes(ack);
            ack.release();
            tcpChannel.writeAndFlush(framed);
            tcpChannel.config().setAutoRead(true);
            if (pathManager != null) {
                pathManager.onTcpWritabilityChanged();
            }
        };
        if (sessionLoop.inEventLoop()) {
            task.run();
        } else {
            sessionLoop.execute(task);
        }
    }

    private boolean hasSeenTcpBindChallenge(byte[] challenge) {
        for (byte[] seen : seenTcpBindChallenges) {
            if (MessageDigest.isEqual(seen, challenge)) {
                return true;
            }
        }
        return false;
    }

    private void recordTcpBindChallenge(byte[] challenge) {
        while (seenTcpBindChallenges.size() >= MAX_SEEN_TCP_BIND_CHALLENGES) {
            seenTcpBindChallenges.pollFirst();
        }
        seenTcpBindChallenges.addLast(Arrays.copyOf(challenge, challenge.length));
    }

    /**
     * Installs the 2-byte length decoder and fallback frame handler onto {@code tcpChannel} if not already present.
     * Safe to invoke synchronously from the TCP channel's EventLoop right after enqueuing {@link #attachServerFallbackTcp}.
     */
    public static void installFallbackTcpHandlers(Channel tcpChannel, RssUdpFirstSession session) {
        ChannelPipeline p = tcpChannel.pipeline();
        if (p.get(TCP_LEN_DEC) == null) {
            p.addLast(TCP_LEN_DEC, new LengthFieldBasedFrameDecoder(AdaptiveTcpStream.MAX_TCP_FRAME + 2, 0, 2, 0, 2));
        }
        if (p.get(TCP_IN_HANDLER) == null) {
            p.addLast(TCP_IN_HANDLER, new TcpFallbackInboundHandler(session, tcpChannel));
        }
    }

    /**
     * Delivers a length-decoded fallback TCP frame to this session (transfers ownership of {@code frame}).
     */
    public void onFallbackTcpFrame(Channel sourceTcp, ByteBuf frame) {
        if (closed) {
            frame.release();
            return;
        }
        if (sessionLoop.inEventLoop()) {
            handleFallbackTcpFrameOnLoop(sourceTcp, frame);
        } else {
            try {
                sessionLoop.execute(() -> handleFallbackTcpFrameOnLoop(sourceTcp, frame));
            } catch (RuntimeException rejected) {
                frame.release();
            }
        }
    }

    private void handleFallbackTcpFrameOnLoop(Channel sourceTcp, ByteBuf frame) {
        try {
            if (closed) {
                return;
            }
            // T02: initial TCP fallback HELLO_ACK on staged candidate channel
            if (!serverRole && !handshakeCompleted && sourceTcp == pendingInitialTcpChannel) {
                UdpFirstProtocol.HelloAck ack = UdpFirstProtocol.decodeAndVerifyHelloAck(frame, clientNonce, authSecret);
                if (ack != null && isValidClientHelloAck(ack)) {
                    this.fallbackTcpChannel = sourceTcp;
                    this.pendingInitialTcpChannel = null;
                    completeClientHandshake(ack, true);
                } else {
                    sourceTcp.close();
                    this.pendingInitialTcpChannel = null;
                    failConnect(new IOException("Invalid or policy-rejected HELLO_ACK on initial fallback TCP"));
                }
                return;
            }
            // T01: staged fallback TCP_BIND_ACK verification before atomic channel swap
            if (!serverRole && handshakeCompleted && sourceTcp == pendingFallbackTcpChannel) {
                UdpFirstProtocol.TcpBindAck bindAck = UdpFirstProtocol.decodeAndVerifyTcpBindAck(
                        frame, clientNonce, serverNonce, authSecret);
                if (bindAck != null && bindAck.sessionId == sessionId
                        && bindAck.epoch == pendingTcpBindEpoch
                        && pendingTcpBindChallenge != null
                        && MessageDigest.isEqual(bindAck.bindChallenge, pendingTcpBindChallenge)) {
                    cancelPendingTcpBindTimeout();
                    Channel old = this.fallbackTcpChannel;
                    TcpPath.ConnectCallback cb = this.pendingTcpBindCallback;
                    this.fallbackTcpChannel = sourceTcp;
                    this.pendingFallbackTcpChannel = null;
                    this.pendingTcpBindChallenge = null;
                    this.pendingTcpBindEpoch = 0;
                    this.pendingTcpBindCallback = null;
                    this.tcpDialInFlight = false;
                    if (old != null && old != sourceTcp && old.isOpen()) {
                        old.close();
                    }
                    if (cb != null) {
                        cb.onConnected();
                    }
                } else {
                    failPendingTcpBind(sourceTcp, new IOException("Invalid TCP_BIND_ACK"));
                }
                return;
            }
            if (sourceTcp != fallbackTcpChannel) {
                return;
            }
            if (pathManager != null) {
                pathManager.onTcpFrame(frame);
                logicalChannel.checkFlushBarriersAndCloseDrain();
                rescheduleTick();
            }
        } finally {
            frame.release();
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
            TcpPath.ConnectCallback cb = this.pendingTcpBindCallback;
            this.pendingFallbackTcpChannel = null;
            this.pendingTcpBindChallenge = null;
            this.pendingTcpBindEpoch = 0;
            this.pendingTcpBindCallback = null;
            this.tcpDialInFlight = false;
            if (candidate.isOpen()) {
                candidate.close();
            }
            if (cb != null) {
                cb.onFailed(cause != null ? cause : new IOException("TCP_BIND failed"));
            }
        }
    }

    // (Fallback TCP handlers installed via static installFallbackTcpHandlers)

    // ---- Client UDP-first connect sequence ----

    private void startClientConnect() {
        if (closed) {
            return;
        }
        sessionLoop.register(logicalChannel);
        this.connectStartMillis = clockMillis.getAsLong();

        InetSocketAddress target = udpPeerPrimary;
        if (target == null) {
            failConnect(new IllegalStateException("Missing UDP target endpoint"));
            return;
        }
        if (target.isUnresolved() && config.getSocksCarrierProxy() == null) {
            Sockets.resolveUdpEndpointAsync(target, null).whenCompleteAsync((resolved, error) -> {
                if (closed) {
                    return;
                }
                if (error != null || resolved == null || resolved.isUnresolved()) {
                    onInitialUdpBindFailure(error != null ? error : new IOException("UDP DNS resolution failed"));
                    return;
                }
                this.udpPeerPrimary = resolved;
                this.udpPeerAlias = resolved;
                bindClientUdpSockets(false);
            }, sessionLoop);
        } else {
            bindClientUdpSockets(false);
        }
    }

    private void bindClientUdpSockets(boolean rebuilding) {
        if (closed) {
            return;
        }
        closeClientUdpSockets();
        InetSocketAddress target = udpPeerPrimary;
        InetSocketAddress bindAddr;
        if (target != null && !target.isUnresolved() && target.getAddress() != null && target.getAddress().isLoopbackAddress()) {
            bindAddr = new InetSocketAddress(target.getAddress(), 0);
        } else {
            bindAddr = new InetSocketAddress(0);
        }
        AuthenticEndpoint outerProxy = config.getSocksCarrierProxy();
        int outerMtu = config.getSocksCarrierOuterMtu();
        int recvBufSize = Math.max(2048, negotiatedMtu + (outerProxy == null ? 64 : 128));

        Bootstrap b = Sockets.configureUdpRecvBatching(new Bootstrap()
                .group(sessionLoop)
                .channel(Sockets.udpChannelClass())
                .option(ChannelOption.SO_REUSEADDR, false)
                .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024), recvBufSize)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        RssSocksCarrier carrier = outerProxy == null ? null
                                : new RssSocksCarrier(udpPeerPrimary, udpPeerAlias, true, outerMtu);
                        if (carrier != null) {
                            ch.pipeline().addLast(carrier);
                        }
                        ch.pipeline().addLast(new ClientUdpInboundHandler(carrier, false, rebuilding));
                    }
                });

        b.bind(bindAddr).addListener((ChannelFutureListener) f -> {
            if (closed) {
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
                return;
            }
            if (!f.isSuccess()) {
                if (rebuilding) {
                    scheduleUdpRebuild();
                } else {
                    onInitialUdpBindFailure(f.cause());
                }
                return;
            }
            this.udpPrimaryChannel = f.channel();
            this.udpSocketBound = true;
            this.udpRebuildBackoffMillis = UDP_REBUILD_INITIAL_BACKOFF_MILLIS;
            if (logicalChannel.localAddress() == null) {
                logicalChannel.updateAddresses(f.channel().localAddress(), null);
            }
            if (carrierMode == UdpCarrierMode.UDP_HOP && !fixedUdpTarget) {
                bindClientAliasUdpSocket(bindAddr, outerProxy, outerMtu, recvBufSize);
            }
            if (outerProxy == null) {
                if (rebuilding) {
                    if (pathManager != null) {
                        pathManager.notifyUdpPathAttached();
                    }
                } else {
                    sendClientHelloAndArmTimer();
                }
            }
        });
    }

    private void bindClientAliasUdpSocket(InetSocketAddress bindAddr, AuthenticEndpoint outerProxy,
                                          int outerMtu, int recvBufSize) {
        Bootstrap b = Sockets.configureUdpRecvBatching(new Bootstrap()
                .group(sessionLoop)
                .channel(Sockets.udpChannelClass())
                .option(ChannelOption.SO_REUSEADDR, false)
                .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024), recvBufSize)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        RssSocksCarrier carrier = outerProxy == null ? null
                                : new RssSocksCarrier(udpPeerPrimary, udpPeerAlias, true, outerMtu);
                        if (carrier != null) {
                            ch.pipeline().addLast(carrier);
                        }
                        ch.pipeline().addLast(new ClientUdpInboundHandler(carrier, true, false));
                    }
                });
        b.bind(bindAddr).addListener((ChannelFutureListener) f -> {
            if (closed) {
                if (f.channel() != null && f.channel().isOpen()) {
                    f.channel().close();
                }
                return;
            }
            if (f.isSuccess()) {
                this.udpAliasChannel = f.channel();
            }
        });
    }

    private void onInitialUdpBindFailure(Throwable cause) {
        if (closed || handshakeCompleted) {
            return;
        }
        boolean deterministic = isDeterministicLocalUdpFailure(cause);
        if (deterministic) {
            udpUnavailableDeterministic = true;
            log.warn("rss-udp-first[{}] deterministic local UDP unavailable ({}), falling back to TCP",
                    sessionId, cause == null ? "unknown" : cause.getMessage());
            dialInitialTcpFallback();
            return;
        }
        // Transient local bind/DNS error: wait for deadTimeoutMillis before dialing TCP, and schedule UDP rebuild.
        log.debug("rss-udp-first[{}] transient UDP bind/resolve error: {}",
                sessionId, cause == null ? "unknown" : cause.getMessage());
        armHelloTimerIfNeeded();
        scheduleUdpRebuild();
    }

    private static boolean isDeterministicLocalUdpFailure(Throwable cause) {
        return cause instanceof SecurityException || cause instanceof UnsupportedAddressTypeException;
    }

    private void sendClientHelloAndArmTimer() {
        if (closed || handshakeCompleted) {
            return;
        }
        sendClientHelloOverUdp();
        armHelloTimerIfNeeded();
    }

    private void armHelloTimerIfNeeded() {
        if (helloTimer != null || closed || handshakeCompleted) {
            return;
        }
        int idx = Math.min(Math.max(0, helloAttempts - 1), HELLO_RETRY_SCHEDULE_MILLIS.length - 1);
        long delayMs = HELLO_RETRY_SCHEDULE_MILLIS[idx];
        helloTimer = sessionLoop.schedule(this::onHelloTimerTick, delayMs, TimeUnit.MILLISECONDS);
    }

    private void cancelHelloTimer() {
        ScheduledFuture<?> t = helloTimer;
        if (t != null) {
            helloTimer = null;
            t.cancel(false);
        }
    }

    private void onHelloTimerTick() {
        helloTimer = null;
        if (closed || handshakeCompleted) {
            return;
        }
        long now = clockMillis.getAsLong();
        long deadTimeout = AdaptiveTcpStream.configuredDeadTimeoutMillis();
        if (!initialTcpDialing && (udpUnavailableDeterministic || (now - connectStartMillis) >= deadTimeout)) {
            dialInitialTcpFallback();
            return;
        }
        if (udpSocketBound && udpPrimaryChannel != null && udpPrimaryChannel.isActive()) {
            sendClientHelloOverUdp();
        }
        armHelloTimerIfNeeded();
    }

    private void sendClientHelloOverUdp() {
        Channel ch = udpPrimaryChannel;
        InetSocketAddress dst = udpPeerPrimary;
        if (closed || ch == null || !ch.isActive() || dst == null) {
            return;
        }
        UdpFirstProtocol.Hello hello = buildClientHello();
        ByteBuf encoded = UdpFirstProtocol.encodeHello(ch.alloc(), hello, authSecret);
        ch.writeAndFlush(new DatagramPacket(encoded, dst));
        helloAttempts++;
        lastHelloSentMillis = clockMillis.getAsLong();
    }

    private UdpFirstProtocol.Hello buildClientHello() {
        return new UdpFirstProtocol.Hello(
                profile.adaptiveId,
                carrierMode,
                securityFlags,
                compressionLevel,
                negotiatedMtu,
                sessionId,
                1,
                clientNonce,
                peerId
        );
    }

    private void dialInitialTcpFallback() {
        if (closed || handshakeCompleted || initialTcpDialing) {
            return;
        }
        initialTcpDialing = true;
        cancelHelloTimer();
        tcpFallbackDialCount++;
        dialRawTcpChannel(ch -> {
            if (closed || handshakeCompleted) {
                ch.close();
                return;
            }
            // T02: keep staged in pendingInitialTcpChannel until HELLO_ACK arrives so UDP/TCP race resolves atomically.
            this.pendingInitialTcpChannel = ch;
            ch.pipeline().addLast(TCP_LEN_DEC, new LengthFieldBasedFrameDecoder(AdaptiveTcpStream.MAX_TCP_FRAME + 2, 0, 2, 0, 2));
            ch.pipeline().addLast(TCP_IN_HANDLER, new TcpFallbackInboundHandler(this, ch));
            // Send raw self-describing PKT_HELLO (starts with "RXU3" — passes EgressCodec NONE/ZLIB_STORED/HTTP/AUTO).
            ByteBuf helloBuf = UdpFirstProtocol.encodeHello(ch.alloc(), buildClientHello(), authSecret);
            ch.writeAndFlush(helloBuf).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        }, err -> {
            initialTcpDialing = false;
            if (!handshakeCompleted) {
                failConnect(err);
            }
        });
    }

    private boolean isValidClientHelloAck(UdpFirstProtocol.HelloAck ack) {
        if (ack == null) {
            return false;
        }
        if (ack.sessionId != sessionId || ack.epoch != 1) {
            return false;
        }
        if (ack.profileId != profile.adaptiveId || ack.carrierMode != carrierMode) {
            return false;
        }
        // T03: forbid silent AEAD downgrade or mode mismatch
        if (((ack.securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0)
                != ((securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0)) {
            return false;
        }
        if (((ack.securityFlags & UdpFirstProtocol.FLAG_DATAGRAM_ONLY) != 0)
                != ((securityFlags & UdpFirstProtocol.FLAG_DATAGRAM_ONLY) != 0)) {
            return false;
        }
        // Server may lower/disable compression, never force higher or enable when client didn't ask.
        if (ack.compressionLevel > compressionLevel) {
            return false;
        }
        // Server may lower MTU, never exceed client's requested MTU or drop below MIN_UDP_MTU.
        if (ack.negotiatedMtu < UdpFirstProtocol.MIN_UDP_MTU || ack.negotiatedMtu > negotiatedMtu) {
            return false;
        }
        return true;
    }

    private void completeClientHandshake(UdpFirstProtocol.HelloAck ack, boolean viaInitialTcpFallback) {
        if (closed || handshakeCompleted) {
            return;
        }
        if (!isValidClientHelloAck(ack)) {
            return;
        }
        handshakeCompleted = true;
        clientConfirmed = true;
        cancelHelloTimer();

        // T02: if UDP won the race while an initial TCP fallback dial/channel was staged, close the losing TCP candidate!
        if (!viaInitialTcpFallback) {
            Channel losingTcp = this.pendingInitialTcpChannel;
            this.pendingInitialTcpChannel = null;
            if (losingTcp != null && losingTcp.isOpen()) {
                losingTcp.close();
            }
        }
        // T03: adopt negotiated MTU & store serverNonce for session-bound TCP_BIND MACs.
        this.negotiatedMtu = ack.negotiatedMtu;
        this.serverNonce = Arrays.copyOf(ack.serverNonce, ack.serverNonce.length);

        if (!fixedUdpTarget && udpPeerPrimary != null && !udpPeerPrimary.isUnresolved()) {
            InetAddress ip = udpPeerPrimary.getAddress();
            int pPort = ack.serverUdpPort > 0 ? ack.serverUdpPort : udpPeerPrimary.getPort();
            int aPort = ack.serverUdpAliasPort > 0 ? ack.serverUdpAliasPort : pPort;
            this.udpPeerPrimary = new InetSocketAddress(ip, pPort);
            this.udpPeerAlias = new InetSocketAddress(ip, aPort);
            if (udpPrimaryCarrier != null) {
                udpPrimaryCarrier.updatePeers(udpPeerPrimary, udpPeerAlias);
            }
            if (udpAliasCarrier != null) {
                udpAliasCarrier.updatePeers(udpPeerPrimary, udpPeerAlias);
            }
        }

        boolean aead = (ack.securityFlags & UdpFirstProtocol.FLAG_AEAD) != 0;
        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                authSecret, sessionId, ack.profileId, ack.carrierMode, aead, false, clientNonce, ack.serverNonce);

        initPathManager(auth, viaInitialTcpFallback, udpSocketBound && !udpUnavailableDeterministic);
        if (viaInitialTcpFallback && udpUnavailableDeterministic && pathManager != null) {
            pathManager.onDeterministicUdpUnavailable("local-udp-unavailable");
        }
        if (upstreamSupport != null && !upstreamSupport.isClosed()) {
            upstreamSupport.recordSuccess(viaInitialTcpFallback
                    ? UpstreamSupport.Capability.TCP : UpstreamSupport.Capability.ADAPTIVE_UDP);
        }

        logicalChannel.markActive();
        startTickTimer();

        if (datagramOnly) {
            if (onHandshakeConnected != null) {
                onHandshakeConnected.accept(logicalChannel);
            }
            if (connectPromise != null) {
                connectPromise.trySuccess();
            }
            return;
        }

        // Install optional business zlib inside the authenticated logical channel via TransportPipeline (T04).
        if (ack.compressionLevel > 0) {
            int maxInflate = config.getMaxBusinessInflateBytes() > 0
                    ? config.getMaxBusinessInflateBytes() : SocksConfig.DEFAULT_MAX_BUSINESS_INFLATE_BYTES;
            TransportPipeline.installStreamCompression(logicalChannel.pipeline(), null,
                    Sockets.ZIP_DECODER, Sockets.ZIP_ENCODER,
                    true, true, ack.compressionLevel, maxInflate, false);
        }

        // Perform 1-step SOCKS5 CONNECT inside the authenticated UDP-first channel (0 greeting/auth RTT!).
        logicalChannel.pipeline().addLast(SOCKS_ENC, Socks5ClientEncoder.DEFAULT);
        logicalChannel.pipeline().addLast(SOCKS_DEC, new Socks5CommandResponseDecoder());
        logicalChannel.pipeline().addLast(SOCKS_CONNECT, new OneStepSocksConnectHandler());

        String dstHost = targetDestination.getHostString();
        logicalChannel.writeAndFlush(new DefaultSocks5CommandRequest(
                Socks5CommandType.CONNECT, socksAddressType(dstHost), dstHost, targetDestination.getPort()));
    }

    private static Socks5AddressType socksAddressType(String host) {
        if (NetUtil.isValidIpV4Address(host)) {
            return Socks5AddressType.IPv4;
        }
        if (NetUtil.isValidIpV6Address(host)) {
            return Socks5AddressType.IPv6;
        }
        return Socks5AddressType.DOMAIN;
    }

    // ---- PathManager initialization ----

    private void initPathManager(UdpFirstProtocol.PacketAuth auth, boolean startOnTcpFallback, boolean udpAttached) {
        ByteBufAllocator alloc = logicalChannel.alloc();
        FecEngine streamFec = datagramOnly
                ? new NoopFecEngine(alloc)
                : AdaptiveTcpStream.createStreamFec(profile, alloc, clockMillis, false, memoryBudget);
        FecEngine datagramFec = datagramOnly
                ? AdaptiveTcpStream.createDatagramFec(profile, alloc, clockMillis, false, memoryBudget)
                : new NoopFecEngine(alloc);
        KcpProfileParams kcpParams = KcpProfileParams.forProfile(profile);
        PathHealthMonitor health = AdaptiveTcpStream.defaultHealthMonitor();

        UdpPath udpPath = new SessionUdpPath();
        TcpPath tcpPath = new SessionTcpPath();

        TransportPathManager.Listener listener = new TransportPathManager.Listener() {
            @Override
            public void onStreamData(ByteBuf data) {
                logicalChannel.deliverInbound(data);
            }

            @Override
            public void onStreamRemoteFin() {
                logicalChannel.onStreamRemoteFin();
            }

            @Override
            public void onStreamReset(int reasonCode) {
                logicalChannel.onStreamReset(reasonCode);
            }

            @Override
            public void onNativeDatagram(ByteBuf datagram) {
                Consumer<ByteBuf> dg = nativeDatagramListener;
                if (dg != null && !closed) {
                    dg.accept(datagram);
                } else {
                    datagram.release();
                }
            }

            @Override
            public void onStateChanged(PathState previous, PathState current, int epoch, String reason) {
                if (upstreamSupport != null && !upstreamSupport.isClosed()) {
                    if (current == PathState.UDP_ACTIVE) {
                        upstreamSupport.recordSuccess(UpstreamSupport.Capability.ADAPTIVE_UDP);
                    } else if (current == PathState.TCP_ACTIVE) {
                        upstreamSupport.recordFailure(UpstreamSupport.Capability.ADAPTIVE_UDP);
                    }
                }
            }

            @Override
            public void onWritabilityChanged(boolean writable) {
                logicalChannel.onSessionWritabilityChanged(writable);
            }

            @Override
            public void onFatalError(Throwable cause) {
                logicalChannel.onFatalError(cause);
            }

            @Override
            public void onPeerSessionClose() {
                if (datagramOnly && !closed) {
                    closedByPeer = true;
                    closeInternal();
                }
            }
        };

        int conv = (int) (sessionId ^ (sessionId >>> 32));
        if (conv == 0) {
            conv = 1;
        }
        this.pathManager = new TransportPathManager(
                serverRole,
                profile.adaptiveId,
                profile.configName,
                carrierMode,
                sessionId,
                conv,
                kcpParams,
                auth,
                streamFec,
                datagramFec,
                udpPath,
                tcpPath,
                health,
                listener,
                alloc,
                memoryBudget,
                clockMillis,
                new Random()
        );
        this.pathManager.setDefaultDatagramTtlMillis(defaultDatagramTtlMillis(profile));
        this.pathManager.setBudgetWakeup(() -> {
            if (!closed && sessionLoop != null) {
                sessionLoop.execute(() -> {
                    if (!closed && pathManager != null) {
                        pathManager.onBudgetAvailable();
                        logicalChannel.onSessionWritabilityChanged(pathManager.isWritable());
                        rescheduleTick();
                    }
                });
            }
        });
        if (startOnTcpFallback) {
            this.pathManager.startInTcpFallbackMode(udpAttached);
        }
    }

    public long dynamicTickCount() {
        return dynamicTickCount;
    }

    public boolean hasArmedTickTimer() {
        return tickTimer != null && !tickTimer.isDone();
    }

    private void startTickTimer() {
        rescheduleTick();
    }

    /**
     * EventLoop dynamic one-shot deadline scheduler (T07): replaces fixed 10ms polling so idle sessions
     * trigger ZERO timer wakeups while active KCP/FEC (1ms game / 8ms weak) &amp; pacing deadlines fire accurately.
     */
    private void rescheduleTick() {
        if (closed || pathManager == null) {
            cancelTickTimer();
            return;
        }
        long now = clockMillis.getAsLong();
        long delay = pathManager.nextDelayMillis(now);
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
        if (closed || pathManager == null) {
            return;
        }
        dynamicTickCount++;
        pathManager.tick(clockMillis.getAsLong());
        logicalChannel.checkFlushBarriersAndCloseDrain();
        rescheduleTick();
    }

    private void cancelTickTimer() {
        armedTickDeadlineMillis = Long.MAX_VALUE;
        ScheduledFuture<?> t = tickTimer;
        if (t != null) {
            tickTimer = null;
            t.cancel(false);
        }
    }

    private void scheduleUdpRebuild() {
        if (serverRole || closed || udpUnavailableDeterministic || udpRebuildTimer != null) {
            return;
        }
        long delay = udpRebuildBackoffMillis;
        udpRebuildBackoffMillis = Math.min(UDP_REBUILD_MAX_BACKOFF_MILLIS, udpRebuildBackoffMillis * 2L);
        udpRebuildTimer = sessionLoop.schedule(() -> {
            udpRebuildTimer = null;
            if (!closed && !udpUnavailableDeterministic) {
                bindClientUdpSockets(handshakeCompleted);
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

    private void dialRawTcpChannel(Consumer<Channel> onConnected, Consumer<Throwable> onFailed) {
        if (closed || serverEndpoint == null) {
            onFailed.accept(new ClosedChannelException());
            return;
        }
        InetSocketAddress dst = serverEndpoint.requireEndpoint();
        Bootstrap b = Sockets.bootstrap(sessionLoop, config, dst, ch -> {
            EgressCodec.installClient(ch.pipeline(), config.effectiveClientEgressConfig());
            if (config.getSocksCarrierProxy() != null) {
                RssSocksCarrier.installTcp(ch, config.getSocksCarrierProxy(), dst,
                        config.getConnectTimeoutMillis(), config.getSocksCarrierOuterMtu());
            }
        });
        b.connect(dst).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                onFailed.accept(f.cause() != null ? f.cause() : new IOException("Fallback TCP connect failed"));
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

    private void failConnect(Throwable cause) {
        Throwable err = cause != null ? cause : new IOException("UDP-first connect failed");
        if (connectPromise != null && !connectPromise.isDone()) {
            connectPromise.tryFailure(err);
        }
        closeInternal();
    }

    private void closeClientUdpSockets() {
        udpSocketBound = false;
        RssSocksCarrier pc = udpPrimaryCarrier;
        udpPrimaryCarrier = null;
        if (pc != null) {
            pc.close();
        }
        RssSocksCarrier ac = udpAliasCarrier;
        udpAliasCarrier = null;
        if (ac != null) {
            ac.close();
        }
        Channel p = udpPrimaryChannel;
        udpPrimaryChannel = null;
        if (p != null && p.isOpen()) {
            p.close();
        }
        Channel a = udpAliasChannel;
        udpAliasChannel = null;
        if (a != null && a.isOpen()) {
            a.close();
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

    /** Closes this session and waits briefly if invoked from outside {@code sessionLoop}. */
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

    private void closeInternal() {
        if (closed) {
            return;
        }
        if (datagramOnly && !closedByPeer && pathManager != null) {
            pathManager.sendSessionCloseBestEffort();
        }
        closed = true;
        cancelHelloTimer();
        cancelTickTimer();
        cancelUdpRebuildTimer();
        cancelPendingTcpBindTimeout();

        if (connectPromise != null && !connectPromise.isDone()) {
            connectPromise.tryFailure(new ClosedChannelException());
        }
        Channel pendingInit = pendingInitialTcpChannel;
        pendingInitialTcpChannel = null;
        if (pendingInit != null && pendingInit.isOpen()) {
            pendingInit.close();
        }
        Channel pendingBind = pendingFallbackTcpChannel;
        TcpPath.ConnectCallback pendingCb = pendingTcpBindCallback;
        pendingFallbackTcpChannel = null;
        pendingTcpBindChallenge = null;
        pendingTcpBindCallback = null;
        if (pendingBind != null && pendingBind.isOpen()) {
            pendingBind.close();
        }
        if (pendingCb != null) {
            pendingCb.onFailed(new ClosedChannelException());
        }
        if (pathManager != null) {
            try {
                pathManager.close();
            } catch (Exception ignored) {
            }
        }
        if (!serverRole) {
            closeClientUdpSockets();
        }
        Channel tcp = fallbackTcpChannel;
        fallbackTcpChannel = null;
        if (tcp != null && tcp.isOpen()) {
            tcp.close();
        }
        if (logicalChannel.isOpen()) {
            logicalChannel.close();
        }
        Arrays.fill(authSecret, (byte) 0);
        Runnable cb = onClosedCallback;
        onClosedCallback = null;
        if (cb != null) {
            cb.run();
        }
    }

    // ---- Inner Path adapters ----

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
                DiagnosticMetrics.record("rss.udpfirst.finalMtuDrop", 1D, "profile=" + profile.configName);
                packet.release();
                return false;
            }
            Channel out;
            InetSocketAddress dst;
            if (serverRole) {
                out = serverUdpReturnChannel;
                dst = udpPeerPrimary;
            } else {
                boolean useAlias = carrierMode == UdpCarrierMode.UDP_HOP && !fixedUdpTarget
                        && udpAliasChannel != null && udpAliasChannel.isActive()
                        && udpPeerAlias != null && !udpPeerAlias.equals(udpPeerPrimary)
                        && (((System.nanoTime() - hopEpochStartNanos) / HOP_INTERVAL_NANOS) & 1L) != 0L;
                out = useAlias ? udpAliasChannel : udpPrimaryChannel;
                dst = useAlias ? udpPeerAlias : udpPeerPrimary;
            }
            if (out == null || !out.isActive() || dst == null) {
                packet.release();
                return false;
            }
            if (pathManager != null && pathManager.pacingScheduler().isDraining()) {
                if (pendingFlushChannel != null && pendingFlushChannel != out && pendingFlushChannel.isActive()) {
                    pendingFlushChannel.flush();
                }
                out.write(new DatagramPacket(packet, dst), out.voidPromise());
                pendingFlushChannel = out;
            } else {
                if (pendingFlushChannel != null && pendingFlushChannel != out && pendingFlushChannel.isActive()) {
                    pendingFlushChannel.flush();
                    pendingFlushChannel = null;
                }
                out.writeAndFlush(new DatagramPacket(packet, dst), out.voidPromise());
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
                }
            }
        }

        @Override
        public void updateVerifiedPeer(InetSocketAddress newPeer) {
            if (newPeer != null) {
                udpPeerPrimary = newPeer;
                logicalChannel.updateAddresses(null, newPeer);
            }
        }

        @Override
        public void close() {
            // Owned by RssUdpFirstSession.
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
            Channel existing = fallbackTcpChannel;
            if (existing != null && existing.isActive()) {
                callback.onConnected();
                return;
            }
            if (serverRole) {
                callback.onFailed(new IllegalStateException("Server awaits client-initiated fallback TCP"));
                return;
            }
            if (tcpDialInFlight) {
                callback.onFailed(new IllegalStateException("Fallback TCP dial already in progress"));
                return;
            }
            if (serverNonce == null) {
                callback.onFailed(new IllegalStateException("Cannot bind fallback TCP before serverNonce is established"));
                return;
            }
            tcpDialInFlight = true;
            tcpFallbackDialCount++;
            dialRawTcpChannel(ch -> {
                if (closed) {
                    tcpDialInFlight = false;
                    ch.close();
                    callback.onFailed(new ClosedChannelException());
                    return;
                }
                // T01: stage candidate channel & await authenticated PKT_TCP_BIND_ACK before swapping fallbackTcpChannel.
                int bindEpoch = Math.max(1, pathManager != null ? pathManager.activeEpoch() + 1 : 2);
                byte[] challenge = new byte[UdpFirstProtocol.BIND_CHALLENGE_BYTES];
                SECURE_RANDOM.nextBytes(challenge);
                pendingFallbackTcpChannel = ch;
                pendingTcpBindChallenge = challenge;
                pendingTcpBindEpoch = bindEpoch;
                pendingTcpBindCallback = callback;
                long ackTimeout = Math.max(1_500L, config.getConnectTimeoutMillis());
                pendingTcpBindTimeout = sessionLoop.schedule(
                        () -> failPendingTcpBind(ch, new IOException("Timed out waiting for TCP_BIND_ACK")),
                        ackTimeout, TimeUnit.MILLISECONDS);

                ch.pipeline().addLast(TCP_LEN_DEC, new LengthFieldBasedFrameDecoder(AdaptiveTcpStream.MAX_TCP_FRAME + 2, 0, 2, 0, 2));
                ch.pipeline().addLast(TCP_IN_HANDLER, new TcpFallbackInboundHandler(RssUdpFirstSession.this, ch));
                UdpFirstProtocol.TcpBind bind = new UdpFirstProtocol.TcpBind(
                        sessionId, bindEpoch, clientNonce, challenge, peerId);
                ByteBuf preface = UdpFirstProtocol.encodeTcpBind(ch.alloc(), bind, serverNonce, authSecret);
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
            if (len > AdaptiveTcpStream.MAX_TCP_FRAME) {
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

        @Override
        public void close() {
            disconnect();
        }
    }

    // ---- Inner Netty Handlers ----

    private final class ClientUdpInboundHandler extends SimpleChannelInboundHandler<DatagramPacket> {
        private final RssSocksCarrier carrier;
        private final boolean alias;
        private final boolean rebuilding;

        ClientUdpInboundHandler(RssSocksCarrier carrier, boolean alias, boolean rebuilding) {
            this.carrier = carrier;
            this.alias = alias;
            this.rebuilding = rebuilding;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            if (carrier != null) {
                if (alias) {
                    udpAliasCarrier = carrier;
                } else {
                    udpPrimaryCarrier = carrier;
                }
                carrier.open(ctx.channel(), config.getSocksCarrierProxy()).whenCompleteAsync((v, err) -> {
                    if (closed) {
                        return;
                    }
                    if (err != null) {
                        ctx.close();
                        if (!alias && !handshakeCompleted) {
                            onInitialUdpBindFailure(err);
                        }
                        return;
                    }
                    if (!alias) {
                        if (rebuilding) {
                            if (pathManager != null) {
                                pathManager.notifyUdpPathAttached();
                            }
                        } else {
                            sendClientHelloAndArmTimer();
                        }
                    }
                }, sessionLoop);
            }
            super.channelActive(ctx);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
            if (closed) {
                return;
            }
            ByteBuf content = packet.content();
            if (!handshakeCompleted) {
                UdpFirstProtocol.HelloAck ack = UdpFirstProtocol.decodeAndVerifyHelloAck(content, clientNonce, authSecret);
                if (ack != null && isValidClientHelloAck(ack)) {
                    completeClientHandshake(ack, false);
                }
                return;
            }
            if (pathManager != null) {
                pathManager.onUdpPacket(content, packet.sender());
                logicalChannel.checkFlushBarriersAndCloseDrain();
                rescheduleTick();
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            if (!closed && !alias && ctx.channel() == udpPrimaryChannel && pathManager != null) {
                pathManager.onUdpWritabilityChanged(ctx.channel().isWritable());
                rescheduleTick();
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("rss-udp-first[{}] client UDP channel error: {}", sessionId, cause.toString());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            if (!closed && !alias && ctx.channel() == udpPrimaryChannel) {
                udpPrimaryChannel = null;
                udpSocketBound = false;
                if (handshakeCompleted && pathManager != null) {
                    pathManager.onTransientUdpCarrierFailure("udp-socket-closed");
                    scheduleUdpRebuild();
                }
            } else if (alias && ctx.channel() == udpAliasChannel) {
                udpAliasChannel = null;
            }
            super.channelInactive(ctx);
        }
    }

    private static final class TcpFallbackInboundHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private final RssUdpFirstSession session;
        private final Channel tcpChannel;

        TcpFallbackInboundHandler(RssUdpFirstSession session, Channel tcpChannel) {
            this.session = session;
            this.tcpChannel = tcpChannel;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
            session.onFallbackTcpFrame(tcpChannel, msg.retain());
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            Runnable task = () -> {
                if (!session.closed && tcpChannel == session.fallbackTcpChannel && session.pathManager != null) {
                    session.pathManager.onTcpWritabilityChanged();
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
                    session.failPendingTcpBind(tcpChannel, new IOException("Candidate fallback TCP closed before TCP_BIND_ACK"));
                    return;
                }
                if (tcpChannel == session.pendingInitialTcpChannel) {
                    session.pendingInitialTcpChannel = null;
                    if (!session.handshakeCompleted) {
                        session.failConnect(new IOException("Initial fallback TCP closed before HELLO_ACK"));
                    }
                    return;
                }
                if (tcpChannel != session.fallbackTcpChannel) {
                    // Stale/intentionally disconnected fallback TCP: MUST NOT disturb active UDP session!
                    return;
                }
                session.fallbackTcpChannel = null;
                if (session.pathManager != null) {
                    session.pathManager.onTcpDisconnected(new IOException("Fallback TCP closed"));
                }
            };
            if (session.sessionLoop.inEventLoop()) {
                task.run();
            } else {
                session.sessionLoop.execute(task);
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("rss-udp-first[{}] fallback TCP error: {}", session.sessionId, cause.toString());
            ctx.close();
        }
    }

    private final class OneStepSocksConnectHandler extends SimpleChannelInboundHandler<Socks5CommandResponse> {
        private boolean completed;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Socks5CommandResponse res) {
            completed = true;
            ChannelPipeline p = ctx.pipeline();
            if (p.context(SOCKS_ENC) != null) {
                p.remove(SOCKS_ENC);
            }
            if (p.context(SOCKS_DEC) != null) {
                p.remove(SOCKS_DEC);
            }
            if (p.context(this) != null) {
                p.remove(this);
            }
            if (res.status() != Socks5CommandStatus.SUCCESS) {
                if (res.status() == Socks5CommandStatus.FAILURE && upstreamSupport != null && !upstreamSupport.isClosed()) {
                    upstreamSupport.recordFailure(UpstreamSupport.Capability.TCP);
                }
                failConnect(new ProxyConnectException("RSS UDP-first SOCKS5 CONNECT failed: " + res.status()));
                return;
            }
            if (upstreamSupport != null && !upstreamSupport.isClosed()) {
                upstreamSupport.recordSuccess(UpstreamSupport.Capability.TCP);
            }
            if (onHandshakeConnected != null) {
                onHandshakeConnected.accept(logicalChannel);
            }
            if (connectPromise != null) {
                connectPromise.trySuccess();
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            if (!completed) {
                failConnect(new ClosedChannelException());
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (!completed) {
                failConnect(cause);
            } else {
                ctx.fireExceptionCaught(cause);
            }
        }
    }
}
