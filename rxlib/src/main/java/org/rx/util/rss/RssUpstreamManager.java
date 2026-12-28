package org.rx.util.rss;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.rx.bean.RandomList;
import org.rx.core.Reflects;
import org.rx.core.Strings;
import org.rx.core.Sys;
import org.rx.core.Tasks;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.exception.InvalidException;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressConfig;
import org.rx.net.Sockets;
import org.rx.net.TransportFlags;
import org.rx.net.dns.DnsClient;
import org.rx.net.dns.DnsResolveInterceptor;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RemotingEventArgs;
import org.rx.net.rpc.RpcClientConfig;
import org.rx.net.socks.FakeEndpointRecovery;
import org.rx.net.socks.Socks5UpstreamPoolManager;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksContext;
import org.rx.net.socks.SocksRpcCapabilities;
import org.rx.net.socks.SocksRpcCapabilitiesCache;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.TrafficUser;
import org.rx.net.socks.UdpManager;
import org.rx.net.socks.UdpRelayControlMode;
import org.rx.net.socks.UdpRelayGroupOpenRequest;
import org.rx.net.socks.UdpRelayGroupOpenResult;
import org.rx.net.socks.UdpRelayGroupUpdateResult;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.TransportConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.rx.core.Extends.eachQuietly;
import static org.rx.core.Extends.tryClose;

/**
 * Per-generation upstream manager owning weighted pools, per-user allowed subsets,
 * compatibility indices, unified health/weight synchronization, RPC facades, and drain/close lifecycle.
 */
@Slf4j
final class RssUpstreamManager {
    static final long UPSTREAM_CLOSE_DELAY_MILLIS = 30_000L;
    static final long UPSTREAM_CLOSE_CHECK_MILLIS = 1_000L;
    static final long UPSTREAM_CLOSE_MAX_WAIT_MILLIS = 60L * 1000L;
    static final int DEFAULT_HEALTH_CHECK_SECONDS = 5;
    static final int DEFAULT_HEALTH_FAILURE_THRESHOLD = 3;
    private static final AtomicLong CONFIG_GENERATION_SEQ = new AtomicLong(0L);

    final RssSocks5DnsTransport socks5Dns = new RssSocks5DnsTransport();
    final RandomList<UpstreamSupport> socksServers;
    final long configGeneration;
    final RandomList<DnsResolveInterceptor> dnsInterceptors;
    final Map<String, RandomList<UpstreamSupport>> userSocksServers;
    final List<RssClientConf.SocksServer> configuredSocksServers;
    final boolean hasRestrictedUpstreams;
    final MultiplexSessionPool rpcParentSessionPool;
    final ConcurrentHashMap<String, RandomList<UpstreamSupport>> filteredSocksServers = new ConcurrentHashMap<>();
    final AtomicInteger inFlightDnsQueries = new AtomicInteger();
    // S03: Client-side managed udp2raw carrier lifecycle (null when disabled -> zero child processes/threads)
    volatile org.rx.net.transport.core.carrier.TransportCarrierManager clientCarrierManager;
    final ConcurrentHashMap<UpstreamSupport, ManagedCarrierBinding> managedCarrierBindings = new ConcurrentHashMap<>();
    final ConcurrentHashMap<UpstreamSupport, ManagedHopBinding> managedHopBindings = new ConcurrentHashMap<>();
    volatile ScheduledFuture<?> healthTask;
    volatile long closeCheckMillis;
    volatile long closeDeadlineMillis;
    volatile boolean closing;
    volatile boolean closed;

    static final class ManagedCarrierBinding {
        final SocksRpcContract facade;
        final String remoteHost;
        volatile String leaseId;
        volatile long expiresAtEpochSec;
        volatile long localRenewAtNanos;
        volatile long localExpiresAtNanos;
        volatile int generation;
        volatile int remotePort;
        volatile String carrierSecret;
        volatile org.rx.net.transport.core.carrier.TransportCarrierManager.ClientCarrierHandle handle;

        ManagedCarrierBinding(SocksRpcContract facade, String remoteHost, String leaseId, long expiresAtEpochSec,
                              long localRenewAtNanos, long localExpiresAtNanos,
                              org.rx.net.transport.core.carrier.TransportCarrierManager.ClientCarrierHandle handle) {
            this.facade = facade;
            this.remoteHost = remoteHost;
            this.leaseId = leaseId;
            this.expiresAtEpochSec = expiresAtEpochSec;
            this.localRenewAtNanos = localRenewAtNanos;
            this.localExpiresAtNanos = localExpiresAtNanos;
            this.handle = handle;
        }

        long updateLeaseWindow(org.rx.net.transport.core.carrier.CarrierLease lease, long nowNanos) {
            long ttlSec = computeLeaseTtlSeconds(lease);
            long renewAfterSec = Math.max(1L, ttlSec / 2L);
            this.expiresAtEpochSec = lease.getExpiresAtEpochSec();
            this.localRenewAtNanos = nowNanos + TimeUnit.SECONDS.toNanos(renewAfterSec);
            this.localExpiresAtNanos = nowNanos + TimeUnit.SECONDS.toNanos(ttlSec);
            this.generation = lease.getGeneration();
            this.remotePort = lease.getRemotePort();
            this.carrierSecret = lease.getCarrierKey();
            return ttlSec;
        }

        boolean needsReconcile(org.rx.net.transport.core.carrier.CarrierLease renewed) {
            if (renewed == null) {
                return false;
            }
            if (renewed.getGeneration() != this.generation && this.generation > 0) {
                return true;
            }
            if (renewed.getRemotePort() > 0 && this.remotePort > 0 && renewed.getRemotePort() != this.remotePort) {
                return true;
            }
            String nextSecret = renewed.getCarrierKey();
            return nextSecret != null && !nextSecret.isEmpty()
                    && this.carrierSecret != null && !this.carrierSecret.isEmpty()
                    && !nextSecret.equals(this.carrierSecret);
        }

        static long computeLeaseTtlSeconds(org.rx.net.transport.core.carrier.CarrierLease lease) {
            long issued = lease.getIssuedAtEpochSec();
            long expires = lease.getExpiresAtEpochSec();
            if (issued > 0L && expires > issued) {
                return Math.max(2L, expires - issued);
            }
            long nowSec = System.currentTimeMillis() / 1000L;
            return Math.max(15L, expires - nowSec);
        }
    }

    static final class ManagedHopBinding {
        final SocksRpcContract facade;
        volatile String leaseId;
        volatile int hopPortFirst;
        volatile int hopPortLast;
        volatile long localRenewAtNanos;
        volatile long localExpiresAtNanos;

        ManagedHopBinding(SocksRpcContract facade, String leaseId, int hopPortFirst, int hopPortLast) {
            this.facade = facade;
            this.leaseId = leaseId;
            this.hopPortFirst = hopPortFirst;
            this.hopPortLast = hopPortLast;
        }

        long updateLeaseWindow(org.rx.net.transport.core.carrier.CarrierLease lease, long nowNanos) {
            long ttlSec = ManagedCarrierBinding.computeLeaseTtlSeconds(lease);
            long renewAfterSec = Math.max(1L, ttlSec / 2L);
            if (lease.getHopPortFirst() > 0 && lease.getHopPortLast() > lease.getHopPortFirst()) {
                this.hopPortFirst = lease.getHopPortFirst();
                this.hopPortLast = lease.getHopPortLast();
            }
            this.localRenewAtNanos = nowNanos + TimeUnit.SECONDS.toNanos(renewAfterSec);
            this.localExpiresAtNanos = nowNanos + TimeUnit.SECONDS.toNanos(ttlSec);
            return ttlSec;
        }
    }

    RssUpstreamManager(RandomList<UpstreamSupport> socksServers, RandomList<DnsResolveInterceptor> dnsInterceptors,
                       Map<String, RandomList<UpstreamSupport>> userSocksServers,
                       List<RssClientConf.SocksServer> configuredSocksServers) {
        this(socksServers, dnsInterceptors, userSocksServers, configuredSocksServers, null, CONFIG_GENERATION_SEQ.incrementAndGet());
    }

    RssUpstreamManager(RandomList<UpstreamSupport> socksServers, RandomList<DnsResolveInterceptor> dnsInterceptors,
                       Map<String, RandomList<UpstreamSupport>> userSocksServers,
                       List<RssClientConf.SocksServer> configuredSocksServers,
                       MultiplexSessionPool rpcParentSessionPool, long configGeneration) {
        this.configGeneration = configGeneration;
        this.socksServers = socksServers;
        this.dnsInterceptors = dnsInterceptors;
        this.userSocksServers = copyUserSocksServers(userSocksServers);
        this.configuredSocksServers = copyConfiguredSocksServers(configuredSocksServers);
        this.hasRestrictedUpstreams = detectRestrictedUpstreams(socksServers);
        this.rpcParentSessionPool = rpcParentSessionPool;
    }

    static RssUpstreamManager build(RssClientConf conf) {
        RandomList<UpstreamSupport> socksServers = new RandomList<>();
        RandomList<DnsResolveInterceptor> dnsInterceptors = new RandomList<>();
        List<SocksRpcContract> createdFacades = new ArrayList<>();
        Map<RpcFacadeKey, SocksRpcContract> facadeByRpcKey = new LinkedHashMap<>();
        Map<String, UpstreamSupport> supportByServerId = new LinkedHashMap<>();
        long configGeneration = CONFIG_GENERATION_SEQ.incrementAndGet();
        boolean globalManagedUdp2raw = conf.managedUdp2raw != null && conf.managedUdp2raw.isEnabled();
        boolean anyManagedUdp2raw = false;
        MultiplexSessionPool rpcParentSessionPool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
        try {
            EgressConfig defaultEgress = conf.egress == null
                    ? EgressConfig.none() : conf.egress.toClientEgressConfig();
            for (RssClientConf.SocksServer spec : conf.socksServers) {
                int weight = weightOf(spec);
                if (weight == 0) {
                    continue;
                }
                boolean standard = spec.type == RssClientConf.UpstreamType.SOCKS5 && spec.rssEndpoint == null;
                AuthenticEndpoint outer = spec.rssEndpoint == null ? null : resolveCarrierEndpoint(spec.endpoint, conf);
                AuthenticEndpoint peer = spec.rssEndpoint == null ? spec.endpoint : resolveCarrierEndpoint(spec.rssEndpoint, conf);
                EgressConfig routeEgress = standard ? EgressConfig.none()
                        : (spec.egress != null ? spec.egress.toClientEgressConfig(defaultEgress) : defaultEgress);
                RssClientConf.Egress routeEgressSpec = standard ? null : spec.egress;
                SocksRpcContract facade = null;
                if (!standard) {
                    InetSocketAddress rawRpc = spec.rpcEndpoint != null ? spec.rpcEndpoint
                            : Sockets.newEndpoint(peer.requireEndpoint(), resolveRpcPort(conf, peer.requireEndpoint()));
                    InetSocketAddress rpc = resolvePinnedEndpoint(rawRpc, conf);
                    InetSocketAddress rpcUdp = spec.rpcUdpEndpoint != null
                            ? resolvePinnedEndpoint(spec.rpcUdpEndpoint, conf) : null;
                    facade = getOrCreateRpcFacade(conf, spec, peer, rpc, rpcUdp, outer, routeEgress,
                            configGeneration, rpcParentSessionPool, facadeByRpcKey, createdFacades);
                }
                AuthenticEndpoint dial = spec.tcpClient == null ? peer : rewriteEndpoint(peer, spec.tcpClient);
                // A generation owns its facade, credentials, endpoint mapping and all pooled sessions.
                Map<String, String> parameters = new LinkedHashMap<>(dial.getParameters());
                parameters.put(UpstreamSupport.POOL_GENERATION, UUID.randomUUID().toString());
                dial = new AuthenticEndpoint(dial.getEndpoint(), dial.getUsername(), dial.getPassword(), parameters);
                UpstreamSupport support = outer != null || routeEgressSpec != null
                        ? new BoundRoute(dial, facade, outer, routeEgressSpec) : new UpstreamSupport(dial, facade);
                support.setRouteId(spec.id);
                support.setConfigGeneration(configGeneration);
                support.setStandardSocks5(standard);
                support.setEgressConfig(routeEgress);
                support.setConfiguredWeight(weight);
                support.setUdpClient(spec.udpClient);
                support.setAdaptiveUdpClient(spec.adaptiveUdpClient);
                boolean specManaged = !standard && spec.type == RssClientConf.UpstreamType.RSS
                        && (Boolean.TRUE.equals(spec.managedUdp2raw) || (spec.managedUdp2raw == null && globalManagedUdp2raw));
                if (specManaged) {
                    support.setUdp2raw(true);
                    anyManagedUdp2raw = true;
                }
                if (spec.udpPort != null && spec.udpPort > 0) {
                    support.setUdpPort(spec.udpPort);
                }
                socksServers.add(support, weight);
                supportByServerId.put(spec.id, support);
                addDnsInterceptorWeight(dnsInterceptors, facade, weight);
            }
            markUdpHopRequestedRoutes(conf, socksServers, supportByServerId);
            RssUpstreamManager mgr = new RssUpstreamManager(socksServers, dnsInterceptors,
                    buildUserSocksServers(conf.shadowUsers, supportByServerId), conf.socksServers, rpcParentSessionPool, configGeneration);
            if (anyManagedUdp2raw) {
                org.rx.net.transport.core.carrier.ManagedUdp2rawConfig u2rCfg = conf.managedUdp2raw != null
                        ? conf.managedUdp2raw.copy().setEnabled(true)
                        : new org.rx.net.transport.core.carrier.ManagedUdp2rawConfig().setEnabled(true);
                mgr.clientCarrierManager = org.rx.net.transport.core.carrier.TransportCarrierManager.createClient(u2rCfg);
            }
            return mgr;
        } catch (Throwable e) {
            for (SocksRpcContract facade : createdFacades) {
                tryClose(facade);
            }
            tryClose(rpcParentSessionPool);
            throw InvalidException.sneaky(e);
        }
    }

    boolean tryRetainDnsQuery() {
        if (closed) {
            return false;
        }
        inFlightDnsQueries.incrementAndGet();
        if (closed) {
            inFlightDnsQueries.decrementAndGet();
            return false;
        }
        return true;
    }

    void releaseDnsQuery() {
        inFlightDnsQueries.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    int inFlightDnsQueryCount() {
        return inFlightDnsQueries.get();
    }

    int activeConnectionCount() {
        int count = inFlightDnsQueryCount();
        Set<UpstreamSupport> supports = Collections.newSetFromMap(new IdentityHashMap<UpstreamSupport, Boolean>());
        if (socksServers != null) {
            supports.addAll(socksServers.readOnlySnapshot());
        }
        for (UpstreamSupport support : supports) {
            if (support != null) {
                count += support.activeConnectionCount();
            }
        }
        return count;
    }

    void addPublicIpWhiteList() {
        InetAddress observed = null;
        try {
            observed = Sockets.parseIpAddress(Sockets.getPublicIp());
        } catch (Exception unavailable) {
            log.debug("No public IPv4 observation, registering authenticated RPC peer", unavailable);
        }
        InetAddress addr = observed;
        eachQuietly(dnsInterceptors, interceptor -> {
            if (interceptor instanceof SocksRpcContract) {
                ((SocksRpcContract) interceptor).addWhiteList(addr, SocksRpcContract.rpcToken());
            }
        });
    }

    String observedWowPublicIp() {
        if (socksServers == null) {
            return null;
        }
        for (UpstreamSupport support : socksServers.readOnlySnapshot()) {
            SocksRpcContract rpc = support.getFacade();
            if (rpc instanceof ForwardingSocksRpcContract) {
                WowEndpointPublisher publisher = ((ForwardingSocksRpcContract) rpc).wowPublisher;
                if (publisher != null) {
                    String ip = publisher.observedPublicIp();
                    if (ip != null) {
                        return ip;
                    }
                }
            }
        }
        return null;
    }

    void startHealthCheck(RssClientConf conf) {
        long periodMillis = healthCheckPeriodMillis(conf);
        long initialDelay = Math.min(200L, periodMillis);
        healthTask = Tasks.schedulePeriod(this::refreshHealth, initialDelay, periodMillis);
    }

    void cancelHealthCheck() {
        ScheduledFuture<?> task = healthTask;
        if (task != null) {
            task.cancel(false);
            healthTask = null;
        }
    }

    void refreshHealth() {
        if (closing || closed || socksServers == null) {
            return;
        }
        for (UpstreamSupport support : socksServers.readOnlySnapshot()) {
            if (support == null || support.getFacade() == null) {
                // Standard SOCKS5 peers have no RPC control plane; they rely on passive capability health.
                continue;
            }
            try {
                boolean rpcHealthy = pingUpstream(support);
                // S02: Decouple RPC control-plane health from plain TCP/Native data-plane weight.
                // RPC failure degrades Capability.RPC and DNS RPC interceptors ONLY, never zeroing plain TCP weights!
                updateRpcHealth(support, rpcHealthy);
                if (rpcHealthy && !support.isClosed()) {
                    prefetchNativeCapabilitiesAndGrant(support);
                    ensureManagedUdp2rawCarrier(support);
                    ensureManagedPortHoppingLease(support);
                }
            } catch (Throwable err) {
                log.warn("rss upstream health tick error for route={}: {}", support.getRouteId(), err.toString());
            }
        }
    }

    /**
     * S03/S1: Acquires or renews server EXTERNAL_UDP2RAW lease over authenticated FAST RPC and starts the shared
     * per-remote client udp2raw carrier off-EventLoop when managedUdp2raw is enabled on this route.
     */
    void ensureManagedUdp2rawCarrier(UpstreamSupport support) {
        org.rx.net.transport.core.carrier.TransportCarrierManager cm = this.clientCarrierManager;
        if (cm == null || closed || closing || support == null || support.isClosed()
                || !support.isUdp2raw() || support.getFacade() == null) {
            return;
        }
        SocksRpcCapabilities caps = support.getCachedCapabilities();
        if (caps == null || !caps.has(SocksRpcCapabilities.EXTERNAL_RAW_CARRIER)) {
            return;
        }
        SocksRpcContract facade = support.getFacade();
        String token = SocksRpcContract.rpcToken();
        long nowNanos = System.nanoTime();
        ManagedCarrierBinding existing = managedCarrierBindings.get(support);
        if (existing != null && existing.handle != null
                && existing.handle.state() == org.rx.net.transport.core.carrier.CarrierLifecycleState.READY) {
            if (nowNanos - existing.localRenewAtNanos < 0L) {
                return;
            }
            try {
                org.rx.net.transport.core.carrier.CarrierLease renewed =
                        facade.renewCarrierLease(existing.leaseId, token);
                if (renewed != null) {
                    boolean rotated = existing.needsReconcile(renewed);
                    long ttlSec = existing.updateLeaseWindow(renewed, nowNanos);
                    if (rotated) {
                        // S06: Server udp2raw restarted with new generation/port/key -> reconcile local client carrier!
                        org.rx.net.transport.core.carrier.TransportCarrierManager.ClientCarrierHandle nextHandle =
                                cm.acquireClientUdp2raw(existing.remoteHost, renewed);
                        nextHandle.adoptLeaseId(existing.leaseId);
                        org.rx.net.transport.core.carrier.TransportCarrierManager.ClientCarrierHandle prevHandle = existing.handle;
                        existing.handle = nextHandle;
                        if (prevHandle != null && prevHandle != nextHandle) {
                            try {
                                prevHandle.close();
                            } catch (Throwable ignored) {
                            }
                        }
                        support.setAdaptiveUdpClient(nextHandle.localUdpEndpoint());
                        support.setUdpClient(nextHandle.localUdpEndpoint());
                        log.info("Reconciled rotated managed udp2raw lease {} for route={} gen={} local={} remote={}:{}",
                                existing.leaseId, support.getRouteId(), renewed.getGeneration(),
                                nextHandle.localUdpEndpoint(), existing.remoteHost, renewed.getRemotePort());
                    } else {
                        log.info("Renewed managed udp2raw lease {} for route={} ttl={}s",
                                existing.leaseId, support.getRouteId(), ttlSec);
                    }
                    return;
                }
                log.warn("Managed udp2raw lease {} expired on server for route={}, re-acquiring",
                        existing.leaseId, support.getRouteId());
            } catch (Throwable err) {
                log.warn("Failed to renew managed udp2raw lease {} for route={}: {}",
                        existing.leaseId, support.getRouteId(), err.toString());
                if (nowNanos - existing.localExpiresAtNanos < 0L) {
                    return;
                }
            }
        }
        String peerId = support.getEndpoint() != null && support.getEndpoint().getUsername() != null
                ? support.getEndpoint().getUsername() : "";
        String remoteHost = support.getEndpoint() != null && support.getEndpoint().getEndpoint() != null
                ? support.getEndpoint().requireEndpoint().getHostString() : null;
        if (remoteHost == null || remoteHost.trim().isEmpty()) {
            return;
        }
        org.rx.net.transport.core.carrier.CarrierLease lease = null;
        try {
            lease = facade.acquireCarrierLease(
                    org.rx.net.transport.core.carrier.CarrierType.EXTERNAL_UDP2RAW.wireName, peerId, token);
            if (lease == null) {
                return;
            }
            org.rx.net.transport.core.carrier.TransportCarrierManager.ClientCarrierHandle handle =
                    cm.acquireClientUdp2raw(remoteHost, lease);
            // S03/S1: Only release a duplicate server lease when another live route already owns handle.leaseId().
            // If reusing our own slot after a server lease expired (or after zero-ref idle grace), adopt the fresh leaseId!
            ManagedCarrierBinding otherLive = (handle.isReusedExisting() && handle.leaseId() != null
                    && !handle.leaseId().equals(lease.getLeaseId()))
                    ? findLiveBindingForLease(support, handle.leaseId(), nowNanos) : null;
            ManagedCarrierBinding binding;
            if (otherLive != null) {
                try {
                    facade.releaseCarrierLease(lease.getLeaseId(), token);
                } catch (Throwable ignored) {
                }
                binding = new ManagedCarrierBinding(
                        facade, remoteHost, otherLive.leaseId, otherLive.expiresAtEpochSec,
                        otherLive.localRenewAtNanos, otherLive.localExpiresAtNanos, handle);
                binding.generation = otherLive.generation;
                binding.remotePort = otherLive.remotePort;
                binding.carrierSecret = otherLive.carrierSecret;
            } else {
                handle.adoptLeaseId(lease.getLeaseId());
                binding = new ManagedCarrierBinding(facade, remoteHost, lease.getLeaseId(),
                        lease.getExpiresAtEpochSec(), 0L, 0L, handle);
                binding.updateLeaseWindow(lease, nowNanos);
            }
            ManagedCarrierBinding prev = managedCarrierBindings.put(support, binding);
            if (prev != null && prev.handle != null && prev.handle != handle) {
                prev.handle.close();
            }
            support.setAdaptiveUdpClient(handle.localUdpEndpoint());
            support.setUdpClient(handle.localUdpEndpoint());
            log.info("Activated managed client udp2raw carrier route={} lease={} local={} remote={}:{} reused={}",
                    support.getRouteId(), binding.leaseId, handle.localUdpEndpoint(), remoteHost,
                    lease.getRemotePort(), handle.isReusedExisting());
        } catch (Throwable err) {
            if (lease != null && lease.getLeaseId() != null) {
                try {
                    facade.releaseCarrierLease(lease.getLeaseId(), token);
                } catch (Throwable ignored) {
                }
            }
            log.warn("Failed to acquire managed udp2raw carrier for route={}: {}", support.getRouteId(), err.toString());
        }
    }

    private static void markUdpHopRequestedRoutes(RssClientConf conf, RandomList<UpstreamSupport> allServers,
                                                  Map<String, UpstreamSupport> byId) {
        if (conf == null || conf.shadowUsers == null || allServers == null) {
            return;
        }
        for (ShadowUser u : conf.shadowUsers) {
            if (u == null || u.transport == null || !u.transport.udpHop()) {
                continue;
            }
            if (u.socksServers == null || u.socksServers.isEmpty()) {
                for (UpstreamSupport s : allServers.readOnlySnapshot()) {
                    if (s != null && !s.isStandardSocks5() && !s.isUdp2raw()) {
                        s.setUdpHopRequested(true);
                    }
                }
            } else {
                for (String id : u.socksServers) {
                    UpstreamSupport s = byId.get(id);
                    if (s != null && !s.isStandardSocks5() && !s.isUdp2raw()) {
                        s.setUdpHopRequested(true);
                    }
                }
            }
        }
    }

    /**
     * U00a/S04: Acquires and renews server PORT_HOPPING lease over authenticated FAST RPC for routes
     * configured with {@code udpHop=true}, activating the full 512/128-port Linux redirect range on demand.
     */
    void ensureManagedPortHoppingLease(UpstreamSupport support) {
        if (closed || closing || support == null || support.isClosed()
                || !support.isUdpHopRequested() || support.isUdp2raw() || support.getFacade() == null) {
            return;
        }
        SocksRpcContract facade = support.getFacade();
        String token = SocksRpcContract.rpcToken();
        long nowNanos = System.nanoTime();
        ManagedHopBinding existing = managedHopBindings.get(support);
        if (existing != null && existing.leaseId != null) {
            if (nowNanos - existing.localRenewAtNanos < 0L) {
                return;
            }
            try {
                org.rx.net.transport.core.carrier.CarrierLease renewed =
                        facade.renewCarrierLease(existing.leaseId, token);
                if (renewed != null) {
                    long ttlSec = existing.updateLeaseWindow(renewed, nowNanos);
                    if (existing.hopPortFirst > 0 && existing.hopPortLast > existing.hopPortFirst) {
                        support.setHopPortFirst(existing.hopPortFirst);
                        support.setHopPortLast(existing.hopPortLast);
                    }
                    log.debug("Renewed port-hopping lease {} for route={} range={}-{} ttl={}s",
                            existing.leaseId, support.getRouteId(), existing.hopPortFirst, existing.hopPortLast, ttlSec);
                    return;
                }
            } catch (Throwable err) {
                log.warn("Failed to renew port-hopping lease {} for route={}: {}",
                        existing.leaseId, support.getRouteId(), err.toString());
                if (nowNanos - existing.localExpiresAtNanos < 0L) {
                    return;
                }
            }
        }
        String peerId = support.getEndpoint() != null && support.getEndpoint().getUsername() != null
                ? support.getEndpoint().getUsername() : "";
        try {
            org.rx.net.transport.core.carrier.CarrierLease lease = facade.acquireCarrierLease(
                    org.rx.net.transport.core.carrier.CarrierType.PORT_HOPPING.wireName, peerId, token);
            if (lease == null || lease.getLeaseId() == null) {
                return;
            }
            ManagedHopBinding binding = new ManagedHopBinding(
                    facade, lease.getLeaseId(), lease.getHopPortFirst(), lease.getHopPortLast());
            binding.updateLeaseWindow(lease, nowNanos);
            managedHopBindings.put(support, binding);
            if (lease.getHopPortFirst() > 0 && lease.getHopPortLast() > lease.getHopPortFirst()) {
                support.setHopPortFirst(lease.getHopPortFirst());
                support.setHopPortLast(lease.getHopPortLast());
            }
            log.info("Activated port-hopping lease {} for route={} range={}-{}",
                    binding.leaseId, support.getRouteId(), binding.hopPortFirst, binding.hopPortLast);
        } catch (Throwable err) {
            log.warn("Failed to acquire port-hopping lease for route={}: {}", support.getRouteId(), err.toString());
        }
    }

    private ManagedCarrierBinding findLiveBindingForLease(UpstreamSupport excludeSupport, String leaseId, long nowNanos) {
        if (leaseId == null || leaseId.isEmpty()) {
            return null;
        }
        for (Map.Entry<UpstreamSupport, ManagedCarrierBinding> e : managedCarrierBindings.entrySet()) {
            if (e.getKey() == excludeSupport) {
                continue;
            }
            ManagedCarrierBinding b = e.getValue();
            if (b != null && leaseId.equals(b.leaseId) && b.handle != null
                    && b.handle.state() == org.rx.net.transport.core.carrier.CarrierLifecycleState.READY
                    && (nowNanos - b.localExpiresAtNanos < 0L)) {
                return b;
            }
        }
        return null;
    }

    /**
     * S02: Updates RPC capability and DNS interceptor health independently from data-plane TCP weights.
     * Plain TCP routes remain online even when the optional RPC control plane is unreachable or timing out.
     */
    void updateRpcHealth(UpstreamSupport support, boolean rpcHealthy) {
        if (support == null || support.getFacade() == null) {
            return;
        }
        boolean wasRpcHealthy = support.isCapabilityHealthy(UpstreamSupport.Capability.RPC);
        int failureThreshold = healthFailureThreshold();
        long rpcCooldownMillis = Math.max(healthCheckPeriodMillis(RssClient.rssConf) * 2L,
                UpstreamSupport.DEFAULT_PASSIVE_COOLDOWN_MILLIS);
        int failureCount;
        if (rpcHealthy) {
            support.setHealthFailureCount(0);
            support.recordSuccess(UpstreamSupport.Capability.RPC);
            failureCount = 0;
        } else {
            failureCount = support.getHealthFailureCount() + 1;
            support.setHealthFailureCount(failureCount);
            support.recordFailure(UpstreamSupport.Capability.RPC, failureThreshold, rpcCooldownMillis);
        }
        boolean nowRpcHealthy = support.isCapabilityHealthy(UpstreamSupport.Capability.RPC);
        setWeightIfPresent(dnsInterceptors, support.getFacade(), healthyDnsInterceptorWeight(support.getFacade()));
        DiagnosticMetrics.record("rss.upstream.rpc.health", nowRpcHealthy ? 1D : 0D,
                "endpoint=" + support.getEndpoint().getEndpoint());
        DiagnosticMetrics.record("rss.upstream.health.failures", failureCount,
                "endpoint=" + support.getEndpoint().getEndpoint());
        if (!rpcHealthy && nowRpcHealthy) {
            log.warn("rss upstream {} RPC health check failed {}/{} (plain TCP unaffected)",
                    support.getEndpoint().getEndpoint(), failureCount, failureThreshold);
        }
        if (wasRpcHealthy != nowRpcHealthy) {
            if (support.getFacade() instanceof ForwardingSocksRpcContract) {
                ((ForwardingSocksRpcContract) support.getFacade()).invalidateCapabilities();
            }
            log.info("rss upstream {} RPC health {} (plain TCP unaffected)",
                    support.getEndpoint().getEndpoint(), nowRpcHealthy ? "UP" : "DOWN");
        }
    }

    /**
     * Background control-plane prefetch of server capabilities and short-lived Native v4 0-RTT grant (N2/N3).
     * Runs strictly off Netty EventLoops so hot business stream OPEN paths perform ZERO RPCs!
     */
    static void prefetchNativeCapabilitiesAndGrant(UpstreamSupport support) {
        if (support == null || support.isClosed() || support.getFacade() == null || support.isStandardSocks5()) {
            return;
        }
        SocksRpcContract facade = support.getFacade();
        String token = SocksRpcContract.rpcToken();
        try {
            org.rx.net.socks.SocksRpcCapabilitiesCache cache = org.rx.net.socks.SocksRpcCapabilitiesCache.forFacade(facade);
            org.rx.net.socks.SocksRpcCapabilities caps = cache != null
                    ? cache.get(token, () -> facade.capabilities(token))
                    : facade.capabilities(token);
            if (caps != null) {
                support.setCachedCapabilities(caps);
            }
            if (caps != null && caps.has(org.rx.net.socks.SocksRpcCapabilities.NATIVE_GRANT)) {
                long nowSec = System.currentTimeMillis() / 1000L;
                org.rx.net.transport.core.wire.NativeProtocol.NativeGrant cur = support.peekValidNativeGrant();
                boolean needRenew = cur == null
                        || cur.needsRenewal(nowSec, 60L)
                        || cur.serverInstanceId != caps.getServerInstanceId()
                        || cur.serverGeneration != caps.getServerGeneration();
                if (needRenew) {
                    String peerId = support.getEndpoint() != null && support.getEndpoint().getUsername() != null
                            ? support.getEndpoint().getUsername() : "";
                    org.rx.net.transport.core.wire.NativeProtocol.NativeGrant fresh = facade.issueNativeGrant(peerId, token);
                    if (fresh != null) {
                        support.updateNativeGrant(fresh);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Transient RPC errors never downgrade protocol or disturb active sessions (N2).
        }
    }

    void updateHealth(RandomList<UpstreamSupport> servers, UpstreamSupport support, boolean healthy, boolean updateDns) {
        if (support == null || servers == null) {
            return;
        }
        boolean previous = support.isHealthy();
        int failureThreshold = healthFailureThreshold();
        boolean effectiveHealthy;
        int failureCount;
        if (healthy) {
            support.setHealthFailureCount(0);
            failureCount = 0;
            effectiveHealthy = true;
        } else {
            failureCount = support.getHealthFailureCount() + 1;
            support.setHealthFailureCount(failureCount);
            effectiveHealthy = previous && failureCount < failureThreshold;
        }

        support.setHealthy(effectiveHealthy);
        if (healthy && support.getFacade() != null) {
            support.recordSuccess(UpstreamSupport.Capability.RPC);
        }
        int weight = effectiveHealthy ? Math.max(0, support.getConfiguredWeight()) : 0;
        syncWeight(servers, support, weight, updateDns);
        DiagnosticMetrics.record("rss.upstream.health", effectiveHealthy ? 1D : 0D,
                "endpoint=" + support.getEndpoint().getEndpoint());
        DiagnosticMetrics.record("rss.upstream.health.failures", failureCount,
                "endpoint=" + support.getEndpoint().getEndpoint());
        if (!healthy && effectiveHealthy) {
            log.warn("rss upstream {} health check failed {}/{}", support.getEndpoint().getEndpoint(),
                    failureCount, failureThreshold);
        }
        if (previous != effectiveHealthy) {
            if (support.getFacade() instanceof ForwardingSocksRpcContract) {
                ((ForwardingSocksRpcContract) support.getFacade()).invalidateCapabilities();
            }
            log.info("rss upstream {} health {}", support.getEndpoint().getEndpoint(), effectiveHealthy ? "UP" : "DOWN");
        }
    }

    /** Single synchronized weight update entry across global, user, compatibility, and DNS indices. */
    void syncWeight(RandomList<UpstreamSupport> primaryList, UpstreamSupport support, int weight, boolean updateDns) {
        setWeightIfPresent(primaryList, support, weight);
        if (primaryList != socksServers) {
            setWeightIfPresent(socksServers, support, weight);
        }
        if (updateDns && support.getFacade() != null) {
            setWeightIfPresent(dnsInterceptors, support.getFacade(), healthyDnsInterceptorWeight(support.getFacade()));
        }
        if (userSocksServers != null && !userSocksServers.isEmpty()) {
            for (RandomList<UpstreamSupport> userServers : userSocksServers.values()) {
                setWeightIfPresent(userServers, support, weight);
            }
        }
        if (!filteredSocksServers.isEmpty()) {
            for (RandomList<UpstreamSupport> filteredServers : filteredSocksServers.values()) {
                setWeightIfPresent(filteredServers, support, weight);
            }
        }
    }

    int healthyDnsInterceptorWeight(SocksRpcContract facade) {
        if (facade == null || socksServers == null) {
            return 0;
        }
        int weight = 0;
        for (UpstreamSupport support : socksServers.readOnlySnapshot()) {
            if (support != null && support.getFacade() == facade
                    && support.isHealthy() && support.isCapabilityHealthy(UpstreamSupport.Capability.RPC)) {
                weight += Math.max(0, support.getConfiguredWeight());
            }
        }
        return weight;
    }

    void closeLater() {
        if (closed) {
            return;
        }
        closing = true;
        socks5Dns.markDraining();
        long now = System.currentTimeMillis();
        long delayMillis = Math.min(UPSTREAM_CLOSE_DELAY_MILLIS, UPSTREAM_CLOSE_MAX_WAIT_MILLIS);
        long deadline = now + UPSTREAM_CLOSE_MAX_WAIT_MILLIS;
        if (closeDeadlineMillis <= 0L || closeDeadlineMillis > deadline) {
            closeDeadlineMillis = deadline;
        }
        closeCheckMillis = now + delayMillis;
        cancelHealthCheck();
        Tasks.setTimeout(this::closeWhenIdle, delayMillis);
    }

    void closeWhenIdle() {
        if (closed) {
            return;
        }
        int active = activeConnectionCount();
        if (active > 0) {
            long deadline = closeDeadlineMillis;
            if (deadline > 0L && System.currentTimeMillis() >= deadline) {
                log.warn("rssConf old upstream force close activeConnections={} after maxWait={}ms",
                        active, UPSTREAM_CLOSE_MAX_WAIT_MILLIS);
                closeQuietly();
                return;
            }
            log.info("rssConf old upstream wait activeConnections={}", active);
            closeCheckMillis = System.currentTimeMillis() + UPSTREAM_CLOSE_CHECK_MILLIS;
            Tasks.setTimeout(this::closeWhenIdle, UPSTREAM_CLOSE_CHECK_MILLIS);
            return;
        }
        closeQuietly();
    }

    void closeQuietly() {
        if (closed) {
            return;
        }
        closed = true;
        closing = true;
        cancelHealthCheck();
        socks5Dns.close();
        String token = SocksRpcContract.rpcToken();
        Set<String> releasedLeaseIds = new java.util.HashSet<>();
        for (ManagedCarrierBinding binding : managedCarrierBindings.values()) {
            try {
                if (binding.handle != null) {
                    binding.handle.close();
                }
            } catch (Throwable ignored) {
            }
            if (binding.facade != null && binding.leaseId != null && releasedLeaseIds.add(binding.leaseId)) {
                try {
                    binding.facade.releaseCarrierLease(binding.leaseId, token);
                } catch (Throwable ignored) {
                }
            }
        }
        managedCarrierBindings.clear();
        for (ManagedHopBinding hopBinding : managedHopBindings.values()) {
            if (hopBinding != null && hopBinding.facade != null && hopBinding.leaseId != null
                    && releasedLeaseIds.add(hopBinding.leaseId)) {
                try {
                    hopBinding.facade.releaseCarrierLease(hopBinding.leaseId, token);
                } catch (Throwable ignored) {
                }
            }
        }
        managedHopBindings.clear();
        org.rx.net.transport.core.carrier.TransportCarrierManager cm = this.clientCarrierManager;
        this.clientCarrierManager = null;
        if (cm != null) {
            tryClose(cm);
        }
        Set<SocksRpcContract> facades = Collections.newSetFromMap(new IdentityHashMap<SocksRpcContract, Boolean>());
        if (socksServers != null) {
            for (UpstreamSupport support : socksServers.readOnlySnapshot()) {
                closeUpstreamEndpoint(support);
                if (support.getFacade() != null) {
                    facades.add(support.getFacade());
                }
            }
        }
        for (SocksRpcContract facade : facades) {
            tryClose(facade);
        }
        tryClose(rpcParentSessionPool);
    }

    RandomList<UpstreamSupport> resolveUserServers(TrafficUser user) {
        return resolveUserSocksServers(socksServers, userSocksServers, user);
    }

    UpstreamSupport selectCompatibleUpstream(RssClientConf conf, SocksContext e, SocksConfig profile,
                                             boolean tcp, boolean allowSourceSteering, String upstreamId) {
        return selectCompatibleUpstreamForIds(conf, e, profile, tcp, allowSourceSteering,
                upstreamId == null ? Collections.emptyList() : Collections.singletonList(upstreamId));
    }

    UpstreamSupport selectCompatibleUpstreamForIds(RssClientConf conf, SocksContext e, SocksConfig profile,
                                                   boolean tcp, boolean allowSourceSteering, List<String> upstreamIds) {
        InetAddress srcHost = RssClient.sourceAddress(e.getSource());
        InetSocketAddress dstEp = e.getFirstDestination();
        RandomList<UpstreamSupport> servers = resolveUserServers(e.getUser());
        String userKey = e.getUser() == null || e.getUser().isAnonymous() ? "" : e.getUser().getUsername();
        RandomList<UpstreamSupport> compatible = compatibleUpstreams(servers, userKey, profile, tcp);
        if (compatible == null || compatible.isEmpty()) {
            String username = e.getUser() == null ? "anonymous" : e.getUser().getUsername();
            throw new InvalidException("No compatible socks upstream user={} src={} dst={} tcp={}",
                    username, srcHost, dstEp, tcp);
        }
        UpstreamSupport.Capability capability = tcp ? UpstreamSupport.Capability.TCP : UpstreamSupport.Capability.UDP;
        if (upstreamIds != null && upstreamIds.size() == 1) {
            String upstreamId = upstreamIds.get(0);
            // A pin is strict even with fail-open enabled. Only the selected peer may change transport.
            UpstreamSupport peer = pinnedPeer(compatible, upstreamId);
            if (peer == null || !peer.isCapabilityHealthy(capability)) {
                throw new InvalidException("Unavailable route upstream {} for {}", upstreamId, capability);
            }
            return peer;
        }
        RandomList<UpstreamSupport> pool = compatible;
        if (upstreamIds != null && upstreamIds.size() > 1) {
            // A multi-upstream pin is strict even with fail-open enabled: filter by capability health.
            pool = pinnedPeers(compatible, upstreamIds, capability);
            if (pool.isEmpty()) {
                throw new InvalidException("Unavailable route upstreams {} for {}", upstreamIds, capability);
            }
        }
        boolean preferAdaptiveUdp = tcp && profile.isAdaptiveTcp();
        UpstreamSupport next;
        try {
            next = nextUpstream(pool, srcHost, dstEp, allowSourceSteering,
                    RssClient.sourceSteeringTtl(e.getUser(), conf), capability, preferAdaptiveUdp);
        } catch (InvalidException ex) {
            String username = e.getUser() == null ? "anonymous" : e.getUser().getUsername();
            throw new InvalidException("No socks upstream user={} src={} dst={}", username, srcHost, dstEp, ex);
        }
        if (conf != null && conf.hasDebugFlag()) {
            log.debug("route upSvr src {} dst {} -> {}", srcHost, dstEp, next.getEndpoint().getEndpoint());
        }
        return next;
    }

    private static UpstreamSupport pinnedPeer(RandomList<UpstreamSupport> servers, String id) {
        List<UpstreamSupport> peers = servers.readOnlySnapshot();
        for (int i = 0; i < peers.size(); i++) {
            UpstreamSupport peer = peers.get(i);
            if (id.equals(peer.getRouteId())) {
                return !peer.isClosed() && peer.getConfiguredWeight() > 0 && runtimeWeight(servers, peer) > 0 ? peer : null;
            }
        }
        return null;
    }

    private static RandomList<UpstreamSupport> pinnedPeers(RandomList<UpstreamSupport> servers, List<String> ids,
                                                           UpstreamSupport.Capability capability) {
        RandomList<UpstreamSupport> subset = new RandomList<>();
        List<UpstreamSupport> peers = servers.readOnlySnapshot();
        for (int i = 0; i < peers.size(); i++) {
            UpstreamSupport peer = peers.get(i);
            if (peer == null || peer.isClosed() || peer.getConfiguredWeight() <= 0 || !ids.contains(peer.getRouteId())) {
                continue;
            }
            if (capability != null && !peer.isCapabilityHealthy(capability)) {
                continue;
            }
            int weight = runtimeWeight(servers, peer);
            if (weight > 0) {
                subset.add(peer, weight);
            }
        }
        return subset;
    }

    RandomList<UpstreamSupport> compatibleUpstreams(RandomList<UpstreamSupport> servers, String userKey,
                                                    SocksConfig profile, boolean tcp) {
        if (servers == null || servers.isEmpty() || !hasRestrictedUpstreams) {
            return servers;
        }
        String cacheKey = (userKey == null ? "" : userKey) + "#" + compatibleCapabilityKey(profile, tcp);
        return filteredSocksServers.computeIfAbsent(cacheKey, k -> {
            List<UpstreamSupport> all = servers.readOnlySnapshot();
            boolean allMatch = true;
            for (UpstreamSupport support : all) {
                if (!isCompatibleUpstream(profile, support, tcp)) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) {
                return servers;
            }
            RandomList<UpstreamSupport> filtered = new RandomList<>();
            for (UpstreamSupport support : all) {
                if (isCompatibleUpstream(profile, support, tcp)) {
                    int weight = support.isHealthy() ? Math.max(0, support.getConfiguredWeight()) : 0;
                    filtered.add(support, weight);
                }
            }
            return filtered;
        });
    }

    /**
     * Selects up to {@code maxAttempts} distinct DNS-capable remote upstreams strictly within the
     * user's allowed set, honoring weights and capability health (RPC for RSS/nested/UDPClient,
     * DNS_UDP/DNS_TCP for standard SOCKS5).
     */
    List<UpstreamSupport> selectDnsCandidates(TrafficUser user, boolean tcp, int maxAttempts, String upstreamId) {
        return selectDnsCandidatesForIds(user, tcp, maxAttempts,
                upstreamId == null ? Collections.emptyList() : Collections.singletonList(upstreamId));
    }

    List<UpstreamSupport> selectDnsCandidatesForIds(TrafficUser user, boolean tcp, int maxAttempts, List<String> upstreamIds) {
        if (maxAttempts <= 0) {
            return Collections.emptyList();
        }
        RandomList<UpstreamSupport> servers = resolveUserServers(user);
        if (servers == null || servers.isEmpty()) {
            return Collections.emptyList();
        }
        if (upstreamIds != null && upstreamIds.size() == 1) {
            UpstreamSupport peer = pinnedPeer(servers, upstreamIds.get(0));
            return peer != null && peer.isDnsCapable() && (isPrimaryDnsHealthy(peer, tcp) || canRetryDnsTcp(peer, tcp))
                    ? Collections.singletonList(peer) : Collections.emptyList();
        }
        if (upstreamIds != null && upstreamIds.size() > 1) {
            servers = pinnedPeers(servers, upstreamIds, null);
            if (servers.isEmpty()) {
                return Collections.emptyList();
            }
        }
        List<UpstreamSupport> all = servers.readOnlySnapshot();
        List<UpstreamSupport> primary = new ArrayList<>(all.size());
        List<UpstreamSupport> alternate = tcp ? Collections.<UpstreamSupport>emptyList() : new ArrayList<UpstreamSupport>(all.size());
        for (UpstreamSupport candidate : all) {
            if (candidate == null || candidate.isClosed() || candidate.getConfiguredWeight() <= 0 || !candidate.isDnsCapable()) {
                continue;
            }
            if (runtimeWeight(servers, candidate) <= 0) {
                continue;
            }
            if (isPrimaryDnsHealthy(candidate, tcp)) {
                primary.add(candidate);
            } else if (canRetryDnsTcp(candidate, tcp)) {
                alternate.add(candidate);
            }
        }
        List<UpstreamSupport> ordered = new ArrayList<>(Math.min(maxAttempts, primary.size() + alternate.size()));
        appendWeightedDistinct(ordered, servers, primary, maxAttempts);
        if (ordered.size() < maxAttempts && !alternate.isEmpty()) {
            appendWeightedDistinct(ordered, servers, alternate, maxAttempts);
        }
        return ordered;
    }

    UpstreamSupport selectHealthyRpc(TrafficUser user) {
        return nextHealthyRpcUpstream(resolveUserServers(user));
    }

    private static boolean canRetryDnsTcp(UpstreamSupport candidate, boolean tcp) {
        return !tcp && candidate.isStandardSocks5() && candidate.isCapabilityHealthy(UpstreamSupport.Capability.DNS_TCP);
    }

    private static boolean isPrimaryDnsHealthy(UpstreamSupport candidate, boolean tcp) {
        if (candidate.getFacade() != null) {
            return candidate.isCapabilityHealthy(UpstreamSupport.Capability.RPC);
        }
        if (candidate.isStandardSocks5()) {
            return candidate.isCapabilityHealthy(tcp
                    ? UpstreamSupport.Capability.DNS_TCP
                    : UpstreamSupport.Capability.DNS_UDP);
        }
        return false;
    }

    private static void appendWeightedDistinct(List<UpstreamSupport> target, RandomList<UpstreamSupport> servers,
                                               List<UpstreamSupport> pool, int maxCount) {
        if (pool.isEmpty() || target.size() >= maxCount) {
            return;
        }
        List<UpstreamSupport> remaining = new ArrayList<>(pool);
        while (!remaining.isEmpty() && target.size() < maxCount) {
            int totalWeight = 0;
            for (UpstreamSupport candidate : remaining) {
                int w = runtimeWeight(servers, candidate);
                if (w > 0) {
                    totalWeight += w;
                }
            }
            if (totalWeight <= 0) {
                break;
            }
            int pick = ThreadLocalRandom.current().nextInt(totalWeight);
            UpstreamSupport chosen = null;
            int chosenIdx = -1;
            for (int i = 0; i < remaining.size(); i++) {
                UpstreamSupport candidate = remaining.get(i);
                int w = runtimeWeight(servers, candidate);
                if (w <= 0) {
                    continue;
                }
                pick -= w;
                if (pick < 0) {
                    chosen = candidate;
                    chosenIdx = i;
                    break;
                }
            }
            if (chosen == null) {
                break;
            }
            remaining.remove(chosenIdx);
            target.add(chosen);
        }
    }

    static boolean pingUpstream(UpstreamSupport support) {
        if (support == null || support.getFacade() == null) {
            return true;
        }
        SocksRpcContract facade = support.getFacade();
        if (facade instanceof ForwardingSocksRpcContract) {
            facade = ((ForwardingSocksRpcContract) facade).delegate;
        }
        if (Remoting.isHealthy(facade)) {
            return true;
        }
        RssClientConf conf = RssClient.rssConf;
        int timeoutMillis = conf == null ? 3000 : resolveRpcRequestTimeoutMillis(conf);
        return Remoting.ping(facade, timeoutMillis);
    }

    static boolean isCompatibleUpstream(SocksConfig profile, UpstreamSupport support, boolean tcp) {
        if (profile == null || support == null) {
            return false;
        }
        if (profile.isUdpHop() && profile.isUdp2raw()) {
            return false;
        }
        if (!support.isStandardSocks5()) {
            if (profile.isUdp2raw()) {
                boolean hasExplicitMapping = support.getUdpClient() != null;
                SocksRpcCapabilities caps = support.getCachedCapabilities();
                boolean hasManagedCarrier = support.isUdp2raw()
                        || (caps != null && caps.has(SocksRpcCapabilities.EXTERNAL_RAW_CARRIER));
                return (hasExplicitMapping || hasManagedCarrier)
                        && ((tcp && profile.isAdaptiveTcp()) || (!tcp && profile.isDailyUdp()));
            }
            if (support.getUdpClient() != null
                    && ((!profile.isAdaptiveTcp() && tcp) || (!profile.isDailyUdp() && !tcp) || profile.isUdpHop())) {
                return false;
            }
            return true;
        }
        return !profile.isAdaptiveTcp()
                && !profile.isDailyUdp()
                && !profile.isUdpHop()
                && !profile.isUdp2raw()
                && !profile.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
    }

    static int compatibleCapabilityKey(SocksConfig profile, boolean tcp) {
        boolean requiresRss = profile.isAdaptiveTcp()
                || profile.isDailyUdp()
                || profile.getTransportFlags().has(TransportFlags.RSS_PSK_AES);
        boolean allowsFixedUdp = (tcp ? profile.isAdaptiveTcp() : profile.isDailyUdp()) && !profile.isUdpHop();
        return (tcp ? 1 : 0) | (requiresRss ? 2 : 0) | (allowsFixedUdp ? 4 : 0) | (profile.isUdp2raw() ? 8 : 0);
    }

    static SocksConfig outboundForRoute(SocksConfig profile, SocksConfig standard, UpstreamSupport next, boolean tcp) {
        if (profile.isUdpHop() && profile.isUdp2raw()) {
            throw new InvalidException("udpHop and udp2raw are mutually exclusive");
        }
        if (!next.isStandardSocks5()) {
            if (profile.isUdp2raw()) {
                SocksRpcCapabilities caps = next.getCachedCapabilities();
                boolean hasManagedCarrier = caps != null && caps.has(SocksRpcCapabilities.EXTERNAL_RAW_CARRIER);
                if ((next.getUdpClient() == null && !hasManagedCarrier)
                        || (!profile.isAdaptiveTcp() && tcp) || (!profile.isDailyUdp() && !tcp)) {
                    throw new InvalidException("udp2raw carrier requires an explicit external UDP mapping or server EXTERNAL_RAW_CARRIER capability and an enhanced profile");
                }
            }
            if (next.getUdpClient() != null && (!profile.isAdaptiveTcp() && tcp || !profile.isDailyUdp() && !tcp || profile.isUdpHop())) {
                throw new InvalidException("Fixed UDP mapping requires an enhanced no-hop profile");
            }
            return next instanceof BoundRoute ? ((BoundRoute) next).bind(profile, tcp) : profile;
        }
        if (profile.isAdaptiveTcp() || profile.isDailyUdp() || profile.isUdpHop() || profile.isUdp2raw()
                || profile.getTransportFlags().has(TransportFlags.RSS_PSK_AES)) {
            throw new InvalidException("Standard SOCKS5 cannot carry protected or enhanced RSS traffic");
        }
        return standard;
    }

    static RandomList<UpstreamSupport> resolveUserSocksServers(RandomList<UpstreamSupport> defaultServers,
                                                               Map<String, RandomList<UpstreamSupport>> userServers,
                                                               TrafficUser user) {
        if (userServers == null || userServers.isEmpty() || user == null || user.isAnonymous()) {
            return defaultServers;
        }
        RandomList<UpstreamSupport> servers = userServers.get(user.getUsername());
        return servers == null ? defaultServers : servers;
    }

    static Map<String, RandomList<UpstreamSupport>> buildUserSocksServers(List<ShadowUser> shadowUsers,
                                                                          Map<String, UpstreamSupport> supportByServerId) {
        if (CollectionUtils.isEmpty(shadowUsers) || supportByServerId == null || supportByServerId.isEmpty()) {
            return Collections.emptyMap();
        }
        LinkedHashMap<String, RandomList<UpstreamSupport>> userServers = new LinkedHashMap<>();
        for (ShadowUser user : shadowUsers) {
            if (user == null || CollectionUtils.isEmpty(user.getSocksServers())) {
                continue;
            }
            RandomList<UpstreamSupport> servers = new RandomList<>();
            for (String serverId : user.getSocksServers()) {
                UpstreamSupport support = supportByServerId.get(serverId);
                if (support != null) {
                    servers.add(support, support.getConfiguredWeight());
                }
            }
            if (!servers.isEmpty()) {
                userServers.put(user.getUsername(), servers);
            }
        }
        return userServers.isEmpty() ? Collections.<String, RandomList<UpstreamSupport>>emptyMap()
                : Collections.unmodifiableMap(userServers);
    }

    static UpstreamSupport nextUpstream(RandomList<UpstreamSupport> socksServers, InetAddress srcHost,
                                        InetSocketAddress dstEp, boolean allowSourceSteering, int steeringTtl,
                                        UpstreamSupport.Capability capability, boolean preferAdaptiveUdp) {
        try {
            UpstreamSupport next = allowSourceSteering && srcHost != null && useSourceSteering(steeringTtl, dstEp)
                    ? socksServers.next(srcHost, steeringTtl, true)
                    : socksServers.next();
            if (isPreferredUpstream(next, capability, preferAdaptiveUdp)) {
                return next;
            }
            UpstreamSupport healthy = nextHealthyUpstreamForCapability(socksServers, capability, preferAdaptiveUdp);
            if (healthy != null) {
                return healthy;
            }
            if (preferAdaptiveUdp) {
                // Adaptive UDP degradation falls back to healthy TCP without taking TCP offline.
                UpstreamSupport tcpFallback = nextHealthyUpstreamForCapability(socksServers, capability, false);
                if (tcpFallback != null) {
                    return tcpFallback;
                }
            }
            throw new NoSuchElementException();
        } catch (NoSuchElementException e) {
            UpstreamSupport next = tryNextFailOpen(socksServers, srcHost);
            if (next != null) {
                return next;
            }
            throw new InvalidException("No available socks upstream for {}", srcHost);
        } catch (IllegalArgumentException e) {
            UpstreamSupport next = tryNextFailOpen(socksServers, srcHost);
            if (next != null) {
                return next;
            }
            throw new InvalidException("No weighted socks upstream for {}", srcHost);
        }
    }

    private static boolean isPreferredUpstream(UpstreamSupport support, UpstreamSupport.Capability capability,
                                               boolean preferAdaptiveUdp) {
        if (support == null || !support.isCapabilityHealthy(capability)) {
            return false;
        }
        return !preferAdaptiveUdp || support.isCapabilityHealthy(UpstreamSupport.Capability.ADAPTIVE_UDP);
    }

    static UpstreamSupport nextHealthyUpstreamForCapability(RandomList<UpstreamSupport> socksServers,
                                                            UpstreamSupport.Capability capability, boolean preferAdaptiveUdp) {
        if (socksServers == null || socksServers.isEmpty()) {
            return null;
        }
        List<UpstreamSupport> snapshot = socksServers.readOnlySnapshot();
        int totalWeight = 0;
        for (UpstreamSupport candidate : snapshot) {
            if (isPreferredUpstream(candidate, capability, preferAdaptiveUdp)) {
                int w = runtimeWeight(socksServers, candidate);
                if (w > 0) {
                    totalWeight += w;
                }
            }
        }
        if (totalWeight <= 0) {
            return null;
        }
        int pick = ThreadLocalRandom.current().nextInt(totalWeight);
        for (UpstreamSupport candidate : snapshot) {
            if (!isPreferredUpstream(candidate, capability, preferAdaptiveUdp)) {
                continue;
            }
            int w = runtimeWeight(socksServers, candidate);
            if (w <= 0) {
                continue;
            }
            pick -= w;
            if (pick < 0) {
                return candidate;
            }
        }
        return null;
    }

    static UpstreamSupport nextHealthyRpcUpstream(RandomList<UpstreamSupport> socksServers) {
        if (socksServers == null || socksServers.isEmpty()) {
            return null;
        }
        int size = socksServers.size();
        for (int i = 0; i < size; i++) {
            UpstreamSupport next = socksServers.next();
            if (next.getFacade() != null && next.isCapabilityHealthy(UpstreamSupport.Capability.RPC)) {
                return next;
            }
        }
        UpstreamSupport fallback = null;
        for (UpstreamSupport candidate : socksServers.readOnlySnapshot()) {
            if (candidate == null || candidate.getFacade() == null) {
                continue;
            }
            if (candidate.isCapabilityHealthy(UpstreamSupport.Capability.RPC)) {
                return candidate;
            }
            if (fallback == null && candidate.isHealthy()) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    static UpstreamSupport tryNextFailOpen(RandomList<UpstreamSupport> socksServers, InetAddress srcHost) {
        if (!failOpenWhenAllDown()) {
            return null;
        }
        UpstreamSupport next = nextConfiguredUpstream(socksServers);
        if (next == null) {
            return null;
        }
        DiagnosticMetrics.record("rss.upstream.fail_open.count", 1D, "endpoint=" + next.getEndpoint().getEndpoint());
        log.warn("rss upstream fail-open src {} -> {} healthFailures={}",
                srcHost, next.getEndpoint().getEndpoint(), next.getHealthFailureCount());
        return next;
    }

    static boolean failOpenWhenAllDown() {
        RssClientConf conf = RssClient.rssConf;
        return conf == null || conf.upstreamFailOpenWhenAllDown;
    }

    static UpstreamSupport nextConfiguredUpstream(RandomList<UpstreamSupport> socksServers) {
        if (socksServers == null) {
            return null;
        }
        List<UpstreamSupport> snapshot = socksServers.readOnlySnapshot();
        int totalWeight = 0;
        for (UpstreamSupport support : snapshot) {
            if (support != null && support.getConfiguredWeight() > 0) {
                totalWeight += support.getConfiguredWeight();
            }
        }
        if (totalWeight <= 0) {
            return null;
        }
        int value = ThreadLocalRandom.current().nextInt(totalWeight);
        for (UpstreamSupport support : snapshot) {
            if (support == null || support.getConfiguredWeight() <= 0) {
                continue;
            }
            value -= support.getConfiguredWeight();
            if (value < 0) {
                return support;
            }
        }
        return null;
    }

    static boolean useSourceSteering(int steeringTtl, InetSocketAddress dstEp) {
        return steeringTtl > 0 && (dstEp == null || !isCommonStatelessPort(dstEp.getPort()));
    }

    static boolean isCommonStatelessPort(int port) {
        switch (port) {
            case 53: // DNS
            case 80: // HTTP
            case 123: // NTP
            case 443: // HTTPS / HTTP3 / QUIC
            case 853: // DNS over TLS
            case 3478: // STUN / TURN
            case 5349: // STUNS / TURNS
            case 8000:
            case 8008:
            case 8080:
            case 8081:
            case 8088:
            case 8443:
            case 8888:
            case 19302: // Google STUN
                return true;
            default:
                return false;
        }
    }

    static int weightOf(AuthenticEndpoint endpoint) {
        if (endpoint == null) {
            return 0;
        }
        return Reflects.convertQuietly(endpoint.getParameters().get("w"), int.class, 0);
    }

    static int weightOf(RssClientConf.SocksServer socksServer) {
        if (socksServer == null) {
            return 0;
        }
        Integer weight = socksServer.getWeight();
        return weight != null ? Math.max(0, weight) : 0;
    }

    static int healthFailureThreshold() {
        RssClientConf conf = RssClient.rssConf;
        return conf == null ? DEFAULT_HEALTH_FAILURE_THRESHOLD
                : Math.max(1, conf.upstreamHealthFailureThreshold);
    }

    static long healthCheckPeriodMillis(RssClientConf conf) {
        int seconds = conf == null ? DEFAULT_HEALTH_CHECK_SECONDS
                : Math.max(1, conf.upstreamHealthCheckSeconds);
        return seconds * 1000L;
    }

    static <T> void setWeightIfPresent(RandomList<T> list, T element, int weight) {
        if (list == null || element == null || !list.contains(element)) {
            return;
        }
        try {
            if (list.getWeight(element) != weight) {
                list.setWeight(element, weight);
            }
        } catch (NoSuchElementException ignored) {
        }
    }

    static void addDnsInterceptorWeight(RandomList<DnsResolveInterceptor> dnsInterceptors,
                                        SocksRpcContract facade, int weight) {
        if (dnsInterceptors == null || facade == null || weight <= 0) {
            return;
        }
        int nextWeight = weight;
        if (dnsInterceptors.contains(facade)) {
            nextWeight += dnsInterceptors.getWeight(facade);
        }
        dnsInterceptors.add(facade, nextWeight);
    }

    static int resolveRpcPort(RssClientConf conf, InetSocketAddress socksServerEp) {
        return conf != null && conf.rpcPort > 0 ? conf.rpcPort : socksServerEp.getPort() + 1;
    }

    static int resolveRpcRequestTimeoutMillis(RssClientConf conf) {
        int configured = conf.rpcRequestTimeoutMillis;
        if (configured > 0) {
            return configured;
        }
        int connectTimeoutMillis = Math.max(1000, conf.connectTimeoutSeconds * 1000);
        return Math.min(connectTimeoutMillis, 3000);
    }

    static AuthenticEndpoint rewriteEndpoint(AuthenticEndpoint source, AuthenticEndpoint endpointOverride) {
        if (source == null || endpointOverride == null) {
            return endpointOverride;
        }
        String username = Strings.isEmpty(endpointOverride.getUsername()) ? source.getUsername() : endpointOverride.getUsername();
        String password = Strings.isEmpty(endpointOverride.getPassword()) ? source.getPassword() : endpointOverride.getPassword();
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.putAll(source.getParameters());
        parameters.putAll(endpointOverride.getParameters());
        return new AuthenticEndpoint(endpointOverride.getEndpoint(), username, password, parameters);
    }

    private static int runtimeWeight(RandomList<UpstreamSupport> servers, UpstreamSupport candidate) {
        try {
            return Math.max(0, servers.getWeight(candidate));
        } catch (NoSuchElementException ignored) {
            return 0;
        }
    }

    private static void closeUpstreamEndpoint(UpstreamSupport support) {
        if (support == null) {
            return;
        }
        support.markClosed();
        Socks5UpstreamPoolManager.INSTANCE.closeEndpoint(support.getEndpoint());
    }

    /**
     * Explicit control-plane bootstrap resolver used only for resolving upstream proxy hostnames.
     * Bypasses {@link Sockets#injectedNameServers()} so startup/hot-reload never recurses into RSS built-in DNS.
     * Never used as a fallback for user PROXY DNS queries.
     */
    static InetSocketAddress bootstrapResolve(InetSocketAddress addr, int timeoutSeconds) throws Exception {
        if (addr == null || !addr.isUnresolved()) {
            return addr;
        }
        String host = addr.getHostString().trim();
        if (Sockets.isValidIp(host)) {
            return new InetSocketAddress(Sockets.parseIpAddress(host), addr.getPort());
        }
        List<InetSocketAddress> bootstrapServers = RssDnsInterceptor.directResolversExcludingSelf(RssClient.rssConf);
        DnsClient bootstrapClient = bootstrapServers.isEmpty()
                ? new DnsClient(Collections.<InetSocketAddress>emptyList(), true)
                : new DnsClient(bootstrapServers, false);
        try {
            InetAddress ip = bootstrapClient.resolveAsync(host)
                    .get(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
            if (ip == null) {
                throw new java.net.UnknownHostException(host);
            }
            return new InetSocketAddress(ip, addr.getPort());
        } finally {
            tryClose(bootstrapClient);
        }
    }

    /** Pin the resolved transport peer for TCP, RPC and both UDP directions in this generation. */
    private static AuthenticEndpoint resolveCarrierEndpoint(AuthenticEndpoint endpoint, RssClientConf conf) throws Exception {
        InetSocketAddress addr = endpoint.requireEndpoint();
        if (addr.isUnresolved()) {
            addr = bootstrapResolve(addr, conf == null ? 5 : conf.connectTimeoutSeconds);
        }
        InetAddress ip = InetAddress.getByAddress(addr.getAddress().getAddress());
        return new AuthenticEndpoint(new InetSocketAddress(ip, addr.getPort()), endpoint.getUsername(),
                endpoint.getPassword(), endpoint.getParameters());
    }

    private static InetSocketAddress resolvePinnedEndpoint(InetSocketAddress addr, RssClientConf conf) throws Exception {
        if (addr == null) {
            return null;
        }
        InetSocketAddress resolved = addr.isUnresolved()
                ? bootstrapResolve(addr, conf == null ? 5 : conf.connectTimeoutSeconds)
                : addr;
        InetAddress ip = InetAddress.getByAddress(resolved.getAddress().getAddress());
        return new InetSocketAddress(ip, resolved.getPort());
    }

    static final class RpcFacadeKey {
        final InetSocketAddress rpcEndpoint;
        final RssClientConf.UpstreamType type;
        final InetSocketAddress rpcUdpEndpoint;
        final InetSocketAddress outerEndpoint;
        final String outerUser;
        final String outerPassword;
        final String peerUsername;
        final EgressConfig effectiveEgress;
        final String rpcAuthSecret;
        final boolean wowPublisherEnabled;
        final long configGeneration;

        RpcFacadeKey(InetSocketAddress rpcEndpoint, RssClientConf.UpstreamType type, InetSocketAddress rpcUdpEndpoint,
                     AuthenticEndpoint outer, String peerUsername, EgressConfig effectiveEgress,
                     String rpcAuthSecret, boolean wowPublisherEnabled, long configGeneration) {
            this.rpcEndpoint = rpcEndpoint;
            this.type = type;
            this.rpcUdpEndpoint = rpcUdpEndpoint;
            this.outerEndpoint = outer == null ? null : outer.getInetEndpoint();
            this.outerUser = outer == null ? null : outer.getUsername();
            this.outerPassword = outer == null ? null : outer.getPassword();
            this.peerUsername = peerUsername;
            this.effectiveEgress = effectiveEgress;
            this.rpcAuthSecret = rpcAuthSecret;
            this.wowPublisherEnabled = wowPublisherEnabled;
            this.configGeneration = configGeneration;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RpcFacadeKey)) return false;
            RpcFacadeKey that = (RpcFacadeKey) o;
            return wowPublisherEnabled == that.wowPublisherEnabled
                    && configGeneration == that.configGeneration
                    && java.util.Objects.equals(rpcEndpoint, that.rpcEndpoint)
                    && type == that.type
                    && java.util.Objects.equals(rpcUdpEndpoint, that.rpcUdpEndpoint)
                    && java.util.Objects.equals(outerEndpoint, that.outerEndpoint)
                    && java.util.Objects.equals(outerUser, that.outerUser)
                    && java.util.Objects.equals(outerPassword, that.outerPassword)
                    && java.util.Objects.equals(peerUsername, that.peerUsername)
                    && java.util.Objects.equals(effectiveEgress, that.effectiveEgress)
                    && java.util.Objects.equals(rpcAuthSecret, that.rpcAuthSecret);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(rpcEndpoint, type, rpcUdpEndpoint, outerEndpoint, outerUser,
                    outerPassword, peerUsername, effectiveEgress, rpcAuthSecret, wowPublisherEnabled, configGeneration);
        }
    }

    private static SocksRpcContract getOrCreateRpcFacade(RssClientConf conf, RssClientConf.SocksServer spec,
                                                         AuthenticEndpoint peer, InetSocketAddress rpcEndpoint,
                                                         InetSocketAddress rpcUdpEndpoint, AuthenticEndpoint outer,
                                                         EgressConfig routeEgress, long configGeneration,
                                                         MultiplexSessionPool rpcParentSessionPool,
                                                         Map<RpcFacadeKey, SocksRpcContract> facadeByRpcKey,
                                                         List<SocksRpcContract> createdFacades) {
        String explicitSecret = spec.rpcAuthSecret != null ? spec.rpcAuthSecret : conf.rpcAuthSecret;
        String rpcAuthSecret = RssSupport.resolveRpcAuthSecret(explicitSecret, peer.getUsername(), peer.getPassword());
        EgressConfig effectiveEgress = routeEgress != null ? routeEgress.copy() : EgressConfig.none();
        boolean wowPublisherEnabled = outer == null
                && conf.wowEndpointClientId != null && !conf.wowEndpointClientId.isEmpty()
                && conf.wowEndpointWriterKey != null && conf.wowEndpointWriterKey.length() >= 32;
        RpcFacadeKey rpcKey = new RpcFacadeKey(rpcEndpoint, spec.type, rpcUdpEndpoint, outer,
                peer.getUsername(), effectiveEgress, rpcAuthSecret, wowPublisherEnabled, configGeneration);
        SocksRpcContract facade = facadeByRpcKey.get(rpcKey);
        if (facade != null) {
            return facade;
        }

        String stableClientPeerId = RssSupport.validateRpcClientPeerId(
                (peer.getUsername() != null && !peer.getUsername().trim().isEmpty()
                        ? peer.getUsername().trim() : "rss-client") + ":" + UUID.randomUUID());
        boolean udpClientRoute = spec.type == RssClientConf.UpstreamType.UDPCLIENT;
        TransportConfig pooledTc = RssSupport.buildRssRpcClientTransport(
                rpcEndpoint, rpcUdpEndpoint, udpClientRoute, outer, rpcAuthSecret, effectiveEgress,
                stableClientPeerId, "pooled", spec.id, configGeneration, rpcParentSessionPool);
        RpcClientConfig<SocksRpcContract> rpcConf = RpcClientConfig.poolMode(
                pooledTc, conf.rpcMinSize, conf.rpcMaxSize);
        rpcConf.setRequestTimeoutMillis(resolveRpcRequestTimeoutMillis(conf));
        rpcConf.setSensitiveMethods(RssSupport.RSS_RPC_SENSITIVE_METHODS);
        SocksRpcContract delegate = Remoting.createFacade(SocksRpcContract.class, rpcConf);

        TransportConfig eventTc = RssSupport.buildRssRpcClientTransport(
                rpcEndpoint, rpcUdpEndpoint, udpClientRoute, outer, rpcAuthSecret, effectiveEgress,
                stableClientPeerId, "event", spec.id, configGeneration, rpcParentSessionPool);
        RpcClientConfig<SocksRpcContract> eventRpcConf = RpcClientConfig.statefulMode(
                eventTc, SocksRpcContract.RPC_EVENT_VERSION);
        eventRpcConf.setRequestTimeoutMillis(resolveRpcRequestTimeoutMillis(conf));
        eventRpcConf.setSensitiveMethods(RssSupport.RSS_RPC_SENSITIVE_METHODS);
        WowEndpointPublisher wowPublisher = outer == null ? WowEndpointPublisher.configure(conf, eventRpcConf) : null;
        SocksRpcContract eventDelegate = Remoting.createFacade(SocksRpcContract.class, eventRpcConf);
        facade = new ForwardingSocksRpcContract(delegate, eventDelegate);
        ((ForwardingSocksRpcContract) facade).wowPublisher = wowPublisher;
        facadeByRpcKey.put(rpcKey, facade);
        createdFacades.add(facade);
        return facade;
    }

    private static boolean detectRestrictedUpstreams(RandomList<UpstreamSupport> servers) {
        if (servers == null) {
            return false;
        }
        for (UpstreamSupport support : servers.readOnlySnapshot()) {
            if (support != null && (support.isStandardSocks5() || support.getUdpClient() != null)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, RandomList<UpstreamSupport>> copyUserSocksServers(Map<String, RandomList<UpstreamSupport>> userSocksServers) {
        if (userSocksServers == null || userSocksServers.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<String, RandomList<UpstreamSupport>>(userSocksServers));
    }

    private static List<RssClientConf.SocksServer> copyConfiguredSocksServers(List<RssClientConf.SocksServer> servers) {
        if (servers == null || servers.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<RssClientConf.SocksServer>(servers));
    }

    static final class BoundRoute extends UpstreamSupport {
        private final AuthenticEndpoint proxy;
        private final RssClientConf.Egress egressSpec;
        private final Map<SocksConfig, SocksConfig> configs = new IdentityHashMap<>();

        BoundRoute(AuthenticEndpoint peer, SocksRpcContract facade, AuthenticEndpoint proxy, RssClientConf.Egress egressSpec) {
            super(peer, facade);
            this.proxy = proxy;
            this.egressSpec = egressSpec;
        }

        SocksConfig bind(SocksConfig base, boolean tcp) {
            EgressConfig mergedEgress = tcp && egressSpec != null
                    ? egressSpec.toClientEgressConfig(base.effectiveClientEgressConfig())
                    : null;
            if (proxy == null && (mergedEgress == null || mergedEgress.equals(base.effectiveClientEgressConfig()))) {
                return base;
            }
            synchronized (this) {
                SocksConfig config = configs.get(base);
                if (config == null) {
                    config = Sys.deepClone(base);
                    if (mergedEgress != null) {
                        config.setEgressConfig(mergedEgress);
                    }
                    if (proxy != null) {
                        config.setSocksCarrierProxy(proxy);
                        config.setUdpLeasePoolEnabled(false);
                        config.setUdpRelayControlMode(UdpRelayControlMode.RSS_RPC);
                        config.setUdpRelayControlFallbackToSocks5(false);
                        int overhead = UdpManager.socks5HeaderTemplate(getEndpoint().requireEndpoint()).length();
                        int mtu = config.resolveDailyUdpMtu();
                        config.setSocksCarrierOuterMtu(mtu);
                        if (mtu != 0 && mtu - overhead < 256) {
                            throw new IllegalArgumentException("Path MTU too small for SOCKS5 UDP");
                        }
                        // Even an unset application limit is bounded by the largest outer UDP payload.
                        config.setDailyUdpMtu((mtu > 0 ? mtu : 65507) - overhead);
                    }
                    configs.put(base, config);
                }
                return config;
            }
        }
    }

    static final class ForwardingSocksRpcContract implements SocksRpcContract, SocksRpcCapabilitiesCache.ControlReadiness {
        private static final long RPC_UNAVAILABLE_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(30);
        final SocksRpcContract delegate;
        final SocksRpcContract eventDelegate;
        final SocksRpcCapabilitiesCache capabilitiesCache = new SocksRpcCapabilitiesCache();
        volatile long rpcUnavailableUntilNanos;
        WowEndpointPublisher wowPublisher;

        ForwardingSocksRpcContract(SocksRpcContract delegate) {
            this(delegate, null);
        }

        ForwardingSocksRpcContract(SocksRpcContract delegate, SocksRpcContract eventDelegate) {
            this.delegate = delegate;
            this.eventDelegate = eventDelegate;
            if (eventDelegate != null) {
                eventDelegate.<RemotingEventArgs<FakeEndpointRecovery>>attachEvent(
                        SocksRpcContract.EVENT_FAKE_ENDPOINT_RECOVERY, (s, e) -> {
                            FakeEndpointRecovery recovery = e.getValue();
                            if (recovery == null) {
                                return;
                            }
                            // server 主动询问说明其映射已丢失或尚未注册，失效本地 ACK，后续请求重新上报。
                            SocksTcpUpstream.invalidateFakeEndpointRegistration(recovery.getFakeHost());
                            recovery.setRealEndpoint(SocksTcpUpstream.cachedFakeEndpoint(recovery.getFakeHost()));
                            e.setValue(recovery);
                        }, false);
            }
        }

        @Override
        public boolean fakeEndpoint(String fakeHost, String realEndpoint, String token) {
            return delegate.fakeEndpoint(fakeHost, realEndpoint, token);
        }

        @Override
        public List<InetAddress> resolveHost(InetAddress srcIp, String host) {
            RouteAction action = RssClient.matchRoute(null, host);
            RssClientConf conf = RssClient.rssConf;
            if (conf != null && conf.hasRouteFlag()) {
                log.debug("route dns {}+{} {} <- defaultRoute", srcIp, host, action);
            }
            if (action == RouteAction.BLOCK) {
                return Collections.emptyList();
            }
            List<InetAddress> result = action == RouteAction.PROXY
                    ? delegate.resolveHost(srcIp, host)
                    : DnsClient.directClient().resolveAll(host);
            // RSS Client 禁止把未命中的域名透传给本地系统 DNS；空结果由 DNS Server 转 NXDOMAIN。
            return result == null ? Collections.<InetAddress>emptyList() : result;
        }

        @Override
        public byte[] queryDnsRecord(String domain, int type, boolean tcp, String token) {
            return delegate.queryDnsRecord(domain, type, tcp, token);
        }

        @Override
        public void addWhiteList(InetAddress endpoint, String token) {
            try {
                delegate.addWhiteList(endpoint, token);
                markRpcAvailable();
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public boolean resetUdpRelay(int relayPort, String token) {
            return delegate.resetUdpRelay(relayPort, token);
        }

        @Override
        public boolean claimUdpRelay(int relayPort, InetSocketAddress clientAddr, String token) {
            return delegate.claimUdpRelay(relayPort, clientAddr, token);
        }

        @Override
        public SocksRpcCapabilities capabilities(String token) {
            return capabilitiesCache.get(token, () -> {
                try {
                    SocksRpcCapabilities caps = delegate.capabilities(token);
                    markRpcAvailable();
                    return caps;
                } catch (Throwable e) {
                    markRpcUnavailable();
                    throw e;
                }
            });
        }

        @Override
        public boolean isRpcControlReady() {
            if (Remoting.isHealthy(delegate) || (eventDelegate != null && Remoting.isHealthy(eventDelegate))) {
                rpcUnavailableUntilNanos = 0L;
                return true;
            }
            long until = rpcUnavailableUntilNanos;
            return until == 0L || System.nanoTime() - until >= 0L;
        }

        private void markRpcAvailable() {
            rpcUnavailableUntilNanos = 0L;
        }

        private void markRpcUnavailable() {
            if (!Remoting.isHealthy(delegate) && (eventDelegate == null || !Remoting.isHealthy(eventDelegate))) {
                rpcUnavailableUntilNanos = System.nanoTime() + RPC_UNAVAILABLE_BACKOFF_NANOS;
            }
        }

        void invalidateCapabilities() {
            capabilitiesCache.invalidateAll();
            SocksRpcCapabilitiesCache.invalidateFacade(this);
        }

        @Override
        public org.rx.net.transport.core.wire.NativeProtocol.NativeGrant issueNativeGrant(String peerId, String token) {
            try {
                org.rx.net.transport.core.wire.NativeProtocol.NativeGrant grant = delegate.issueNativeGrant(peerId, token);
                markRpcAvailable();
                return grant;
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public org.rx.net.transport.core.carrier.CarrierLease acquireCarrierLease(String carrierType, String peerId, String token) {
            try {
                org.rx.net.transport.core.carrier.CarrierLease lease = delegate.acquireCarrierLease(carrierType, peerId, token);
                markRpcAvailable();
                return lease;
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public org.rx.net.transport.core.carrier.CarrierLease renewCarrierLease(String leaseId, String token) {
            try {
                org.rx.net.transport.core.carrier.CarrierLease lease = delegate.renewCarrierLease(leaseId, token);
                markRpcAvailable();
                return lease;
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public boolean releaseCarrierLease(String leaseId, String token) {
            try {
                boolean released = delegate.releaseCarrierLease(leaseId, token);
                markRpcAvailable();
                return released;
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public org.rx.net.transport.core.carrier.CarrierStatusSnapshot carrierStatus(String token) {
            return delegate.carrierStatus(token);
        }

        @Override
        public UdpRelayGroupOpenResult openUdpRelayGroup(UdpRelayGroupOpenRequest request, String token) {
            try {
                UdpRelayGroupOpenResult result = delegate.openUdpRelayGroup(request, token);
                markRpcAvailable();
                return result;
            } catch (Throwable e) {
                markRpcUnavailable();
                throw e;
            }
        }

        @Override
        public UdpRelayGroupUpdateResult addUdpRelays(String groupId, int count, String token) {
            return delegate.addUdpRelays(groupId, count, token);
        }

        @Override
        public boolean removeUdpRelay(String groupId, int relayPort, String token) {
            return delegate.removeUdpRelay(groupId, relayPort, token);
        }

        @Override
        public boolean heartbeatUdpRelayGroup(String groupId, String token) {
            return delegate.heartbeatUdpRelayGroup(groupId, token);
        }

        @Override
        public boolean closeUdpRelayGroup(String groupId, String token) {
            return delegate.closeUdpRelayGroup(groupId, token);
        }

        @Override
        public void close() {
            invalidateCapabilities();
            tryClose(wowPublisher);
            tryClose(delegate);
            tryClose(eventDelegate);
        }
    }
}
