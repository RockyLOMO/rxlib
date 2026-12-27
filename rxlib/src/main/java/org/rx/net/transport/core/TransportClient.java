package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Constants;
import org.rx.core.Delegate;
import org.rx.core.EventArgs;
import org.rx.core.EventPublisher;
import org.rx.core.FluentWait;
import org.rx.core.NEventArgs;
import org.rx.core.Tasks;
import org.rx.core.ThreadPool;
import org.rx.exception.InvalidException;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.rss.RssUdpMtuBudget;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.rss.tcp.AdaptiveTcpHandler;
import org.rx.net.transport.AbstractTcpReconnectClient;
import org.rx.net.transport.ClientDisconnectedException;
import org.rx.net.transport.TcpClientConfig;
import org.rx.net.transport.core.multiplex.MultiplexCarrierAdapter;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexSocketSnapshot;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.path.ControlTimingPolicy;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.slf4j.helpers.MessageFormatter;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static org.rx.core.Extends.ifNull;
import static org.rx.core.Extends.quietly;

/**
 * Shared Transport Core v2 reliable ordered {@link ByteBuf} client.
 * Supports physical TCP {@link EgressCodec}, optional post-handshake AES-128-GCM AEAD encryption,
 * optional post-handshake business zlib compression, single-port daily {@link AdaptiveTcpHandler},
 * and in-process {@link LocalChannel} virtual carriers (e.g. RRP RAW Relay).
 */
@Slf4j
public final class TransportClient extends AbstractTcpReconnectClient implements EventPublisher<TransportClient> {
    public final Delegate<TransportClient, EventArgs> onConnected = Delegate.create();
    public final Delegate<TransportClient, EventArgs> onDisconnected = Delegate.create();
    public final Delegate<TransportClient, NEventArgs<InetSocketAddress>> onReconnecting = Delegate.create();
    public final Delegate<TransportClient, EventArgs> onReconnected = Delegate.create();
    public final Delegate<TransportClient, NEventArgs<TransportSession>> onSessionReady = Delegate.create();
    public final Delegate<TransportClient, NEventArgs<Throwable>> onError = Delegate.create();

    @Getter
    private final TransportConfig config;
    private final String localPeerId;
    private final Sockets.ReconnectLogState reconnectLogState = new Sockets.ReconnectLogState();
    private final AtomicLong sessionGeneration = new AtomicLong();

    private volatile DefaultTransportSession session;
    private volatile CompletableFuture<TransportSession> handshakePromise;
    private volatile CompletableFuture<Void> nativeConnectPromise;
    private volatile ChannelFuture nativeOpenFuture;
    private volatile MultiplexSessionPool ownedNativePool;
    private volatile long nativeReconnectDelayMs;
    private volatile InetSocketAddress connectingEp;
    private volatile boolean currentAttemptReconnect;
    private volatile boolean hasEstablishedSession;
    private volatile SocketAddress localCarrierTarget;
    private volatile BiConsumer<TransportSession, ByteBuf> receiveHandler;

    public TransportClient(@NonNull TransportConfig config) {
        if (config.getTcpClientConfig() == null) {
            config.setTcpClientConfig(new TcpClientConfig());
        }
        this.config = config;
        this.localPeerId = (config.isReliableNative() && config.getPeerId() != null)
                ? config.getPeerId()
                : TransportProtocol.resolvePeerId(config.getPeerId());
    }

    @Override
    public ThreadPool asyncScheduler() {
        return Sockets.scheduler();
    }

    public void setReceiveHandler(BiConsumer<TransportSession, ByteBuf> handler) {
        this.receiveHandler = handler;
    }

    public void resetHandlers() {
        onConnected.purge();
        onDisconnected.purge();
        onReconnecting.purge();
        onReconnected.purge();
        onSessionReady.purge();
        onError.purge();
        receiveHandler = null;
    }

    @Override
    public boolean isConnected() {
        DefaultTransportSession current = session;
        return current != null && current.isConnected();
    }

    public boolean isSessionReady() {
        return isConnected();
    }

    public long sessionGeneration() {
        return sessionGeneration.get();
    }

    public boolean isReconnectEnabled() {
        return localCarrierTarget == null && config.getTcpClientConfig().isEnableReconnect();
    }

    /**
     * Unified client health check using monotonic {@link TransportSession#lastValidRxNanos()}
     * measured from READY / last valid received frame.
     */
    public boolean isHealthy() {
        if (isClosed()) {
            return false;
        }
        DefaultTransportSession current = session;
        if (current == null || !current.isConnected()) {
            return false;
        }
        int hbSec = config.getTcpClientConfig().getHeartbeatTimeout();
        if (hbSec <= 0) {
            return true;
        }
        long lastRx = current.lastValidRxNanos();
        return lastRx <= 0L || (System.nanoTime() - lastRx) <= TimeUnit.SECONDS.toNanos(hbSec * 2L);
    }

    public TransportSession session() {
        return session;
    }

    public void connect(@NonNull InetSocketAddress remoteEp) throws TimeoutException {
        awaitReady(connectAsync(remoteEp), remoteEp, Math.max(500L, config.getTcpClientConfig().getConnectTimeoutMillis()));
    }

    public void connect(@NonNull InetSocketAddress remoteEp, long timeoutMillis) throws TimeoutException {
        long bounded = Math.max(1L, timeoutMillis);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(bounded);
        awaitReady(connectAsync(remoteEp, deadlineNanos), remoteEp, bounded);
    }

    /** Connects over an in-process Netty {@link LocalAddress} virtual carrier (e.g. RRP RAW Relay stream). */
    public void connectLocal(@NonNull LocalAddress localAddress) throws TimeoutException {
        awaitReady(connectLocalAsync(localAddress), localAddress, Math.max(500L, config.getTcpClientConfig().getConnectTimeoutMillis()));
    }

    public void connectLocal(@NonNull LocalAddress localAddress, long timeoutMillis) throws TimeoutException {
        long bounded = Math.max(1L, timeoutMillis);
        awaitReady(connectLocalAsync(localAddress), localAddress, bounded);
    }

    public Future<Void> connectLocalAsync(@NonNull LocalAddress localAddress) {
        return connectLocalAsync(localAddress, 0L);
    }

    public CompletableFuture<Void> connectLocalAsync(@NonNull LocalAddress localAddress, long deadlineNanos) {
        validateClientConfig(true);
        CompletableFuture<Void> carrierFuture = beginLocalConnect(localAddress);
        return chainHandshakeReady(carrierFuture, localAddress);
    }

    public Future<Void> connectAsync(@NonNull InetSocketAddress remoteEp) {
        return connectAsync(remoteEp, 0L);
    }

    public CompletableFuture<Void> connectAsync(@NonNull InetSocketAddress remoteEp, long deadlineNanos) {
        validateClientConfig(false);
        if (config.isReliableNative()) {
            return beginNativeConnect(remoteEp, false, deadlineNanos);
        }
        CompletableFuture<Void> tcpFuture = beginTcpConnect(remoteEp);
        return chainHandshakeReady(tcpFuture, remoteEp);
    }

    private synchronized CompletableFuture<Void> beginNativeConnect(InetSocketAddress remoteEp,
                                                                    boolean reconnect,
                                                                    long deadlineNanos) {
        checkNotClosed();
        if (isConnected()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> existing = nativeConnectPromise;
        if (existing != null && !existing.isDone()) {
            return existing;
        }
        if (deadlineNanos != 0L && deadlineNanos - System.nanoTime() <= 0L) {
            CompletableFuture<Void> failed = new CompletableFuture<Void>();
            failed.completeExceptionally(new TimeoutException("Transport reliable connect deadline exceeded"));
            return failed;
        }
        TcpClientConfig tcpConf = config.getTcpClientConfig();
        if (tcpConf.getReactorName() == null) {
            tcpConf.setReactorName(Sockets.ReactorNames.RPC);
        }
        this.localCarrierTarget = null;
        this.currentAttemptReconnect = reconnect;
        if (reconnect) {
            NEventArgs<InetSocketAddress> args = new NEventArgs<InetSocketAddress>(
                    ifNull(connectingEp, remoteEp != null ? remoteEp : tcpConf.getServerEndpoint()));
            publishEvent(onReconnecting, args);
            remoteEp = connectingEp = args.getValue();
        }
        final InetSocketAddress targetTcp = remoteEp;
        tcpConf.setServerEndpoint(targetTcp);

        final long attemptGen = sessionGeneration.incrementAndGet();
        final CompletableFuture<Void> readyFuture = new CompletableFuture<Void>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    ChannelFuture of = nativeOpenFuture;
                    if (of != null) {
                        of.cancel(mayInterruptIfRunning);
                    }
                }
                return cancelled;
            }
        };
        this.nativeConnectPromise = readyFuture;

        MultiplexSessionPool pool = resolveNativeParentPool();
        InetSocketAddress targetUdp = config.getUdpEndpoint() != null ? config.getUdpEndpoint() : targetTcp;
        MultiplexCarrierAdapter adapter = config.getCarrierAdapter();
        int innerMtu = config.getUdpMtu();
        if (adapter != null && !config.isUdpCarrierDisabled()) {
            int outerHeader = adapter.outerUdpHeaderBytes(targetUdp);
            if (innerMtu - outerHeader < 256) {
                readyFuture.completeExceptionally(new IllegalArgumentException(
                        "Configured MTU too small for outer carrier header: mtu=" + innerMtu + ", header=" + outerHeader));
                return readyFuture;
            }
            innerMtu -= outerHeader;
        }
        String carrierKey = adapter != null ? adapter.carrierIdentityKey() : "";
        EgressConfig egress = resolveEffectiveEgress(tcpConf);
        int connectTimeoutMs = Math.max(500, tcpConf.getConnectTimeoutMillis());
        long effDeadline = deadlineNanos != 0L ? deadlineNanos
                : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs);
        ControlTimingPolicy policy = config.getControlTimingPolicy() != null
                ? config.getControlTimingPolicy() : ControlTimingPolicy.RPC_DEFAULT;
        MultiplexSessionConfig sessionConfig = new MultiplexSessionConfig(
                targetTcp,
                config.isUdpCarrierDisabled() ? null : targetUdp,
                config.isFixedUdpTarget(),
                localPeerId,
                config.getAuthSecret().getBytes(StandardCharsets.UTF_8),
                config.getRouteId(),
                config.getConfigGeneration(),
                RssProfile.DAILY_ID,
                "daily",
                UdpCarrierMode.DIRECT,
                innerMtu,
                SecurityMode.FAST,
                true,
                0,
                config.getMaxBusinessInflateBytes(),
                egress,
                config.getMaxStreamsPerSession(),
                1,
                MultiplexSessionPool.DEFAULT_IDLE_TIMEOUT_MILLIS,
                connectTimeoutMs,
                false,
                0,
                0,
                MultiplexSessionConfig.DEFAULT_UDP_HOP_INTERVAL_MILLIS,
                policy,
                config.getRoleTag(),
                config.isUdpCarrierDisabled(),
                carrierKey,
                Math.max(1, config.getMaxSessionsPerKey()));

        EventLoop loop = Sockets.reactor(tcpConf.getReactorName(), true).next();
        final FrameMemoryBudget inboundBudget = config.getInboundFrameBudget() != null
                ? config.getInboundFrameBudget() : FrameMemoryBudget.GLOBAL_INBOUND;
        final FrameMemoryBudget outboundBudget = config.getOutboundFrameBudget() != null
                ? config.getOutboundFrameBudget() : FrameMemoryBudget.GLOBAL_OUTBOUND;
        final DefaultTransportSession[] holder = new DefaultTransportSession[1];
        byte[] serviceMeta = config.getServiceId().getBytes(StandardCharsets.UTF_8);
        final long openStartNanos = System.nanoTime();
        final String roleTag = normalizeRoleTag(config.getRoleTag());
        ChannelFuture openFuture = pool.openStream(
                loop,
                sessionConfig,
                MultiplexSocketSnapshot.fromTransportConfig(config, false),
                null,
                null,
                serviceMeta,
                null,
                false,
                streamCh -> {
                    ChannelPipeline p = streamCh.pipeline();
                    int hb = tcpConf.getHeartbeatTimeout();
                    if (hb > 0) {
                        p.addLast("coreIdle", new IdleStateHandler(hb, Math.max(1, hb / 2), 0));
                    }
                    p.addLast("coreFrameDecoder",
                            new CoreFrameDecoder(config.getMaxFrameBytes(), inboundBudget));
                    DefaultTransportSession created = new DefaultTransportSession(
                            streamCh.openId(),
                            localPeerId,
                            null, // Native ACK carries no server peerId; never spoof local peerId.
                            streamCh,
                            streamCh,
                            outboundBudget,
                            streamCh.localAddress() instanceof InetSocketAddress ? (InetSocketAddress) streamCh.localAddress() : null,
                            targetTcp,
                            config.getMaxFrameBytes(),
                            false, // preserve legacy isAdaptiveUdpNegotiated() semantics
                            null,
                            null,
                            true,
                            true,
                            false,
                            egress.getTcpCodec());
                    holder[0] = created;
                    p.addLast("coreSession", new ClientSessionHandler(created, attemptGen));
                },
                effDeadline,
                adapter);
        this.nativeOpenFuture = openFuture;
        openFuture.addListener((ChannelFutureListener) f -> {
            nativeOpenFuture = null;
            if (!f.isSuccess()) {
                Throwable err = f.cause() != null ? f.cause() : new ClientDisconnectedException(targetTcp);
                if (org.rx.diagnostic.DiagnosticMetrics.isEnabled()) {
                    double ms = Math.max(0D, (System.nanoTime() - openStartNanos) / 1_000_000.0D);
                    String outcome = err instanceof TimeoutException ? "timeout" : "error";
                    org.rx.diagnostic.DiagnosticMetrics.record("rx.core.stream.open.ms", ms, "role=" + roleTag + ",outcome=" + outcome);
                }
                DefaultTransportSession aborted = holder[0];
                if (aborted != null) {
                    aborted.close();
                }
                if (attemptGen == sessionGeneration.get()) {
                    onConnectFailure(targetTcp, reconnect, err);
                    readyFuture.completeExceptionally(err);
                    if (reconnect && isShouldReconnect()) {
                        scheduleNativeReconnect(targetTcp, err);
                    }
                } else {
                    readyFuture.completeExceptionally(err);
                }
                return;
            }
            DefaultTransportSession created = holder[0];
            if (created == null || isClosed() || readyFuture.isCancelled() || attemptGen != sessionGeneration.get()) {
                if (created != null) {
                    created.close();
                }
                readyFuture.completeExceptionally(new CancellationException("transport client closed or superseded"));
                return;
            }
            nativeReconnectDelayMs = 0L;
            connectingEp = null;
            reconnectLogState.reset();
            boolean wasReconnect = currentAttemptReconnect || hasEstablishedSession;
            hasEstablishedSession = true;
            currentAttemptReconnect = false;
            created.markReady();
            this.session = created;
            created.sendControlFrame(TransportProtocol.FRAME_READY, 0L, false);
            if (!readyFuture.complete(null)) {
                created.close();
                return;
            }
            if (org.rx.diagnostic.DiagnosticMetrics.isEnabled()) {
                double ms = Math.max(0D, (System.nanoTime() - openStartNanos) / 1_000_000.0D);
                org.rx.diagnostic.DiagnosticMetrics.record("rx.core.stream.open.ms", ms, "role=" + roleTag + ",outcome=ok");
            }
            publishEventAsync(onSessionReady, new NEventArgs<TransportSession>(created));
            if (wasReconnect) {
                publishEventAsync(onReconnected, EventArgs.EMPTY);
            } else {
                publishEventAsync(onConnected, EventArgs.EMPTY);
            }
        });
        return readyFuture;
    }

    private static String normalizeRoleTag(String role) {
        if ("pooled".equals(role) || "event".equals(role) || "data".equals(role)) {
            return role;
        }
        return "other";
    }

    private MultiplexSessionPool resolveNativeParentPool() {
        MultiplexSessionPool injected = config.getParentSessionPool();
        if (injected != null) {
            return injected;
        }
        MultiplexSessionPool owned = this.ownedNativePool;
        if (owned != null) {
            return owned;
        }
        synchronized (this) {
            if (this.ownedNativePool == null) {
                RecoveryMemoryBudget budget = config.getRecoveryMemoryBudget() != null
                        ? config.getRecoveryMemoryBudget() : RecoveryMemoryBudget.GLOBAL;
                this.ownedNativePool = new MultiplexSessionPool(Math.max(1, config.getMaxSessionsPerKey()), budget);
            }
            return this.ownedNativePool;
        }
    }

    private void scheduleNativeReconnect(InetSocketAddress endpoint, Throwable cause) {
        if (!isShouldReconnect()) {
            return;
        }
        long previous = nativeReconnectDelayMs;
        long delay = previous >= 5000L ? 5000L : Math.max(previous * 2L, 100L);
        nativeReconnectDelayMs = delay;
        onReconnectRetry(endpoint, delay, cause);
        Sockets.setPriorityTimeout(() -> {
            if (isShouldReconnect()) {
                beginNativeConnect(endpoint, true, 0L);
            }
        }, delay, this, Constants.TIMER_REPLACE_FLAG, err ->
                Tasks.dispatchCriticalFinalization(null, () -> {
                    if (isShouldReconnect()) {
                        beginNativeConnect(endpoint, true, 0L);
                    }
                }, "native-reconnect:" + endpoint));
    }

    private void awaitReady(Future<Void> future, SocketAddress target, long timeoutMillis) throws TimeoutException {
        int blockToken = future.isDone() ? 0
                : ThreadPool.beforeManagedBlock(ThreadPool.BlockReason.DEPENDENCY, asyncScheduler());
        try {
            future.get(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw InvalidException.sneaky(e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                throw (TimeoutException) cause;
            }
            TimeoutException ex = new TimeoutException(MessageFormatter.format("{} connect {} fail", this, target).getMessage());
            ex.initCause(cause);
            throw ex;
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        } catch (CancellationException e) {
            TimeoutException ex = new TimeoutException(MessageFormatter.format("{} connect {} cancelled", this, target).getMessage());
            ex.initCause(e);
            throw ex;
        } finally {
            ThreadPool.afterManagedBlock(blockToken);
        }
    }

    private CompletableFuture<Void> chainHandshakeReady(CompletableFuture<Void> connectFuture, SocketAddress target) {
        CompletableFuture<Void> readyFuture = new CompletableFuture<Void>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                boolean cancelled = super.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    connectFuture.cancel(mayInterruptIfRunning);
                    CompletableFuture<TransportSession> hs = handshakePromise;
                    if (hs != null && !hs.isDone()) {
                        hs.cancel(mayInterruptIfRunning);
                    }
                }
                return cancelled;
            }
        };
        connectFuture.whenComplete((r, err) -> {
            if (err != null) {
                readyFuture.completeExceptionally(err);
                return;
            }
            DefaultTransportSession active = session;
            if (active != null && active.isConnected()) {
                readyFuture.complete(null);
                return;
            }
            CompletableFuture<TransportSession> hs = handshakePromise;
            if (hs == null) {
                readyFuture.completeExceptionally(new ClientDisconnectedException(target));
                return;
            }
            hs.whenComplete((s, hsErr) -> {
                if (hsErr != null) {
                    readyFuture.completeExceptionally(hsErr);
                } else {
                    readyFuture.complete(null);
                }
            });
        });
        return readyFuture;
    }

    private void validateClientConfig(boolean localCarrier) {
        config.validateSecurity(false, localCarrier);
    }

    private EgressConfig resolveEffectiveEgress(TcpClientConfig tcpConf) {
        return config.resolveEffectiveEgress(tcpConf);
    }

    private synchronized CompletableFuture<Void> beginLocalConnect(@NonNull LocalAddress localAddress) {
        CompletableFuture<Void> promise = currentConnectPromise();
        if (promise != null && !promise.isDone()) {
            return promise;
        }
        TcpClientConfig tcpConf = config.getTcpClientConfig();
        if (tcpConf.getReactorName() == null) {
            tcpConf.setReactorName(Sockets.ReactorNames.RPC);
        }
        tcpConf.setEnableReconnect(false);
        this.localCarrierTarget = localAddress;
        handshakePromise = new CompletableFuture<TransportSession>();
        return beginConnect(Sockets.bootstrap(tcpConf, localAddress, ch -> initChannel(ch, tcpConf, true)));
    }

    private synchronized CompletableFuture<Void> beginTcpConnect(@NonNull InetSocketAddress remoteEp) {
        CompletableFuture<Void> promise = currentConnectPromise();
        TcpClientConfig tcpConf = config.getTcpClientConfig();
        InetSocketAddress currentEp = tcpConf.getServerEndpoint();
        if (promise != null && !promise.isDone()) {
            if (currentEp != null && !currentEp.equals(remoteEp)) {
                throw new InvalidException("{} is connecting {}", this, currentEp);
            }
            return promise;
        }

        if (tcpConf.getReactorName() == null) {
            tcpConf.setReactorName(Sockets.ReactorNames.RPC);
        }
        this.localCarrierTarget = null;
        tcpConf.setServerEndpoint(remoteEp);
        handshakePromise = new CompletableFuture<TransportSession>();
        return beginConnect(Sockets.bootstrap(tcpConf, ch -> initChannel(ch, tcpConf, false)));
    }

    private void initChannel(Channel ch, TcpClientConfig tcpConf, boolean localCarrier) {
        ChannelPipeline pipeline = ch.pipeline();
        EgressConfig egress = localCarrier ? EgressConfig.none() : resolveEffectiveEgress(tcpConf);
        if (!localCarrier) {
            TransportPipeline.installPhysicalClientEgress(pipeline, egress);
            // Only apply explicit non-conflicting legacy SocketConfig flags (TLS / outer SOCKS carrier / NetIo diag)
            // without letting Sockets install duplicate zlib or legacy cipher when Core owns them (T04).
            org.rx.bean.FlagsEnum<org.rx.net.TransportFlags> flags = tcpConf.getTransportFlags();
            if (flags != null && (flags.has(org.rx.net.TransportFlags.TLS)
                    || flags.has(org.rx.net.TransportFlags.CIPHER_READ)
                    || flags.has(org.rx.net.TransportFlags.CIPHER_WRITE)
                    || flags.has(org.rx.net.TransportFlags.COMPRESS_READ)
                    || flags.has(org.rx.net.TransportFlags.COMPRESS_WRITE))) {
                Sockets.addTcpClientHandler(ch, tcpConf, tcpConf.getServerEndpoint());
            } else {
                org.rx.diagnostic.DiagnosticMetrics.installNetIoHandler(pipeline,
                        org.rx.diagnostic.DiagnosticMetrics.netComponent(tcpConf, org.rx.diagnostic.DiagnosticMetrics.NET_TRANSPORT_CLIENT));
                if (tcpConf.getSocksCarrierProxy() != null) {
                    org.rx.net.socks.RssSocksCarrier.installTcp(ch, tcpConf.getSocksCarrierProxy(),
                            tcpConf.getServerEndpoint(), tcpConf.getConnectTimeoutMillis(), 0);
                }
            }
        } else {
            ch.attr(EgressCodec.ATTR_SELECTED).set(EgressCodec.NONE);
        }
        int hb = tcpConf.getHeartbeatTimeout();
        if (hb > 0) {
            pipeline.addLast("coreIdle", new IdleStateHandler(hb, Math.max(1, hb / 2), 0));
        }
        pipeline.addLast("coreHandshake", new ClientHandshakeHandler(tcpConf, egress.getTcpCodec(), localCarrier));
    }

    public void send(@NonNull ByteBuf payload) {
        DefaultTransportSession active = ensureConnectedSession(payload);
        active.send(payload);
    }

    public ChannelFuture sendAsync(@NonNull ByteBuf payload) {
        DefaultTransportSession active = session;
        if (active == null || !active.isConnected()) {
            try {
                active = ensureConnectedSession(payload);
            } catch (ClientDisconnectedException e) {
                Channel ch = getChannel();
                if (ch != null) {
                    return ch.newFailedFuture(e);
                }
                throw e;
            }
        }
        return active.sendAsync(payload);
    }

    private DefaultTransportSession ensureConnectedSession(ByteBuf payloadToReleaseOnError) {
        DefaultTransportSession active = session;
        if (active != null && active.isConnected()) {
            return active;
        }
        synchronized (this) {
            active = session;
            if (active == null || !active.isConnected()) {
                if (isShouldReconnect()) {
                    if (!FluentWait.polling(config.getTcpClientConfig().getWaitConnectMillis()).awaitTrue(w -> isConnected())) {
                        if (config.isReliableNative()) {
                            scheduleNativeReconnect(config.getTcpClientConfig().getServerEndpoint(), null);
                        } else {
                            reconnectAsync();
                        }
                        payloadToReleaseOnError.release();
                        throw new ClientDisconnectedException(this);
                    }
                }
                active = session;
                if (active == null || !active.isConnected()) {
                    payloadToReleaseOnError.release();
                    throw new ClientDisconnectedException(this);
                }
            }
            return active;
        }
    }

    @Override
    protected synchronized boolean isShouldReconnect() {
        return !isClosed() && localCarrierTarget == null && config.getTcpClientConfig().isEnableReconnect() && !isConnected();
    }

    @Override
    protected SocketAddress resolveConnectEndpoint(boolean reconnect) {
        currentAttemptReconnect = reconnect;
        if (localCarrierTarget != null) {
            return localCarrierTarget;
        }
        if (reconnect) {
            handshakePromise = new CompletableFuture<TransportSession>();
            NEventArgs<InetSocketAddress> args = new NEventArgs<InetSocketAddress>(
                    ifNull(connectingEp, config.getTcpClientConfig().getServerEndpoint()));
            publishEvent(onReconnecting, args);
            return connectingEp = args.getValue();
        }
        return config.getTcpClientConfig().getServerEndpoint();
    }

    @Override
    protected SocketAddress resolveLocalEndpoint() {
        return localCarrierTarget != null ? null : config.getTcpClientConfig().getLocalAddress();
    }

    @Override
    protected void onConnectSuccess(SocketAddress endpoint, boolean reconnect, Channel channel) {
        if (endpoint instanceof InetSocketAddress) {
            InetSocketAddress ep = (InetSocketAddress) endpoint;
            connectingEp = null;
            reconnectLogState.reset();
            config.getTcpClientConfig().setServerEndpoint(ep);
            if (reconnect) {
                Sockets.logReconnectSuccess(log, this, ep, true);
            }
        }
    }

    @Override
    protected void onConnectFailure(SocketAddress endpoint, boolean reconnect, Throwable cause) {
        Sockets.logConnectFailure(log, this, endpoint, reconnect, cause, true);
    }

    @Override
    protected void onReconnectRetry(SocketAddress endpoint, long delayMs, Throwable cause) {
        Sockets.logReconnectRetry(log, reconnectLogState, this, endpoint, delayMs, cause, true);
    }

    @Override
    protected void dispose() {
        config.getTcpClientConfig().setEnableReconnect(false);
        CancellationException cancelled = new CancellationException("transport client closed");
        cancelPendingConnect(cancelled);
        ChannelFuture of = nativeOpenFuture;
        nativeOpenFuture = null;
        if (of != null) {
            of.cancel(true);
        }
        CompletableFuture<Void> ncp = nativeConnectPromise;
        if (ncp != null && !ncp.isDone()) {
            ncp.completeExceptionally(cancelled);
        }
        CompletableFuture<TransportSession> hs = handshakePromise;
        if (hs != null && !hs.isDone()) {
            hs.completeExceptionally(cancelled);
        }
        DefaultTransportSession current = session;
        session = null;
        if (current != null) {
            current.close();
        } else {
            Sockets.closeOnFlushed(getChannel());
        }
        MultiplexSessionPool owned = ownedNativePool;
        ownedNativePool = null;
        if (owned != null) {
            quietly(owned::close);
        }
    }

    private void onChannelClosed(Channel ch, DefaultTransportSession closedSession, long closedGen) {
        if (closedGen > 0L && closedGen != sessionGeneration.get()) {
            if (closedSession != null) {
                closedSession.markDisconnected();
            }
            return;
        }
        if (closedSession != null) {
            closedSession.markDisconnected();
            if (session == closedSession) {
                session = null;
            }
        }
        CompletableFuture<TransportSession> hs = handshakePromise;
        if (hs != null && !hs.isDone() && getChannel() == ch) {
            hs.completeExceptionally(new ClientDisconnectedException(
                    localCarrierTarget != null ? localCarrierTarget : config.getTcpClientConfig().getServerEndpoint()));
        }
        publishEvent(onDisconnected, EventArgs.EMPTY);
        if (isShouldReconnect()) {
            if (config.isReliableNative()) {
                scheduleNativeReconnect(config.getTcpClientConfig().getServerEndpoint(), null);
            } else {
                reconnectAsync();
            }
        }
    }

    private void handleError(ChannelHandlerContext ctx, Throwable cause) {
        log.error("transport client error {}", ctx.channel().remoteAddress(), cause);
        if (!ctx.channel().isActive()) {
            return;
        }
        NEventArgs<Throwable> args = new NEventArgs<Throwable>(cause);
        quietly(() -> publishEvent(onError, args));
        if (args.isCancel()) {
            return;
        }
        Sockets.closeOnFlushed(ctx.channel());
    }

    private final class ClientHandshakeHandler extends ByteToMessageDecoder {
        private final TcpClientConfig tcpConf;
        private final EgressCodec egressCodec;
        private final boolean localCarrier;
        private final long proposedSessionId = TransportProtocol.randomSessionId();
        private final byte[] clientNonce = TransportProtocol.randomBytes(TransportProtocol.CLIENT_NONCE_BYTES);
        private final boolean requestAdaptive;
        private final boolean requestDeferredAdaptive;
        private final boolean requestCompress;
        private final boolean requestAead;
        private ScheduledFuture<?> timeoutTask;
        private boolean completed;

        ClientHandshakeHandler(TcpClientConfig tcpConf, EgressCodec egressCodec, boolean localCarrier) {
            this.tcpConf = tcpConf;
            this.egressCodec = egressCodec == null ? EgressCodec.NONE : egressCodec;
            this.localCarrier = localCarrier;
            boolean wantAdaptive = config.isEnableAdaptiveUdp() && tcpConf.getSocksCarrierProxy() == null;
            this.requestAdaptive = wantAdaptive && !localCarrier;
            this.requestDeferredAdaptive = wantAdaptive && localCarrier;
            this.requestCompress = config.isEnableCompression();
            this.requestAead = config.isEnableEncryption();
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            int flags = 0;
            if (requestAdaptive || requestDeferredAdaptive) {
                flags |= TransportProtocol.FLAG_ADAPTIVE_UDP
                        | TransportProtocol.FLAG_UDP_FIRST
                        | TransportProtocol.encodeProfileFlag(org.rx.net.rss.profile.RssProfile.DAILY_ID);
            }
            if (requestCompress) {
                flags |= TransportProtocol.FLAG_COMPRESS;
            }
            if (requestAead) {
                flags |= TransportProtocol.FLAG_AEAD;
            }
            ByteBuf hello = TransportProtocol.encodeHello(ctx.alloc(), flags, egressCodec, config.getCompressionLevel(),
                    config.getUdpMtu(), proposedSessionId, clientNonce, localPeerId, config.getAuthSecret());
            ctx.writeAndFlush(hello);
            int timeoutMs = Math.max(500, Math.min(config.getHandshakeTimeoutMillis(),
                    Math.max(500, tcpConf.getConnectTimeoutMillis())));
            timeoutTask = ctx.executor().schedule(() -> {
                if (!completed) {
                    failHandshake(ctx, new TimeoutException("Transport handshake timeout"));
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
            super.channelActive(ctx);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            TransportProtocol.HelloAck ack;
            try {
                ack = TransportProtocol.tryDecodeHelloAck(in);
            } catch (RuntimeException bad) {
                failHandshake(ctx, bad);
                return;
            }
            if (ack == null) {
                return;
            }
            boolean requireAuth = config.isEnableEncryption() || TransportProtocol.hasAuthSecret(config.getAuthSecret());
            boolean serverSentAuth = (ack.flags & TransportProtocol.FLAG_AUTH) != 0;
            if (requireAuth) {
                if (!serverSentAuth || !TransportProtocol.verifyHelloAckAuth(config.getAuthSecret(), clientNonce, ack)) {
                    failHandshake(ctx, new SecurityException("Transport server handshake authentication failed"));
                    return;
                }
            } else if (serverSentAuth) {
                failHandshake(ctx, new SecurityException("Transport server sent authenticated handshake without client authSecret"));
                return;
            }
            if (ack.egressCode != egressCodec.wireCode()) {
                failHandshake(ctx, new SecurityException("Transport server egress mode mismatch: expected="
                        + egressCodec.wireCode() + " actual=" + ack.egressCode));
                return;
            }
            boolean useAead = (ack.flags & TransportProtocol.FLAG_AEAD) != 0;
            if (requestAead && !useAead) {
                failHandshake(ctx, new SecurityException("Transport server downgraded required AEAD encryption"));
                return;
            }
            if (useAead && (!TransportProtocol.hasAuthSecret(config.getAuthSecret())
                    || config.effectiveSecurityMode() == org.rx.net.SecurityMode.NONE)) {
                failHandshake(ctx, new SecurityException("Transport server enabled AEAD without FAST authSecret"));
                return;
            }
            boolean useCompress = requestCompress && (ack.flags & TransportProtocol.FLAG_COMPRESS) != 0;
            int negotiatedCompLevel = useCompress ? Math.max(1, Math.min(9, ack.compressionLevel > 0 ? ack.compressionLevel : config.getCompressionLevel())) : 0;

            completed = true;
            cancelTimeout();

            boolean adaptive = requestAdaptive
                    && (ack.flags & TransportProtocol.FLAG_ADAPTIVE_UDP) != 0
                    && ack.serverUdpPort > 0;
            boolean deferredAdaptive = requestDeferredAdaptive
                    && (ack.flags & TransportProtocol.FLAG_ADAPTIVE_UDP) != 0;
            int negotiatedMtu = RssUdpMtuBudget.negotiate(config.getUdpMtu(), ack.udpMtu);
            Channel ch = ctx.channel();
            ChannelPipeline p = ctx.pipeline();

            ByteBuf leftover = in.isReadable() ? in.readRetainedSlice(in.readableBytes()) : null;
            byte[] adaptiveKey = null;
            AdaptiveTcpHandler adaptiveHandler = null;
            if (adaptive) {
                adaptiveKey = TransportProtocol.deriveAdaptiveKey(config.getAuthSecret(),
                        ack.sessionId, clientNonce, ack.serverNonce);
                int ackProfile = TransportProtocol.decodeProfileFlag(ack.flags);
                AdaptiveTcpHandler.install(ch, ack.sessionId, adaptiveKey, null,
                        ack.serverUdpPort, ack.serverUdpPort, ackProfile, false, null, negotiatedMtu);
                adaptiveHandler = p.get(AdaptiveTcpHandler.class);
            } else if (deferredAdaptive) {
                adaptiveKey = TransportProtocol.deriveAdaptiveKey(config.getAuthSecret(),
                        ack.sessionId, clientNonce, ack.serverNonce);
                AdaptiveTcpHandler.installDeferred(ch, ack.sessionId, adaptiveKey, false, negotiatedMtu);
                adaptiveHandler = p.get(AdaptiveTcpHandler.class);
            }

            if (useAead) {
                byte[] aeadMaterial = TransportProtocol.deriveAeadKeyMaterial(config.getAuthSecret(),
                        ack.sessionId, clientNonce, ack.serverNonce);
                try {
                    TransportPipeline.installStreamAead(p, null, TransportPipeline.CORE_AEAD, true, aeadMaterial);
                } finally {
                    Arrays.fill(aeadMaterial, (byte) 0);
                }
            }
            if (useCompress) {
                int maxInflate = Math.max(config.getMaxFrameBytes() + 64 * 1024, config.getMaxBusinessInflateBytes());
                TransportPipeline.installStreamCompression(p, null,
                        TransportPipeline.CORE_ZIP_DECODER, TransportPipeline.CORE_ZIP_ENCODER,
                        true, true, negotiatedCompLevel, maxInflate, false);
            }

            boolean wasReconnect = currentAttemptReconnect || hasEstablishedSession;
            hasEstablishedSession = true;
            currentAttemptReconnect = false;
            long gen = sessionGeneration.incrementAndGet();
            DefaultTransportSession created = new DefaultTransportSession(ack.sessionId, localPeerId,
                    ack.peerId, ch, null, config.getOutboundFrameBudget(), null, null,
                    config.getMaxFrameBytes(), adaptive || deferredAdaptive, adaptiveHandler,
                    adaptiveKey, requireAuth, useAead, useCompress, egressCodec);
            created.markReady();
            p.addLast("coreFrameDecoder", new CoreFrameDecoder(config.getMaxFrameBytes(), config.getInboundFrameBudget()));
            p.addLast("coreSession", new ClientSessionHandler(created, gen));

            String firstPostHandler = (adaptive || deferredAdaptive) ? "rssAdaptiveLength"
                    : (useAead ? "coreAead" : (useCompress ? "coreZipDecoder" : "coreFrameDecoder"));
            p.remove(this);

            // Tell server our post-handshake stack is installed before server sends business frames.
            created.sendControlFrame(TransportProtocol.FRAME_READY, 0L, false);

            if (leftover != null) {
                forwardToHandler(p, firstPostHandler, leftover);
            }

            session = created;
            CompletableFuture<TransportSession> hs = handshakePromise;
            if (hs != null) {
                hs.complete(created);
            }
            publishEventAsync(onSessionReady, new NEventArgs<TransportSession>(created));
            if (wasReconnect) {
                publishEventAsync(onReconnected, EventArgs.EMPTY);
            } else {
                publishEventAsync(onConnected, EventArgs.EMPTY);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelTimeout();
            if (!completed) {
                failHandshake(ctx, new ClientDisconnectedException(
                        localCarrierTarget != null ? localCarrierTarget : tcpConf.getServerEndpoint()));
                onChannelClosed(ctx.channel(), null, 0L);
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cancelTimeout();
            failHandshake(ctx, cause);
        }

        private void failHandshake(ChannelHandlerContext ctx, Throwable cause) {
            completed = true;
            cancelTimeout();
            CompletableFuture<TransportSession> hs = handshakePromise;
            if (hs != null && !hs.isDone()) {
                hs.completeExceptionally(cause);
            }
            Sockets.closeOnFlushed(ctx.channel());
        }

        private void cancelTimeout() {
            ScheduledFuture<?> t = timeoutTask;
            if (t != null) {
                timeoutTask = null;
                t.cancel(false);
            }
        }
    }

    static void forwardToHandler(ChannelPipeline p, String targetHandlerName, ByteBuf leftover) {
        String prevName = null;
        for (String name : p.names()) {
            if (targetHandlerName.equals(name)) {
                break;
            }
            prevName = name;
        }
        ChannelHandlerContext prevCtx = prevName == null ? null : p.context(prevName);
        if (prevCtx != null) {
            prevCtx.fireChannelRead(leftover);
        } else {
            p.fireChannelRead(leftover);
        }
    }

    private final class ClientSessionHandler extends SimpleChannelInboundHandler<ByteBuf> {
        private final DefaultTransportSession bound;
        private final long generation;

        ClientSessionHandler(DefaultTransportSession bound, long generation) {
            super(false);
            this.bound = bound;
            this.generation = generation;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
            if (!frame.isReadable()) {
                frame.release();
                return;
            }
            bound.recordValidRx();
            byte type = frame.readByte();
            switch (type) {
                case TransportProtocol.FRAME_DATA:
                    bound.dispatchData(frame, receiveHandler);
                    break;
                case TransportProtocol.FRAME_PING:
                    try {
                        if (frame.readableBytes() >= 8) {
                            bound.handlePing(frame.readLong());
                        }
                    } finally {
                        frame.release();
                    }
                    break;
                case TransportProtocol.FRAME_PONG:
                    try {
                        if (frame.readableBytes() >= 8) {
                            bound.handlePong(frame.readLong());
                        }
                    } finally {
                        frame.release();
                    }
                    break;
                default:
                    frame.release();
                    break;
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            onChannelClosed(ctx.channel(), bound, generation);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt instanceof IdleStateEvent) {
                IdleStateEvent e = (IdleStateEvent) evt;
                switch (e.state()) {
                    case READER_IDLE:
                        log.warn("transport client heartbeat loss {}", ctx.channel().remoteAddress());
                        ctx.close();
                        break;
                    case WRITER_IDLE:
                        bound.sendPing();
                        break;
                    default:
                        break;
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            handleError(ctx, cause);
        }
    }
}
