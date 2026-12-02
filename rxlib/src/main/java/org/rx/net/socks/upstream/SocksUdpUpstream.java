package org.rx.net.socks.upstream;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.AttributeKey;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.CachePolicy;
import org.rx.core.ObjectPool;
import org.rx.core.Tasks;
import org.rx.core.cache.MemoryCache;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressConfig;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.rss.tcp.RssUdpFirstChannel;
import org.rx.net.rss.tcp.RssUdpFirstSession;
import org.rx.net.socks.Socks5Client;
import org.rx.net.socks.Socks5Client.Socks5UdpLease;
import org.rx.net.socks.Socks5Client.Socks5UdpSession;
import org.rx.net.socks.SocksUdpRelayHandler;
import org.rx.net.socks.Socks5UpstreamPoolManager;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksRpcCapabilities;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.UdpRelayControlMode;
import org.rx.net.socks.UdpRelayEndpoint;
import org.rx.net.socks.UdpRelayGroupOpenRequest;
import org.rx.net.socks.UdpRelayGroupOpenResult;
import org.rx.net.socks.UdpRelayGroupUpdateResult;
import org.rx.net.socks.UdpRelayAttributes;
import org.rx.net.socks.UdpRedundantSupport;
import org.rx.net.socks.UdpLeasePoolKey;
import org.rx.net.rss.udp.RssDatagramHandler;
import org.rx.net.rss.RssUdpMtuBudget;
import org.rx.net.transport.core.TransportCoreCarrier;
import org.rx.net.udp.UdpPortHoppingConfig;
import org.rx.net.udp.UdpPortHoppingMode;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import org.rx.net.support.UpstreamSupport;

import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.rx.core.Extends.tryClose;

@Slf4j
public class SocksUdpUpstream extends Upstream {
    private static final AttributeKey<ConcurrentMap<GroupCacheKey, SessionGroup>> ATTR_SESSION_GROUPS =
            AttributeKey.valueOf("socksUdpUpstreamSessionGroups");
    private static final AttributeKey<ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>>> ATTR_SESSION_INITS =
            AttributeKey.valueOf("socksUdpUpstreamSessionInits");
    private static final InetSocketAddress[] EMPTY_RELAY_ADDRESSES = new InetSocketAddress[0];
    private static final MemoryCache<UdpLeasePoolKey, Boolean> RPC_RELAY_GROUP_BREAKER = new MemoryCache<>();
    private static final ConcurrentMap<UdpLeasePoolKey, AtomicInteger> RPC_RELAY_GROUP_FAILURES = new ConcurrentHashMap<>();

    private final UpstreamSupport next;
    private final GroupCacheKey groupKey;

    public SocksUdpUpstream(InetSocketAddress dstEp, @NonNull SocksConfig config, @NonNull UpstreamSupport next) {
        super(dstEp, config);
        this.next = next;
        // A single local SOCKS UDP association can multiplex destinations; reuse group ONLY within matching
        // user/upstream/routeGeneration/profile/hop/MTU/controlMode, never leaking dynamic AttributeKey entries.
        int features = config.getDailyUdpFeatures();
        int effectiveMtu = config.isDailyUdp() ? config.resolveDailyUdpMtu() : config.getUdpMtu();
        AuthenticEndpoint ep = next.getEndpoint();
        String routeGen = ep == null ? null : ep.getParameters().get(UpstreamSupport.POOL_GENERATION);
        String epText = ep == null ? "" : Sockets.toString(ep.getEndpoint());
        String user = ep == null ? null : ep.getUsername();
        String trafficUser = ep == null ? null : ep.getParameters().get(org.rx.net.socks.SocksConnectionTagRegistry.PARAM_NAME);
        this.groupKey = new GroupCacheKey(routeGen, epText, user, trafficUser, features,
                config.isAdaptiveTcp(), config.getAdaptiveProfile(), config.effectiveClientEgressConfig(),
                config.isUdpHop(), config.isUdp2raw(), effectiveMtu, config.getUdpRelayControlMode());
    }

    private SessionGroup getBoundGroup(Channel channel) {
        ConcurrentMap<GroupCacheKey, SessionGroup> map = channel.attr(ATTR_SESSION_GROUPS).get();
        return map == null ? null : map.get(groupKey);
    }

    private void setBoundGroup(Channel channel, SessionGroup group) {
        ConcurrentMap<GroupCacheKey, SessionGroup> map = channel.attr(ATTR_SESSION_GROUPS).get();
        if (map == null) {
            if (group == null) {
                return;
            }
            ConcurrentMap<GroupCacheKey, SessionGroup> created = new ConcurrentHashMap<>(4);
            ConcurrentMap<GroupCacheKey, SessionGroup> existing = channel.attr(ATTR_SESSION_GROUPS).setIfAbsent(created);
            map = existing != null ? existing : created;
        }
        if (group == null) {
            map.remove(groupKey);
        } else {
            map.put(groupKey, group);
        }
    }

    private ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> initMap(Channel channel) {
        ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> map = channel.attr(ATTR_SESSION_INITS).get();
        if (map == null) {
            ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> created = new ConcurrentHashMap<>(4);
            ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> existing = channel.attr(ATTR_SESSION_INITS).setIfAbsent(created);
            map = existing != null ? existing : created;
        }
        return map;
    }

    private static final class GroupCacheKey {
        final String routeGeneration;
        final String endpointText;
        final String username;
        final String trafficUser;
        final int features;
        final boolean adaptiveTcp;
        final int adaptiveProfile;
        final EgressConfig egress;
        final boolean udpHop;
        final boolean udp2raw;
        final int effectiveMtu;
        final UdpRelayControlMode controlMode;
        final int hash;

        GroupCacheKey(String routeGeneration, String endpointText, String username, String trafficUser,
                      int features, boolean adaptiveTcp, int adaptiveProfile, EgressConfig egress,
                      boolean udpHop, boolean udp2raw, int effectiveMtu, UdpRelayControlMode controlMode) {
            this.routeGeneration = routeGeneration;
            this.endpointText = endpointText;
            this.username = username;
            this.trafficUser = trafficUser;
            this.features = features;
            this.adaptiveTcp = adaptiveTcp;
            this.adaptiveProfile = adaptiveProfile;
            this.egress = egress;
            this.udpHop = udpHop;
            this.udp2raw = udp2raw;
            this.effectiveMtu = effectiveMtu;
            this.controlMode = controlMode;
            this.hash = java.util.Objects.hash(routeGeneration, endpointText, username, trafficUser,
                    features, adaptiveTcp, adaptiveProfile, egress, udpHop, udp2raw, effectiveMtu, controlMode);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof GroupCacheKey)) return false;
            GroupCacheKey that = (GroupCacheKey) o;
            return features == that.features
                    && adaptiveTcp == that.adaptiveTcp
                    && adaptiveProfile == that.adaptiveProfile
                    && udpHop == that.udpHop
                    && udp2raw == that.udp2raw
                    && effectiveMtu == that.effectiveMtu
                    && controlMode == that.controlMode
                    && java.util.Objects.equals(egress, that.egress)
                    && java.util.Objects.equals(routeGeneration, that.routeGeneration)
                    && java.util.Objects.equals(endpointText, that.endpointText)
                    && java.util.Objects.equals(username, that.username)
                    && java.util.Objects.equals(trafficUser, that.trafficUser);
        }
    }

    public AuthenticEndpoint getServerEndpoint() {
        return next.getEndpoint();
    }

    public UdpLeasePoolKey poolKey() {
        return UdpLeasePoolKey.from(next.getEndpoint(), config, config.getReactorName());
    }

    public long resolveRelayIdleHintMillis() {
        Map<String, String> parameters = next.getEndpoint().getParameters();
        if (parameters == null) {
            return 0L;
        }
        String value = parameters.get("udpRelayIdleSeconds");
        if (value == null) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(value);
            return seconds <= 0 ? 0L : Math.max(0L, seconds * 1000L - 5000L);
        } catch (NumberFormatException e) {
            log.warn("invalid udpRelayIdleSeconds {} for {}", value, next.getEndpoint());
            return 0L;
        }
    }

    public InetSocketAddress getUdpRelayAddress(Channel channel) {
        SessionGroup group = activeGroup(channel);
        return group != null ? group.primaryRelayAddress() : null;
    }

    /** Returns the bound UDP-first datagram session for enhanced normal UDP, or {@code null} for plain/legacy paths. */
    public RssUdpFirstSession activeUdpFirstSession(Channel channel) {
        SessionGroup group = activeGroup(channel);
        if (group == null) {
            return null;
        }
        for (SessionHolder holder : group.holders) {
            if (holder != null && holder.udpFirstSession != null && !holder.udpFirstSession.isClosed()) {
                return holder.udpFirstSession;
            }
        }
        return null;
    }

    public boolean isUdpFirstDatagram() {
        return config instanceof SocksConfig && isUdpFirstDatagram((SocksConfig) config);
    }

    private boolean isUdpFirstDatagram(SocksConfig socksConfig) {
        if (socksConfig == null || !socksConfig.isAdaptiveTcp() || socksConfig.getAdaptiveProfile() < 1
                || next.isStandardSocks5()) {
            return false;
        }
        AuthenticEndpoint ep = next.getEndpoint();
        if (ep == null) {
            return false;
        }
        boolean wantPsk = socksConfig.getTransportFlags() != null
                && socksConfig.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
        if (wantPsk) {
            return socksConfig.getRssTcpPsk() != null || TransportCoreCarrier.configuredRssTcpPsk() != null;
        }
        String pwd = ep.getPassword() != null ? ep.getPassword() : socksConfig.getRssCoreAuthSecret();
        return pwd != null && !pwd.isEmpty();
    }

    public InetSocketAddress selectUdpRelayAddress(Channel channel) {
        return selectUdpRelayAddressAndRecord(channel, 0);
    }

    public InetSocketAddress selectUdpRelayAddressAndRecord(Channel channel, int bytes) {
        SessionGroup group = activeGroup(channel);
        if (group == null) {
            return null;
        }
        InetSocketAddress relayAddress = group.selectRelayAddress();
        if (bytes > 0) {
            group.recordBytes(bytes);
        }
        maintainGroup(channel, group);
        return relayAddress;
    }

    public boolean ownsUdpRelayAddress(Channel channel, InetSocketAddress sender) {
        SessionGroup group = activeGroup(channel);
        return group != null && group.containsRelayAddress(sender);
    }

    public InetSocketAddress[] snapshotUdpRelayAddresses(Channel channel) {
        SessionGroup group = activeGroup(channel);
        return group != null ? group.snapshotRelayAddresses() : EMPTY_RELAY_ADDRESSES;
    }

    public void recordUdpTraffic(Channel channel, int bytes) {
        if (bytes <= 0) {
            return;
        }
        SessionGroup group = activeGroup(channel);
        if (group == null) {
            return;
        }
        group.recordBytes(bytes);
        maintainGroup(channel, group);
    }

    private void maintainGroup(Channel channel, SessionGroup group) {
        maybeReplenishGroup(channel, group);
        maybeExpandGroup(channel, group);
        maybeHeartbeatGroup(channel, group);
    }

    private SessionGroup activeGroup(Channel channel) {
        SessionGroup group = getBoundGroup(channel);
        if (group == null) {
            return null;
        }
        if (group.isValid()) {
            return group;
        }
        invalidateGroup(channel, group, false, "stale-session");
        return null;
    }

    @Override
    public void initChannel(Channel channel) {
        initChannelAsync(channel);
    }

    @Override
    public CompletableFuture<Void> initChannelAsync(Channel channel) {
        SessionGroup group = getBoundGroup(channel);
        if (group != null && group.isValid()) {
            return CompletableFuture.completedFuture(null);
        }

        ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> inits = initMap(channel);
        CompletableFuture<SessionGroup> initFuture = inits.get(groupKey);
        if (initFuture != null) {
            return initFuture.thenApply(v -> null);
        }

        CompletableFuture<SessionGroup> created = new CompletableFuture<>();
        CompletableFuture<SessionGroup> existing = inits.putIfAbsent(groupKey, created);
        if (existing != null) {
            return existing.thenApply(v -> null);
        }

        if (config instanceof SocksConfig && isUdpFirstDatagram((SocksConfig) config)) {
            initUdpFirstDatagramAsync(channel, (SocksConfig) config, created);
            return created.thenApply(v -> null);
        }

        if (!Sockets.scheduler().tryExecute(() -> initializeSessionOffLoop(channel, created))) {
            inits.remove(groupKey, created);
            created.completeExceptionally(new RejectedExecutionException("UDP upstream init rejected by worker pool"));
        }
        return created.thenApply(v -> null);
    }

    private void initUdpFirstDatagramAsync(Channel channel, SocksConfig socksConfig,
                                           CompletableFuture<SessionGroup> future) {
        ChannelFuture connectFuture = RssUdpFirstSession.connectClient(
                channel.eventLoop(),
                socksConfig,
                next.getEndpoint(),
                next,
                null,
                true,
                null,
                null);
        connectFuture.addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                completeSessionInit(channel, future, null,
                        f.cause() != null ? f.cause() : new IOException("UDP-first datagram connect failed"));
                return;
            }
            RssUdpFirstSession session = ((RssUdpFirstChannel) f.channel()).session();
            InetSocketAddress logicalRelayAddr = resolveLogicalRelayAddress(session);
            int ttlMillis = RssUdpFirstSession.defaultDatagramTtlMillis(session.profile());
            UdpFirstDatagramBridge bridge = new UdpFirstDatagramBridge(session, logicalRelayAddr, ttlMillis);
            SessionGroup group = new SessionGroup(
                    new SessionHolder[]{SessionHolder.udpFirst(session, logicalRelayAddr)},
                    UdpPortHoppingMode.ROUND_ROBIN,
                    1,
                    null);
            group.udpFirstBridge = bridge;
            completeSessionInit(channel, future, group, null);
        });
    }

    private InetSocketAddress resolveLogicalRelayAddress(RssUdpFirstSession session) {
        InetSocketAddress peer = session.primaryUdpPeer();
        if (peer != null && !peer.isUnresolved()) {
            return peer;
        }
        AuthenticEndpoint ep = next.getEndpoint();
        if (ep != null) {
            InetSocketAddress inet = ep.getInetEndpoint();
            if (inet != null && !inet.isUnresolved()) {
                return inet;
            }
            int port = ep.requireEndpoint().getPort();
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), Math.max(1, port));
        }
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 1);
    }

    private boolean claimRelay(Channel channel, Socks5UdpLease lease, SocksRpcContract facade,
                               Socks5UpstreamPoolManager poolManager, SocksConfig socksConfig) {
        try {
            InetSocketAddress clientAddr = resolveClaimClientAddress(channel, lease);
            boolean ok = facade.claimUdpRelay(lease.getRelayPort(), clientAddr, SocksRpcContract.rpcToken());
            if (ok) {
                poolManager.onUdpRpcSuccess(poolKey());
                DiagnosticMetrics.record("socks.udp.lease.pool.claim.count", 1D,
                        "result=success");
                return true;
            }
            DiagnosticMetrics.record("socks.udp.lease.pool.claim.count", 1D,
                    "result=fail");
            poolManager.onUdpRpcFailure(poolKey(), socksConfig, "claim", null);
        } catch (Exception e) {
            DiagnosticMetrics.record("socks.udp.lease.pool.claim.count", 1D,
                    "result=error");
            poolManager.onUdpRpcFailure(poolKey(), socksConfig, "claim", e);
        }
        return false;
    }

    static InetSocketAddress resolveClaimClientAddress(Channel channel, Socks5UdpLease lease) {
        InetSocketAddress udpLocalAddr = channel.localAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) channel.localAddress() : null;
        if (udpLocalAddr == null) {
            return null;
        }

        if (udpLocalAddr.getAddress() != null && !udpLocalAddr.getAddress().isAnyLocalAddress()) {
            return udpLocalAddr;
        }

        InetSocketAddress tcpLocalAddr = lease != null && lease.getTcpControl() != null
                && lease.getTcpControl().localAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) lease.getTcpControl().localAddress() : null;
        if (tcpLocalAddr != null && tcpLocalAddr.getAddress() != null
                && !tcpLocalAddr.getAddress().isAnyLocalAddress()) {
            return new InetSocketAddress(tcpLocalAddr.getAddress(), udpLocalAddr.getPort());
        }
        return null;
    }

    private SessionHolder acquireHolder(Channel channel) {
        SocksConfig socksConfig = (SocksConfig) config;
        SocksRpcContract facade = next.getFacade();
        Socks5UpstreamPoolManager poolManager = Socks5UpstreamPoolManager.INSTANCE;
        if (socksConfig.isUdpLeasePoolEnabled() && facade != null && !poolManager.isUdpBreakerOpen(poolKey())) {
            Socks5UpstreamPoolManager.UdpLeasePool pool = poolManager.udpPool(this);
            if (pool != null) {
                ObjectPool.Lease<Socks5UdpLease> borrowed = pool.borrowLease();
                if (borrowed != null) {
                    if (claimRelay(channel, borrowed.get(), facade, poolManager, socksConfig)) {
                        return SessionHolder.pooled(pool, borrowed);
                    }
                    borrowed.discard();
                }
            }
        }

        return initSlowPath(channel);
    }

    private SessionGroup acquireGroup(Channel channel) {
        SessionGroup group = getBoundGroup(channel);
        if (group != null && group.isValid()) {
            return group;
        }
        if (group != null) {
            setBoundGroup(channel, null);
        }

        SocksConfig socksConfig = (SocksConfig) config;
        int hopCount = resolveInitialHopCount(socksConfig);
        SessionGroup rpcGroup = acquireRpcRelayGroup(channel, socksConfig, hopCount);
        if (rpcGroup != null) {
            return rpcGroup;
        }
        if (socksConfig.isDailyUdp()) {
            throw new IllegalStateException("UDP extensions require a negotiated hopping session");
        }
        if (hopCount <= 1) {
            return newSessionGroup(new SessionHolder[]{acquireHolder(channel)}, socksConfig, 1);
        }

        int minActive = Math.max(1, Math.min(hopCount, socksConfig.getUdpPortHoppingMinActiveHops()));
        SessionHolder[] holders = new SessionHolder[hopCount];
        int count = 0;
        Throwable lastError = null;
        for (int i = 0; i < hopCount; i++) {
            SessionHolder holder = null;
            try {
                holder = acquireHolder(channel);
                if (holder != null && holder.isValid() && !containsRelayAddress(holders, count, holder.relayAddr)) {
                    holders[count++] = holder;
                } else {
                    closeHolder(holder);
                }
            } catch (Throwable e) {
                lastError = e;
                closeHolder(holder);
                DiagnosticMetrics.record("socks.udp.porthop.acquire.count", 1D,
                        "result=fail,index=" + i + ",requested=" + hopCount);
            }
        }

        if (count < minActive) {
            for (int i = 0; i < count; i++) {
                closeHolder(holders[i]);
            }
            throw new IllegalStateException("UDP upstream port hopping acquire failed, active=" + count
                    + ", minActive=" + minActive, lastError);
        }
        if (count < hopCount) {
            DiagnosticMetrics.record("socks.udp.porthop.acquire.count", 1D,
                    "result=partial,active=" + count + ",requested=" + hopCount);
        } else {
            DiagnosticMetrics.record("socks.udp.porthop.acquire.count", 1D,
                    "result=success,active=" + count + ",requested=" + hopCount);
        }
        return newSessionGroup(Arrays.copyOf(holders, count), socksConfig, hopCount);
    }

    private SessionGroup acquireRpcRelayGroup(Channel channel, SocksConfig socksConfig, int hopCount) {
        UdpRelayControlMode mode = socksConfig.getUdpRelayControlMode();
        if (mode == UdpRelayControlMode.SOCKS5_COMPAT || mode == UdpRelayControlMode.RX_SOCKS5_BATCH) {
            return null;
        }
        if (next.isStandardSocks5()) {
            return null;
        }
        SocksRpcContract facade = next.getFacade();
        if (facade == null) {
            return handleRpcRelayGroupUnavailable(socksConfig, "facade-null", null);
        }
        UdpLeasePoolKey key = poolKey();
        if (mode == UdpRelayControlMode.AUTO && RPC_RELAY_GROUP_BREAKER.containsKey(key)) {
            DiagnosticMetrics.record("socks.udp.relay.control.mode.count", 1D,
                    "mode=socks5_compat,reason=breaker");
            return null;
        }

        int features = socksConfig.getDailyUdpFeatures();
        boolean daily = features != 0;
        if (!daily && mode == UdpRelayControlMode.AUTO
                && !socksConfig.isRssPrivateTransport()
                && socksConfig.isUdpLeasePoolEnabled()
                && hopCount <= 1) {
            // Preserve explicit legacy non-RSS UDP lease pool callers; RSS peers always prioritize RPC relay groups.
            return null;
        }
        if (!daily && mode == UdpRelayControlMode.AUTO
                && facade instanceof org.rx.net.socks.SocksRpcCapabilitiesCache.ControlReadiness
                && !((org.rx.net.socks.SocksRpcCapabilitiesCache.ControlReadiness) facade).isRpcControlReady()) {
            DiagnosticMetrics.record("socks.udp.relay.control.mode.count", 1D,
                    "mode=socks5_compat,reason=rpc-not-ready");
            return null;
        }
        String token = SocksRpcContract.rpcToken();
        try {
            org.rx.net.socks.SocksRpcCapabilitiesCache capCache = org.rx.net.socks.SocksRpcCapabilitiesCache.forFacade(facade);
            SocksRpcCapabilities capabilities = capCache != null
                    ? capCache.get(token, () -> facade.capabilities(token))
                    : facade.capabilities(token);
            if (capabilities == null || !capabilities.has(SocksRpcCapabilities.UDP_RELAY_GROUP)) {
                return handleRpcRelayGroupUnavailable(socksConfig, "unsupported", null);
            }

            int initialCount = Math.max(1, hopCount);
            int minActive = Math.max(1, Math.min(initialCount, socksConfig.getUdpPortHoppingMinActiveHops()));
            int maxRelayCount = socksConfig.isUdpPortHoppingAdaptive()
                    ? Math.max(initialCount, socksConfig.getUdpPortHoppingMaxHopCount())
                    : initialCount;
            maxRelayCount = Math.min(clampHopCount(maxRelayCount), Math.max(1, socksConfig.getUdpRelayControlMaxRelaysPerGroup()));
            if (capabilities.getMaxRelaysPerGroup() > 0) {
                maxRelayCount = Math.min(maxRelayCount, capabilities.getMaxRelaysPerGroup());
            }
            initialCount = Math.min(initialCount, maxRelayCount);
            minActive = Math.min(minActive, initialCount);

            UdpRelayGroupOpenRequest request = new UdpRelayGroupOpenRequest();
            request.setClientRequestId(java.util.UUID.randomUUID().toString());
            if (daily) {
                socksConfig.resolveUdpCarrierMode();
                if (!capabilities.has(SocksRpcCapabilities.SUPPORT_DAILY_UDP)) {
                    throw new IllegalStateException("Upstream does not support UDP extensions");
                }
                if (socksConfig.isUdp2raw() && next.getUdpClient() == null) {
                    throw new IllegalStateException("udp2raw carrier requires an explicit external UDP mapping");
                }
                if (next.getUdpClient() != null) {
                    if (socksConfig.isUdpHop() || !capabilities.has(SocksRpcCapabilities.FIXED_DATAGRAM_ENTRY)) {
                        throw new IllegalStateException("Fixed UDP ingress unavailable on this RSS peer");
                    }
                    request.setFixedEntry(true);
                }
                request.setDailyFeatures(features);
                if ((features & RssDatagramHandler.GAME_FEC) != 0) {
                    if (!capabilities.has(SocksRpcCapabilities.PROFILE_UDP_V2)) {
                        throw new IllegalStateException("RSS UDP profile v2 is required for game-fec");
                    }
                    request.setProfileVersion(2);
                } else if ((features & (RssDatagramHandler.GAME | RssDatagramHandler.WEAK)) != 0) {
                    if (!capabilities.has(SocksRpcCapabilities.PROFILE_UDP_V1)) {
                        throw new IllegalStateException("RSS UDP profile v1 is required");
                    }
                    request.setProfileVersion(capabilities.has(SocksRpcCapabilities.PROFILE_UDP_V2) ? 2 : 1);
                }
                if ((features & RssDatagramHandler.AES) != 0) {
                    if (!RssDatagramHandler.hasCipherKey()) {
                        throw new IllegalStateException("RSS_UDP_AES_KEY is required");
                    }
                }
                if (request.getProfileVersion() >= 1 || (features & RssDatagramHandler.AES) != 0) {
                    request.setClientSalt(java.util.UUID.randomUUID());
                }
                request.setUdpFragSupported(features != RssDatagramHandler.AES && capabilities.has(SocksRpcCapabilities.SUPPORT_UDP_FRAG));
                request.setUdpMtu(socksConfig.resolveDailyUdpMtu());
                // One logical relay with one (no-hop) or two (hopping) physical ingress ports.
                initialCount = minActive = 1;
                if (!socksConfig.isUdpHop() && !capabilities.has(SocksRpcCapabilities.SUPPORT_NO_HOP_UDP)) {
                    throw new IllegalStateException("Upstream cannot negotiate single-port UDP");
                }
                maxRelayCount = socksConfig.isUdpHop() ? 2 : 1;
            }
            request.setClientId(key.toString());
            request.setClientAddr(config.getSocksCarrierProxy() == null ? resolveRpcClientAddress(channel) : null);
            request.setFirstDestination((features & RssDatagramHandler.AES) == 0 ? destination : null);
            request.setInitialRelayCount(initialCount);
            request.setMinActiveRelays(minActive);
            request.setMaxRelayCount(maxRelayCount);
            request.setIdleTimeoutMillis(socksConfig.getUdpRelayGroupIdleMillis());

            UdpRelayGroupOpenResult result = facade.openUdpRelayGroup(request, token);
            if (result == null || !result.isSupported() || !result.isSuccess()) {
                String reason = result == null ? "null-result"
                        : !result.isSupported() ? "unsupported"
                        : result.getErrorCode();
                if ("unsupported".equals(reason) || "DAILY_DISABLED".equals(reason)
                        || "PROFILE_UNSUPPORTED".equals(reason) || "FIXED_ENTRY_UNAVAILABLE".equals(reason)) {
                    org.rx.net.socks.SocksRpcCapabilitiesCache.invalidateFacade(facade);
                }
                if (daily) {
                    throw new IllegalStateException("Failed to open both daily UDP ports: " + reason);
                }
                return handleRpcRelayGroupUnavailable(socksConfig, reason, null);
            }

            String controlToken = !daily && result.getToken() != null ? result.getToken() : token;
            RpcRelayGroupControl control = new RpcRelayGroupControl(facade, result.getGroupId(), controlToken);
            if (daily) {
                try {
                    return dailyGroup(control, result, request);
                } catch (Exception e) {
                    control.closeGroup();
                    throw e;
                }
            }
            SessionHolder[] holders = toRpcHolders(control, result.getRelays());
            if (holders.length < minActive) {
                control.closeGroup();
                return handleRpcRelayGroupUnavailable(socksConfig, "min-active", null);
            }
            onRpcRelayGroupSuccess(key);
            DiagnosticMetrics.record("socks.udp.relay.control.mode.count", 1D,
                    "mode=rss_rpc");
            return newSessionGroup(holders, socksConfig, initialCount, control);
        } catch (Throwable e) {
            org.rx.net.socks.SocksRpcCapabilitiesCache.invalidateFacade(facade);
            if (daily) {
                throw new IllegalStateException("Daily UDP negotiation failed", e);
            }
            onRpcRelayGroupFailure(key, socksConfig, "open", e);
            return handleRpcRelayGroupUnavailable(socksConfig, "error", e);
        }
    }

    private SessionGroup dailyGroup(RpcRelayGroupControl control, UdpRelayGroupOpenResult result, UdpRelayGroupOpenRequest request) throws Exception {
        InetSocketAddress primary = null, alias = null;
        for (UdpRelayEndpoint endpoint : result.getRelays()) {
            if (SocksRpcCapabilities.DAILY_HOP_ID.equals(endpoint.getRelayId())) {
                alias = normalizeRpcRelayAddress(endpoint.getRelayAddress());
            } else {
                primary = normalizeRpcRelayAddress(endpoint.getRelayAddress());
            }
        }
        boolean wantHop = ((SocksConfig) config).isUdpHop();
        if (primary == null) {
            throw new IllegalStateException("Daily UDP requires a primary relay port");
        }
        if (wantHop && (alias == null || primary.getPort() == alias.getPort())) {
            throw new IllegalStateException("Daily UDP requires two distinct relay ports");
        }
        if (!wantHop && (result.getRelays().size() != 1 || alias != null)) {
            throw new IllegalStateException("Upstream did not negotiate single-port UDP");
        }
        if (request.isFixedEntry()) {
            if (!result.isFixedEntry() || alias != null || result.getRelays().size() != 1) {
                throw new IllegalStateException("Peer did not establish a fixed UDP relay");
            }
            primary = next.getUdpClient();
        }
        // Only the proxy transport host is resolved here, on the existing off-loop RPC setup path.
        if (primary.isUnresolved()) {
            primary = Sockets.resolveUdpEndpointAsync(primary, config).get();
        }
        alias = !wantHop || alias == null ? primary : new InetSocketAddress(primary.getAddress(), alias.getPort());
        if (request.getProfileVersion() != 0 && (result.getProfileVersion() != request.getProfileVersion()
                || result.getSelectedFeatures() != request.getDailyFeatures())) {
            throw new IllegalStateException("Upstream did not negotiate the requested UDP profile");
        }
        int localMtu = ((SocksConfig) config).resolveDailyUdpMtu();
        int effectiveMtu = RssUdpMtuBudget.negotiate(localMtu, result.getUdpMtu());
        boolean fragEnabled = request.isUdpFragSupported() && result.isUdpFragEnabled();
        control.dailyWire = RssDatagramHandler.client(result.getToken(), primary, alias, effectiveMtu,
                request.getDailyFeatures(), request.getClientSalt(), result.getAuthSecret(), fragEnabled, request.isFixedEntry());
        SessionGroup group = new SessionGroup(new SessionHolder[]{SessionHolder.rpc(control, result.getGroupId(), primary)},
                UdpPortHoppingMode.ROUND_ROBIN, 1, control);
        if (config.getSocksCarrierProxy() != null) {
            group.carrier = new org.rx.net.socks.RssSocksCarrier(primary, alias, false, ((SocksConfig) config).getSocksCarrierOuterMtu());
        }
        onRpcRelayGroupSuccess(poolKey());
        DiagnosticMetrics.record("socks.udp.relay.control.mode.count", 1D,
                "mode=" + (primary.equals(alias) ? "nohop" : "hopping") + ",features=" + request.getDailyFeatures());
        return group;
    }

    private SessionGroup handleRpcRelayGroupUnavailable(SocksConfig socksConfig, String reason, Throwable error) {
        UdpRelayControlMode mode = socksConfig.getUdpRelayControlMode();
        if ((mode == UdpRelayControlMode.RSS_RPC || mode == UdpRelayControlMode.AUTO)
                && !socksConfig.isUdpRelayControlFallbackToSocks5()) {
            throw new IllegalStateException("RX UDP relay group unavailable: " + reason, error);
        }
        if (mode == UdpRelayControlMode.RSS_RPC || mode == UdpRelayControlMode.AUTO) {
            DiagnosticMetrics.record("socks.udp.relay.control.mode.count", 1D,
                    "mode=fallback,reason=" + reason);
            if (error != null) {
                log.warn("RX UDP relay group unavailable for {}, fallback={}",
                        next.getEndpoint(), socksConfig.isUdpRelayControlFallbackToSocks5(), error);
            }
        }
        return null;
    }

    private SessionHolder[] toRpcHolders(RpcRelayGroupControl control, java.util.List<UdpRelayEndpoint> endpoints) {
        if (endpoints == null || endpoints.isEmpty()) {
            return new SessionHolder[0];
        }
        SessionHolder[] holders = new SessionHolder[endpoints.size()];
        int count = 0;
        for (UdpRelayEndpoint endpoint : endpoints) {
            if (endpoint == null) {
                continue;
            }
            InetSocketAddress relayAddress = normalizeRpcRelayAddress(endpoint.getRelayAddress());
            if (relayAddress != null && !containsRelayAddress(holders, count, relayAddress)) {
                holders[count++] = SessionHolder.rpc(control, endpoint.getRelayId(), relayAddress);
            }
        }
        return count == holders.length ? holders : Arrays.copyOf(holders, count);
    }

    private InetSocketAddress normalizeRpcRelayAddress(InetSocketAddress relayAddress) {
        if (relayAddress == null) {
            return null;
        }
        if (relayAddress.getAddress() == null || relayAddress.getAddress().isAnyLocalAddress()) {
            InetSocketAddress serverAddress = next.getEndpoint().getInetEndpoint();
            if (serverAddress != null) {
                if (serverAddress.getAddress() != null) {
                    return new InetSocketAddress(serverAddress.getAddress(), relayAddress.getPort());
                }
                return Sockets.newUnresolvedEndpoint(serverAddress.getHostString(), relayAddress.getPort());
            }
        }
        return relayAddress;
    }

    private InetSocketAddress resolveRpcClientAddress(Channel channel) {
        InetSocketAddress udpLocalAddr = channel.localAddress() instanceof InetSocketAddress
                ? (InetSocketAddress) channel.localAddress() : null;
        if (udpLocalAddr == null) {
            return null;
        }
        if (udpLocalAddr.getAddress() != null && !udpLocalAddr.getAddress().isAnyLocalAddress()) {
            return udpLocalAddr;
        }
        // any-local 只说明本地 UDP socket 尚未暴露实际出口地址，不能用上游 server IP 猜 clientAddr。
        // 让服务端 relay 以首个真实 UDP sender 建立 client lock，避免公网部署下锁到错误地址。
        return null;
    }

    private void onRpcRelayGroupSuccess(UdpLeasePoolKey key) {
        RPC_RELAY_GROUP_FAILURES.remove(key);
        RPC_RELAY_GROUP_BREAKER.remove(key);
    }

    private void onRpcRelayGroupFailure(UdpLeasePoolKey key, SocksConfig socksConfig, String phase, Throwable cause) {
        AtomicInteger failures = RPC_RELAY_GROUP_FAILURES.computeIfAbsent(key, k -> new AtomicInteger());
        int count = failures.incrementAndGet();
        DiagnosticMetrics.record("socks.udp.relay.group.open.count", 1D,
                "result=fail,phase=" + phase);
        if (count < socksConfig.getUdpRelayControlFailureThreshold()) {
            if (cause != null) {
                log.warn("RX UDP relay group {} fail {}", phase, key, cause);
            }
            return;
        }
        failures.set(0);
        int seconds = (int) Math.max(1L, (socksConfig.getUdpRelayControlBreakerOpenMillis() + 999L) / 1000L);
        RPC_RELAY_GROUP_BREAKER.put(key, Boolean.TRUE, CachePolicy.absolute(seconds));
        DiagnosticMetrics.record("socks.udp.relay.control.breaker.count", 1D,
                "action=open");
        if (cause != null) {
            log.warn("RX UDP relay group breaker open after {} failures {}", count, key, cause);
        }
    }

    private static int resolveInitialHopCount(SocksConfig socksConfig) {
        if (!socksConfig.isUdpPortHoppingEnabled()) {
            return 1;
        }
        int hopCount = socksConfig.isUdpPortHoppingAdaptive()
                ? socksConfig.getUdpPortHoppingMinHopCount()
                : socksConfig.getUdpPortHoppingHopCount();
        return clampHopCount(hopCount);
    }

    private static SessionGroup newSessionGroup(SessionHolder[] holders, SocksConfig socksConfig, int targetHopCount) {
        return newSessionGroup(holders, socksConfig, targetHopCount, null);
    }

    private static SessionGroup newSessionGroup(SessionHolder[] holders, SocksConfig socksConfig,
            int targetHopCount, RpcRelayGroupControl control) {
        if (!socksConfig.isUdpPortHoppingEnabled()) {
            return new SessionGroup(holders, UdpPortHoppingMode.ROUND_ROBIN, targetHopCount, control);
        }
        return new SessionGroup(holders, socksConfig.getUdpPortHoppingMode(),
                socksConfig.isUdpPortHoppingAdaptive(),
                socksConfig.getUdpPortHoppingAdaptiveScaleUpBytes(),
                socksConfig.getUdpPortHoppingAdaptiveScaleUpActiveMillis(),
                socksConfig.getUdpPortHoppingAdaptiveScaleUpCooldownMillis(),
                targetHopCount,
                control);
    }

    private static int clampHopCount(int hopCount) {
        return Math.max(1, Math.min(UdpPortHoppingConfig.MAX_HOP_COUNT, hopCount));
    }

    private static boolean containsRelayAddress(SessionHolder[] holders, int count, InetSocketAddress relayAddr) {
        for (int i = 0; i < count; i++) {
            if (sameAddress(holders[i].relayAddr, relayAddr)) {
                return true;
            }
        }
        return false;
    }

    private void initializeSessionOffLoop(Channel channel, CompletableFuture<SessionGroup> future) {
        SessionGroup group = null;
        Throwable error = null;
        try {
            group = acquireGroup(channel);
            if (config.getSocksCarrierProxy() != null) {
                if (group.carrier == null) {
                    InetSocketAddress primary = group.primaryRelayAddress();
                    group.carrier = new org.rx.net.socks.RssSocksCarrier(primary, primary, false, ((SocksConfig) config).getSocksCarrierOuterMtu());
                }
                group.carrier.open(channel, config.getSocksCarrierProxy()).get(config.getConnectTimeoutMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (Throwable e) {
            error = e;
        }

        final SessionGroup finalGroup = group;
        final Throwable finalError = error;
        channel.eventLoop().execute(() -> completeSessionInit(channel, future, finalGroup, finalError));
    }

    private SessionHolder initSlowPath(Channel channel) {
        AuthenticEndpoint svrEp = next.getEndpoint();
        Socks5Client client = new Socks5Client(svrEp, config);
        try {
            long timeout = config != null && config.getConnectTimeoutMillis() > 0
                    ? config.getConnectTimeoutMillis() : 10000L;
            Socks5UdpSession session = client.udpAssociateAsync(channel).get(timeout, TimeUnit.MILLISECONDS);
            return SessionHolder.session(client, session);
        } catch (Exception e) {
            tryClose(client);
            throw new IllegalStateException("Failed to establish UDP upstream session with " + svrEp, e);
        }
    }

    private void completeSessionInit(Channel channel, CompletableFuture<SessionGroup> future,
                                     SessionGroup group, Throwable error) {
        ConcurrentMap<GroupCacheKey, CompletableFuture<SessionGroup>> inits = channel.attr(ATTR_SESSION_INITS).get();
        CompletableFuture<SessionGroup> activeInit = inits == null ? null : inits.get(groupKey);
        if (activeInit != future) {
            closeGroup(group, false);
            return;
        }
        inits.remove(groupKey, future);

        SessionGroup activeGroup = getBoundGroup(channel);
        if (activeGroup != null && activeGroup.isValid()) {
            closeGroup(group, false);
            future.complete(activeGroup);
            return;
        }

        if (error != null) {
            closeGroup(group, false);
            next.recordFailure(UpstreamSupport.Capability.UDP);
            log.error("Failed to establish UDP upstream session on route {}", next.getRouteId(), error);
            future.completeExceptionally(error);
            return;
        }
        if (group == null || !group.isValid()) {
            next.recordFailure(UpstreamSupport.Capability.UDP);
            future.completeExceptionally(new IllegalStateException("UDP upstream session group is null or invalid"));
            return;
        }
        if (!channel.isActive()) {
            closeGroup(group, false);
            future.completeExceptionally(new ClosedChannelException());
            return;
        }
        next.recordSuccess(UpstreamSupport.Capability.UDP);
        bindGroup(channel, group);
        future.complete(group);
    }

    private void closeHolder(SessionHolder holder) {
        if (holder == null) {
            return;
        }
        if (holder.udpFirstSession != null) {
            holder.udpFirstSession.close();
            return;
        }
        if (holder.rpcControl != null) {
            holder.rpcControl.removeRelay(holder.relayAddr != null ? holder.relayAddr.getPort() : 0);
            return;
        }
        if (holder.pooled) {
            if (holder.borrowedLease != null) {
                holder.borrowedLease.discard();
            } else {
                tryClose(holder.lease);
            }
            return;
        }
        tryClose(holder.session);
        tryClose(holder.client);
    }

    private void closeGroup(SessionGroup group, boolean resetPooledLease) {
        if (group == null) {
            return;
        }
        if (group.carrier != null) group.carrier.close();
        if (group.rpcControl != null) {
            Sockets.scheduler().tryRunAsync(() -> group.rpcControl.closeGroup());
            return;
        }
        SessionHolder[] holders = group.holders;
        for (SessionHolder holder : holders) {
            if (resetPooledLease) {
                closeAfterRelayClose(holder);
            } else {
                closeHolder(holder);
            }
        }
    }

    private void bindGroup(Channel channel, SessionGroup group) {
        setBoundGroup(channel, group);
        group.retain(next);
        InetSocketAddress[] relayAddresses = group.snapshotRelayAddresses();
        if (group.udpFirstBridge != null) {
            if (channel.pipeline().context(Sockets.UDP_FINAL_EGRESS_GUARD) == null) {
                channel.pipeline().addFirst(group.udpFirstBridge);
            } else {
                channel.pipeline().addAfter(Sockets.UDP_FINAL_EGRESS_GUARD, null, group.udpFirstBridge);
            }
        } else if (group.rpcControl != null && group.rpcControl.dailyWire != null) {
            RssDatagramHandler.install(channel.pipeline(), group.rpcControl.dailyWire);
        } else {
            for (InetSocketAddress relayAddr : relayAddresses) {
                addRequestRedundantPeer(channel, relayAddr);
            }
        }
        if (group.carrier != null) {
            if (channel.pipeline().context(Sockets.UDP_FINAL_EGRESS_GUARD) == null) channel.pipeline().addFirst(group.carrier);
            else channel.pipeline().addAfter(Sockets.UDP_FINAL_EGRESS_GUARD, null, group.carrier);
        }
        recordGroupActiveCount(channel, group, "bind");
        final SessionGroup finalGroup = group;
        SessionHolder[] holders = group.holders;
        for (SessionHolder holder : holders) {
            registerControlCloseListener(channel, finalGroup, holder);
        }
        channel.closeFuture().addListener(f -> {
            invalidateGroup(channel, finalGroup, true, "relay-close");
        });
    }

    private void registerControlCloseListener(Channel channel, SessionGroup group, SessionHolder holder) {
        if (holder == null) {
            return;
        }
        Channel controlChannel = holder.controlChannel();
        if (controlChannel != null) {
            controlChannel.closeFuture().addListener(f ->
                    channel.eventLoop().execute(() -> handleHolderClosed(channel, group, holder)));
        }
    }

    private void handleHolderClosed(Channel channel, SessionGroup group, SessionHolder holder) {
        SessionGroup active = getBoundGroup(channel);
        if (active != group || holder == null || !group.removeHolder(holder)) {
            return;
        }

        UdpRelayAttributes.removeRedundantPeer(channel, holder.relayAddr);
        SocksUdpRelayHandler.onUpstreamRelayRemoved(channel, holder.relayAddr, this);
        closeHolder(holder);
        recordGroupActiveCount(channel, group, "hop-remove");

        SocksConfig socksConfig = (SocksConfig) config;
        int minActive = Math.max(1, socksConfig.getUdpPortHoppingMinActiveHops());
        if (group.shouldInvalidate(minActive)) {
            invalidateGroup(channel, group, false, "control-close-min-active");
            return;
        }
        maybeReplenishGroup(channel, group);
    }

    private void maybeExpandGroup(Channel channel, SessionGroup group) {
        SocksConfig socksConfig = (SocksConfig) config;
        if (!socksConfig.isUdpPortHoppingAdaptive()) {
            return;
        }
        if (group.needsReplenish()) {
            return;
        }
        int maxHopCount = clampHopCount(socksConfig.getUdpPortHoppingMaxHopCount());
        if (group.holderCount() >= maxHopCount || !group.tryBeginScaleUp(System.currentTimeMillis())) {
            return;
        }
        if (!Sockets.scheduler().tryExecute(() -> expandGroupOffLoop(channel, group, maxHopCount))) {
            group.abortScaleUp();
        }
    }

    private void maybeReplenishGroup(Channel channel, SessionGroup group) {
        if (!group.needsReplenish()) {
            return;
        }
        SocksConfig socksConfig = (SocksConfig) config;
        if (!group.tryBeginReplenish(System.currentTimeMillis(), socksConfig.getUdpPortHoppingReplenishDelayMillis())) {
            return;
        }
        if (!Sockets.scheduler().tryExecute(() -> replenishGroupOffLoop(channel, group))) {
            group.abortReplenish();
        }
    }

    private void maybeHeartbeatGroup(Channel channel, SessionGroup group) {
        if (group.rpcControl == null) {
            return;
        }
        SocksConfig socksConfig = (SocksConfig) config;
        long intervalMillis = socksConfig.getUdpRelayGroupHeartbeatMillis();
        int failureThreshold = socksConfig.getUdpRelayControlFailureThreshold();
        if (intervalMillis <= 0L || !group.tryBeginHeartbeat(System.currentTimeMillis(), intervalMillis)) {
            return;
        }
        boolean submitted = Sockets.scheduler().tryExecute(() -> {
            boolean ok = group.rpcControl.heartbeat();
            channel.eventLoop().execute(() -> {
                if (group.finishHeartbeat(ok, failureThreshold)) {
                    invalidateGroup(channel, group, false, "heartbeat-fail");
                }
            });
        });
        if (!submitted) {
            group.abortHeartbeat();
        }
    }

    private void replenishGroupOffLoop(Channel channel, SessionGroup group) {
        SessionHolder holder = null;
        Throwable error = null;
        try {
            if (group.needsReplenish()) {
                holder = acquireAdditionalHolder(channel, group);
            }
        } catch (Throwable e) {
            error = e;
        }

        final SessionHolder finalHolder = holder;
        final Throwable finalError = error;
        channel.eventLoop().execute(() -> completeGroupReplenish(channel, group, finalHolder, finalError));
    }

    private void completeGroupReplenish(Channel channel, SessionGroup group, SessionHolder holder, Throwable error) {
        boolean success = false;
        try {
            SessionGroup active = getBoundGroup(channel);
            if (active != group || !channel.isActive() || !group.isValid() || !group.needsReplenish()) {
                closeHolder(holder);
                return;
            }
            if (error != null) {
                log.warn("UDP upstream port hopping replenish failed for {}", next.getEndpoint(), error);
                DiagnosticMetrics.record("socks.udp.porthop.replenish.count", 1D,
                        "result=fail,reason=acquire");
                return;
            }
            if (holder == null || !holder.isValid()) {
                closeHolder(holder);
                DiagnosticMetrics.record("socks.udp.porthop.replenish.count", 1D,
                        "result=fail,reason=invalid");
                return;
            }
            if (group.containsRelayAddress(holder.relayAddr)) {
                closeHolder(holder);
                DiagnosticMetrics.record("socks.udp.porthop.replenish.count", 1D,
                        "result=skip,reason=duplicate");
                return;
            }

            group.addHolder(holder);
            addRequestRedundantPeer(channel, holder.relayAddr);
            SocksUdpRelayHandler.onUpstreamRelayAdded(channel, holder.relayAddr, this);
            registerControlCloseListener(channel, group, holder);
            recordGroupActiveCount(channel, group, "replenish");
            DiagnosticMetrics.record("socks.udp.porthop.replenish.count", 1D,
                    "result=success");
            success = true;
        } finally {
            group.finishReplenish(success, System.currentTimeMillis());
        }
    }

    private void expandGroupOffLoop(Channel channel, SessionGroup group, int maxHopCount) {
        SessionHolder holder = null;
        Throwable error = null;
        try {
            if (group.holderCount() < maxHopCount) {
                holder = acquireAdditionalHolder(channel, group);
            }
        } catch (Throwable e) {
            error = e;
        }

        final SessionHolder finalHolder = holder;
        final Throwable finalError = error;
        channel.eventLoop().execute(() -> completeGroupExpand(channel, group, finalHolder, finalError, maxHopCount));
    }

    private SessionHolder acquireAdditionalHolder(Channel channel, SessionGroup group) {
        if (group != null && group.rpcControl != null) {
            return acquireRpcRelay(group.rpcControl);
        }
        return acquireHolder(channel);
    }

    private SessionHolder acquireRpcRelay(RpcRelayGroupControl control) {
        UdpRelayGroupUpdateResult result = control.addRelays(1);
        if (result == null || !result.isSupported() || !result.isSuccess()
                || result.getRelays() == null || result.getRelays().isEmpty()) {
            throw new IllegalStateException("RX UDP relay group add failed");
        }
        SessionHolder[] holders = toRpcHolders(control, result.getRelays());
        if (holders.length == 0) {
            throw new IllegalStateException("RX UDP relay group add returned no usable relay");
        }
        return holders[0];
    }

    private void completeGroupExpand(Channel channel, SessionGroup group, SessionHolder holder,
                                     Throwable error, int maxHopCount) {
        boolean success = false;
        try {
            SessionGroup active = getBoundGroup(channel);
            if (active != group || !channel.isActive() || !group.isValid() || group.holderCount() >= maxHopCount) {
                closeHolder(holder);
                return;
            }
            if (error != null) {
                log.warn("UDP upstream port hopping adaptive expand failed for {}", next.getEndpoint(), error);
                DiagnosticMetrics.record("socks.udp.porthop.adaptive.scale.count", 1D,
                        "result=fail,reason=acquire");
                return;
            }
            if (holder == null || !holder.isValid()) {
                closeHolder(holder);
                DiagnosticMetrics.record("socks.udp.porthop.adaptive.scale.count", 1D,
                        "result=fail,reason=invalid");
                return;
            }
            if (group.containsRelayAddress(holder.relayAddr)) {
                closeHolder(holder);
                DiagnosticMetrics.record("socks.udp.porthop.adaptive.scale.count", 1D,
                        "result=skip,reason=duplicate");
                return;
            }

            group.addHolder(holder);
            addRequestRedundantPeer(channel, holder.relayAddr);
            SocksUdpRelayHandler.onUpstreamRelayAdded(channel, holder.relayAddr, this);
            registerControlCloseListener(channel, group, holder);
            recordGroupActiveCount(channel, group, "adaptive-scale-up");
            DiagnosticMetrics.record("socks.udp.porthop.adaptive.scale.count", 1D,
                    "result=success");
            success = true;
        } finally {
            group.finishScaleUp(success, System.currentTimeMillis());
        }
    }

    private void invalidateGroup(Channel relay, SessionGroup group, boolean resetPooledLease, String reason) {
        Runnable task = () -> {
            SessionGroup active = getBoundGroup(relay);
            if (active != group) {
                return;
            }
            InetSocketAddress[] relayAddresses = active.snapshotAllRelayAddresses();
            setBoundGroup(relay, null);
            if (active.udpFirstBridge != null && relay.pipeline().context(active.udpFirstBridge) != null) {
                relay.pipeline().remove(active.udpFirstBridge);
            }
            if (active.rpcControl != null && active.rpcControl.dailyWire != null
                    && relay.pipeline().context(active.rpcControl.dailyWire) != null) {
                relay.pipeline().remove(active.rpcControl.dailyWire);
            }
            if (active.carrier != null && relay.pipeline().context(active.carrier) != null) {
                relay.pipeline().remove(active.carrier);
            }
            active.releaseActive();
            SocksUdpRelayHandler.onUpstreamSessionInvalidated(relay, relayAddresses, this);
            DiagnosticMetrics.record("socks.udp.session.invalidate.count", 1D,
                    "reason=" + reason + ",pooled=" + active.hasPooledHolder());

            if (!resetPooledLease) {
                closeGroup(active, false);
                return;
            }
            closeGroup(active, true);
        };
        if (relay.eventLoop().inEventLoop()) {
            task.run();
        } else {
            relay.eventLoop().execute(task);
        }
    }

    private void recordGroupActiveCount(Channel channel, SessionGroup group, String action) {
        DiagnosticMetrics.record("socks.udp.porthop.group.active.count", group.activeCount(),
                "action=" + action);
    }

    private void closeAfterRelayClose(SessionHolder active) {
        if (active == null) {
            return;
        }
        if (active.udpFirstSession != null) {
            active.udpFirstSession.close();
            return;
        }
        if (active.rpcControl != null) {
            active.rpcControl.closeGroup();
            return;
        }
        if (!active.pooled) {
            tryClose(active.session);
            tryClose(active.client);
            return;
        }

        SocksRpcContract facade = next.getFacade();
        if (facade == null) {
            if (active.borrowedLease != null) {
                active.borrowedLease.discard();
            } else {
                tryClose(active.lease);
            }
            return;
        }

        boolean submitted = Sockets.scheduler().tryExecute(() -> {
            boolean ok = false;
            try {
                ok = facade.resetUdpRelay(active.lease.getRelayPort(), SocksRpcContract.rpcToken());
                if (ok) {
                    DiagnosticMetrics.record("socks.udp.lease.pool.reset.count", 1D,
                            "result=success");
                    Socks5UpstreamPoolManager.INSTANCE.onUdpRpcSuccess(poolKey());
                } else {
                    DiagnosticMetrics.record("socks.udp.lease.pool.reset.count", 1D,
                            "result=fail");
                    Socks5UpstreamPoolManager.INSTANCE.onUdpRpcFailure(poolKey(), (SocksConfig) config, "reset", null);
                }
            } catch (Throwable e) {
                DiagnosticMetrics.record("socks.udp.lease.pool.reset.count", 1D,
                        "result=error");
                Socks5UpstreamPoolManager.INSTANCE.onUdpRpcFailure(poolKey(), (SocksConfig) config, "reset", e);
            }

            if (active.borrowedLease != null) {
                if (ok && active.pool != null && !active.pool.isClosed()) {
                    active.borrowedLease.recycle();
                } else {
                    active.borrowedLease.discard();
                }
                return;
            }
            tryClose(active.lease);
        });
        if (!submitted) {
            if (active.borrowedLease != null) {
                active.borrowedLease.discard();
            } else {
                tryClose(active.lease);
            }
        }
    }

    static boolean sameAddress(InetSocketAddress a, InetSocketAddress b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.getPort() != b.getPort()) {
            return false;
        }
        if (a.getAddress() != null && b.getAddress() != null) {
            return a.getAddress().equals(b.getAddress());
        }
        return a.getHostString().equalsIgnoreCase(b.getHostString());
    }

    private void addRequestRedundantPeer(Channel channel, InetSocketAddress relayAddr) {
        if (config instanceof SocksConfig
                && UdpRedundantSupport.isConfigured((SocksConfig) config)
                && UdpRedundantSupport.allowSocksUdpRequest((SocksConfig) config)) {
            UdpRelayAttributes.addRedundantPeer(channel, relayAddr);
        }
    }

    static final class RpcRelayGroupControl {
        final SocksRpcContract facade;
        final String groupId;
        final String token;
        RssDatagramHandler dailyWire;
        final AtomicBoolean closed = new AtomicBoolean();

        RpcRelayGroupControl(SocksRpcContract facade, String groupId, String token) {
            this.facade = facade;
            this.groupId = groupId;
            this.token = token;
        }

        UdpRelayGroupUpdateResult addRelays(int count) {
            if (closed.get()) {
                return UdpRelayGroupUpdateResult.fail("GROUP_CLOSED", "group is closed");
            }
            try {
                return facade.addUdpRelays(groupId, count, token);
            } catch (Throwable e) {
                DiagnosticMetrics.record("socks.udp.relay.group.add.count", 1D,
                        "result=fail,reason=rpc-error");
                if (e instanceof RuntimeException) {
                    throw (RuntimeException) e;
                }
                throw new IllegalStateException(e);
            }
        }

        boolean removeRelay(int relayPort) {
            if (relayPort <= 0 || closed.get()) {
                return false;
            }
            try {
                return facade.removeUdpRelay(groupId, relayPort, token);
            } catch (Throwable e) {
                DiagnosticMetrics.record("socks.udp.relay.group.remove.count", 1D,
                        "result=fail,reason=rpc-error");
                return false;
            }
        }

        boolean heartbeat() {
            if (closed.get()) {
                return false;
            }
            try {
                return facade.heartbeatUdpRelayGroup(groupId, token);
            } catch (Throwable e) {
                DiagnosticMetrics.record("socks.udp.relay.group.heartbeat.count", 1D,
                        "result=fail,reason=rpc-error");
                return false;
            }
        }

        boolean closeGroup() {
            if (!closed.compareAndSet(false, true)) {
                return true;
            }
            try {
                return facade.closeUdpRelayGroup(groupId, token);
            } catch (Throwable e) {
                DiagnosticMetrics.record("socks.udp.relay.group.close.count", 1D,
                        "result=fail,reason=rpc-error");
                return false;
            }
        }
    }

    static final class SessionGroup {
        volatile SessionHolder[] holders;
        final UdpPortHoppingMode mode;
        final boolean adaptive;
        final long scaleUpBytes;
        final long scaleUpActiveMillis;
        final long scaleUpCooldownMillis;
        final long createdAtMillis;
        final RpcRelayGroupControl rpcControl;
        UdpFirstDatagramBridge udpFirstBridge;
        org.rx.net.socks.RssSocksCarrier carrier;
        final AtomicBoolean activeRetained = new AtomicBoolean();
        final AtomicBoolean expanding = new AtomicBoolean();
        final AtomicBoolean replenishing = new AtomicBoolean();
        final AtomicBoolean heartbeating = new AtomicBoolean();
        volatile UpstreamSupport activeSupport;
        volatile int targetHopCount;
        int nextIndex;
        long totalBytes;
        long nextScaleUpBytes;
        long nextScaleUpAtMillis;
        long lastScaleUpAttemptAtMillis;
        long lastReplenishAttemptAtMillis;
        long lastHeartbeatAtMillis;
        int heartbeatFailures;

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode) {
            this(holders, mode, holders != null ? holders.length : 0);
        }

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode, int targetHopCount) {
            this(holders, mode, targetHopCount, null);
        }

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode, int targetHopCount,
                RpcRelayGroupControl rpcControl) {
            this(holders, mode, false, 0L, 0L, 0, targetHopCount, rpcControl);
        }

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode, boolean adaptive,
                     long scaleUpBytes, long scaleUpActiveMillis, int scaleUpCooldownMillis) {
            this(holders, mode, adaptive, scaleUpBytes, scaleUpActiveMillis, scaleUpCooldownMillis,
                    holders != null ? holders.length : 0, null);
        }

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode, boolean adaptive,
                     long scaleUpBytes, long scaleUpActiveMillis, int scaleUpCooldownMillis, int targetHopCount) {
            this(holders, mode, adaptive, scaleUpBytes, scaleUpActiveMillis, scaleUpCooldownMillis,
                    targetHopCount, null);
        }

        SessionGroup(SessionHolder[] holders, UdpPortHoppingMode mode, boolean adaptive,
                     long scaleUpBytes, long scaleUpActiveMillis, int scaleUpCooldownMillis, int targetHopCount,
                     RpcRelayGroupControl rpcControl) {
            this.holders = holders != null ? holders : new SessionHolder[0];
            this.mode = mode != null ? mode : UdpPortHoppingMode.ROUND_ROBIN;
            this.adaptive = adaptive;
            this.targetHopCount = Math.max(this.holders.length, targetHopCount);
            this.scaleUpBytes = Math.max(0L, scaleUpBytes);
            this.scaleUpActiveMillis = Math.max(0L, scaleUpActiveMillis);
            this.scaleUpCooldownMillis = Math.max(0L, scaleUpCooldownMillis);
            this.rpcControl = rpcControl;
            this.createdAtMillis = System.currentTimeMillis();
            this.lastHeartbeatAtMillis = this.createdAtMillis;
            this.nextScaleUpBytes = this.scaleUpBytes;
            this.nextScaleUpAtMillis = this.scaleUpActiveMillis > 0
                    ? createdAtMillis + this.scaleUpActiveMillis : Long.MAX_VALUE;
        }

        boolean isValid() {
            return activeCount() > 0;
        }

        int holderCount() {
            return holders.length;
        }

        int activeCount() {
            int count = 0;
            for (SessionHolder holder : holders) {
                if (holder != null && holder.isValid()) {
                    count++;
                }
            }
            return count;
        }

        boolean hasPooledHolder() {
            for (SessionHolder holder : holders) {
                if (holder != null && holder.pooled) {
                    return true;
                }
            }
            return false;
        }

        InetSocketAddress primaryRelayAddress() {
            for (SessionHolder holder : holders) {
                if (holder != null && holder.isValid()) {
                    return holder.relayAddr;
                }
            }
            return null;
        }

        InetSocketAddress selectRelayAddress() {
            int len = holders.length;
            if (len == 0) {
                return null;
            }
            int start = mode == UdpPortHoppingMode.RANDOM
                    ? ThreadLocalRandom.current().nextInt(len)
                    : nextIndex++;
            for (int i = 0; i < len; i++) {
                int index = (start + i) & Integer.MAX_VALUE;
                SessionHolder holder = holders[index % len];
                if (holder != null && holder.isValid()) {
                    return holder.relayAddr;
                }
            }
            return null;
        }

        boolean containsRelayAddress(InetSocketAddress sender) {
            for (SessionHolder holder : holders) {
                if (holder != null && holder.isValid() && sameAddress(holder.relayAddr, sender)) {
                    return true;
                }
            }
            return false;
        }

        InetSocketAddress[] snapshotRelayAddresses() {
            InetSocketAddress[] addresses = new InetSocketAddress[holders.length];
            int count = 0;
            for (SessionHolder holder : holders) {
                if (holder != null && holder.isValid()) {
                    addresses[count++] = holder.relayAddr;
                }
            }
            return count == addresses.length ? addresses : Arrays.copyOf(addresses, count);
        }

        void addHolder(SessionHolder holder) {
            SessionHolder[] current = holders;
            SessionHolder[] next = Arrays.copyOf(current, current.length + 1);
            next[current.length] = holder;
            holders = next;
            if (targetHopCount < next.length) {
                targetHopCount = next.length;
            }
        }

        boolean removeHolder(SessionHolder holder) {
            if (holder == null) {
                return false;
            }
            SessionHolder[] current = holders;
            int index = -1;
            for (int i = 0; i < current.length; i++) {
                if (current[i] == holder) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                return false;
            }
            SessionHolder[] next = new SessionHolder[current.length - 1];
            if (index > 0) {
                System.arraycopy(current, 0, next, 0, index);
            }
            if (index + 1 < current.length) {
                System.arraycopy(current, index + 1, next, index, current.length - index - 1);
            }
            holders = next;
            return true;
        }

        boolean shouldInvalidate(int minActiveHops) {
            return activeCount() < Math.max(1, minActiveHops);
        }

        boolean needsReplenish() {
            return holderCount() < targetHopCount;
        }

        boolean tryBeginReplenish(long nowMillis, int replenishDelayMillis) {
            if (!needsReplenish()) {
                return false;
            }
            if (replenishDelayMillis > 0
                    && lastReplenishAttemptAtMillis > 0L
                    && nowMillis - lastReplenishAttemptAtMillis < replenishDelayMillis) {
                return false;
            }
            if (!replenishing.compareAndSet(false, true)) {
                return false;
            }
            lastReplenishAttemptAtMillis = nowMillis;
            return true;
        }

        void finishReplenish(boolean success, long nowMillis) {
            if (success && holderCount() >= targetHopCount) {
                lastReplenishAttemptAtMillis = 0L;
            } else {
                lastReplenishAttemptAtMillis = nowMillis;
            }
            replenishing.set(false);
        }

        void abortReplenish() {
            replenishing.set(false);
        }

        boolean tryBeginHeartbeat(long nowMillis, long intervalMillis) {
            if (nowMillis - lastHeartbeatAtMillis < intervalMillis) {
                return false;
            }
            if (!heartbeating.compareAndSet(false, true)) {
                return false;
            }
            lastHeartbeatAtMillis = nowMillis;
            return true;
        }

        void abortHeartbeat() {
            heartbeating.set(false);
        }

        boolean finishHeartbeat(boolean success, int failureThreshold) {
            DiagnosticMetrics.record("socks.udp.relay.group.heartbeat.count", 1D,
                    "result=" + (success ? "success" : "fail"));
            if (success) {
                heartbeatFailures = 0;
            } else {
                heartbeatFailures++;
            }
            heartbeating.set(false);
            return !success && heartbeatFailures >= Math.max(1, failureThreshold);
        }

        InetSocketAddress[] snapshotAllRelayAddresses() {
            InetSocketAddress[] addresses = new InetSocketAddress[holders.length];
            int count = 0;
            for (SessionHolder holder : holders) {
                if (holder != null && holder.relayAddr != null) {
                    addresses[count++] = holder.relayAddr;
                }
            }
            return count == addresses.length ? addresses : Arrays.copyOf(addresses, count);
        }

        void recordBytes(int bytes) {
            if (adaptive && bytes > 0) {
                totalBytes += bytes;
            }
        }

        boolean tryBeginScaleUp(long nowMillis) {
            if (!adaptive || (scaleUpBytes <= 0L && scaleUpActiveMillis <= 0L)) {
                return false;
            }
            boolean bytesDue = scaleUpBytes > 0L && totalBytes >= nextScaleUpBytes;
            boolean timeDue = scaleUpActiveMillis > 0L && nowMillis >= nextScaleUpAtMillis;
            if (!bytesDue && !timeDue) {
                return false;
            }
            if (scaleUpCooldownMillis > 0L
                    && lastScaleUpAttemptAtMillis > 0L
                    && nowMillis - lastScaleUpAttemptAtMillis < scaleUpCooldownMillis) {
                return false;
            }
            if (!expanding.compareAndSet(false, true)) {
                return false;
            }
            lastScaleUpAttemptAtMillis = nowMillis;
            return true;
        }

        void abortScaleUp() {
            expanding.set(false);
        }

        void finishScaleUp(boolean success, long nowMillis) {
            if (success) {
                if (scaleUpBytes > 0L) {
                    nextScaleUpBytes += scaleUpBytes;
                }
                if (scaleUpActiveMillis > 0L) {
                    nextScaleUpAtMillis += scaleUpActiveMillis;
                    if (nextScaleUpAtMillis < nowMillis) {
                        nextScaleUpAtMillis = nowMillis + scaleUpActiveMillis;
                    }
                }
            }
            expanding.set(false);
        }

        void retain(UpstreamSupport support) {
            if (support != null && activeRetained.compareAndSet(false, true)) {
                activeSupport = support;
                support.retainConnection();
            }
        }

        void releaseActive() {
            UpstreamSupport support = activeSupport;
            if (support != null && activeRetained.compareAndSet(true, false)) {
                support.releaseConnection();
                activeSupport = null;
            }
        }
    }

    private static final class UdpFirstDatagramBridge extends ChannelDuplexHandler {
        private final RssUdpFirstSession session;
        private final InetSocketAddress logicalRelayAddr;
        private final int ttlMillis;
        private ChannelHandlerContext bridgeCtx;

        UdpFirstDatagramBridge(RssUdpFirstSession session, InetSocketAddress logicalRelayAddr, int ttlMillis) {
            this.session = session;
            this.logicalRelayAddr = logicalRelayAddr;
            this.ttlMillis = ttlMillis;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.bridgeCtx = ctx;
            session.setNativeDatagramListener(this::onSessionDatagram);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            session.setNativeDatagramListener(null);
            this.bridgeCtx = null;
        }

        private void onSessionDatagram(ByteBuf respBuf) {
            ChannelHandlerContext ctx = this.bridgeCtx;
            if (ctx == null || !ctx.channel().isActive()) {
                respBuf.release();
                return;
            }
            SocketAddress local = ctx.channel().localAddress();
            InetSocketAddress recipient = local instanceof InetSocketAddress ? (InetSocketAddress) local : null;
            ctx.fireChannelRead(new DatagramPacket(respBuf, recipient, logicalRelayAddr));
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (!(msg instanceof DatagramPacket)
                    || !sameAddress(logicalRelayAddr, ((DatagramPacket) msg).recipient())) {
                ctx.write(msg, promise);
                return;
            }
            DatagramPacket packet = (DatagramPacket) msg;
            try {
                boolean accepted = session.sendNativeDatagram(packet.content(), ttlMillis);
                if (accepted) {
                    promise.trySuccess();
                } else {
                    promise.tryFailure(new IOException("UDP-first datagram dropped"));
                }
            } finally {
                packet.release();
            }
        }
    }

    static final class SessionHolder {
        final Socks5Client client;
        final Socks5UdpSession session;
        final Socks5UdpLease lease;
        final ObjectPool.Lease<Socks5UdpLease> borrowedLease;
        final Socks5UpstreamPoolManager.UdpLeasePool pool;
        final InetSocketAddress relayAddr;
        final RpcRelayGroupControl rpcControl;
        final String relayId;
        final RssUdpFirstSession udpFirstSession;
        final boolean pooled;

        static SessionHolder session(Socks5Client client, Socks5UdpSession session) {
            return new SessionHolder(client, session, null, null, null, session.getRelayAddress(), false);
        }

        static SessionHolder pooled(Socks5UpstreamPoolManager.UdpLeasePool pool,
                                    ObjectPool.Lease<Socks5UdpLease> borrowedLease) {
            Socks5UdpLease lease = borrowedLease.get();
            return new SessionHolder(null, null, lease, borrowedLease, pool, lease.getRelayAddress(), true);
        }

        static SessionHolder rpc(RpcRelayGroupControl control, String relayId, InetSocketAddress relayAddr) {
            return new SessionHolder(null, null, null, null, null, relayAddr, false, control, relayId, null);
        }

        static SessionHolder udpFirst(RssUdpFirstSession udpFirstSession, InetSocketAddress relayAddr) {
            return new SessionHolder(null, null, null, null, null, relayAddr, false, null, null, udpFirstSession);
        }

        SessionHolder(Socks5Client client, Socks5UdpSession session, Socks5UdpLease lease,
                      ObjectPool.Lease<Socks5UdpLease> borrowedLease,
                      Socks5UpstreamPoolManager.UdpLeasePool pool, InetSocketAddress relayAddr, boolean pooled) {
            this(client, session, lease, borrowedLease, pool, relayAddr, pooled, null, null, null);
        }

        SessionHolder(Socks5Client client, Socks5UdpSession session, Socks5UdpLease lease,
                      ObjectPool.Lease<Socks5UdpLease> borrowedLease,
                      Socks5UpstreamPoolManager.UdpLeasePool pool, InetSocketAddress relayAddr, boolean pooled,
                      RpcRelayGroupControl rpcControl, String relayId, RssUdpFirstSession udpFirstSession) {
            this.client = client;
            this.session = session;
            this.lease = lease;
            this.borrowedLease = borrowedLease;
            this.pool = pool;
            this.relayAddr = relayAddr;
            this.pooled = pooled;
            this.rpcControl = rpcControl;
            this.relayId = relayId;
            this.udpFirstSession = udpFirstSession;
        }

        boolean isValid() {
            if (udpFirstSession != null) {
                return relayAddr != null && !udpFirstSession.isClosed();
            }
            if (rpcControl != null) {
                return relayAddr != null && !rpcControl.closed.get();
            }
            if (!pooled) {
                return session != null && !session.isClosed();
            }
            return lease != null && !lease.isClosed() && lease.getTcpControl().isActive();
        }

        Channel controlChannel() {
            if (udpFirstSession != null) {
                return udpFirstSession.channel();
            }
            if (!pooled) {
                return session != null ? session.getTcpControl() : null;
            }
            return lease != null ? lease.getTcpControl() : null;
        }
    }
}
