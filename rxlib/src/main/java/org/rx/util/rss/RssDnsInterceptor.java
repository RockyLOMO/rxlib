package org.rx.util.rss;

import io.netty.handler.codec.dns.DefaultDnsQuery;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import lombok.extern.slf4j.Slf4j;
import org.rx.net.Sockets;
import org.rx.net.dns.DnsClient;
import org.rx.net.dns.DnsMessageUtil;
import org.rx.net.dns.DnsQueryUpstream;
import org.rx.net.dns.DnsRecordExchange;
import org.rx.net.dns.DnsServer;
import org.rx.net.dns.DoHMessageCodec;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.TrafficUser;
import org.rx.net.support.UpstreamSupport;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Resolves the active runtime generation per query so hot reloads take effect immediately without pinning old snapshots.
 * Unified onto {@link DnsServer}'s single DNS Core response cache, foreground single-flight coalescing,
 * stale-while-revalidate, negative-TTL cap, and 1000ms hot-L1 background refresh (Z4 / D1–D7).
 */
@Slf4j
final class RssDnsInterceptor extends DnsQueryUpstream {
    private static final int MAX_PROXY_UPSTREAM_ATTEMPTS = 3;
    private static final int MIN_TCP_RETRY_BUDGET_MILLIS = 100;
    private static final int MIN_LEGACY_EDNS_RETRY_BUDGET_MILLIS = 50;
    private static final int LEGACY_RESOLVE_HOST_FALLBACK_TTL_CAP_SECONDS = 300;

    /**
     * Context stored transiently on cached entries so the 1000ms hot-L1 background refresher can validate
     * runtime generation, user ACL, and route scope before querying and before writing back.
     */
    private static final class RefreshContext {
        final RssRuntime.RuntimeGeneration generation;
        final RouteAction action;
        final String user;
        final boolean shadowAuthenticated;
        final InetSocketAddress source;
        final InetSocketAddress destination;
        final boolean builtIn;
        final int reqFlags;
        final boolean dnssecOk;

        RefreshContext(RssRuntime.RuntimeGeneration generation, RouteAction action, String user,
                       boolean shadowAuthenticated, InetSocketAddress source, InetSocketAddress destination,
                       boolean builtIn, int reqFlags, boolean dnssecOk) {
            this.generation = generation;
            this.action = action;
            this.user = user;
            this.shadowAuthenticated = shadowAuthenticated;
            this.source = source;
            this.destination = destination;
            this.builtIn = builtIn;
            this.reqFlags = reqFlags;
            this.dnssecOk = dnssecOk;
        }
    }

    private final RssRuntime runtime;
    private final InetSocketAddress source;
    private final String user;
    private final boolean shadowAuthenticated;

    RssDnsInterceptor(InetSocketAddress destination, InetSocketAddress source, TrafficUser user, RssRuntime runtime) {
        super(destination);
        this.runtime = runtime;
        this.source = source;
        this.shadowAuthenticated = user instanceof ShadowUser;
        this.user = user == null ? "" : user.getUsername();
    }

    @Override
    protected byte[] answer(DefaultDnsQuery query, boolean tcp) throws Exception {
        return resolve(runtime, getDestination(), source, user, shadowAuthenticated, false, query, tcp);
    }

    /**
     * Entry point for the RSS Client's built-in {@link DnsServer}.
     * Uses the default (non-SS) ACL and default upstream scope without impersonating any ShadowUser.
     */
    static byte[] answerBuiltIn(RssRuntime runtime, InetAddress srcIp, DefaultDnsQuery query, boolean tcp) throws Exception {
        InetSocketAddress src = srcIp == null ? null : new InetSocketAddress(srcIp, 0);
        return resolve(runtime, null, src, "", false, true, query, tcp);
    }

    /**
     * Creates the unified {@link DnsServer.BackgroundWireRefresher} for an {@link RssRuntime} instance so the
     * single 1000ms periodic hot-L1 refresher validates generation + ACL + route BEFORE fetching and BEFORE caching.
     */
    static DnsServer.BackgroundWireRefresher newBackgroundRefresher(RssRuntime runtime) {
        return new DnsServer.BackgroundWireRefresher() {
            @Override
            public boolean isValid(Object refreshContext) {
                if (!(refreshContext instanceof RefreshContext) || runtime == null) {
                    return false;
                }
                RefreshContext ctx = (RefreshContext) refreshContext;
                RssRuntime.RuntimeGeneration cur = runtime.currentGeneration();
                if (cur == null || cur != ctx.generation || cur.upstreamManager == null) {
                    return false;
                }
                if (ctx.shadowAuthenticated && runtime.authenticator.getShadowStore().get(ctx.user) == null) {
                    return false;
                }
                return true;
            }

            @Override
            public byte[] refresh(String domain, int qType, int qClass, Object refreshContext) throws Exception {
                if (!isValid(refreshContext)) {
                    return null;
                }
                RefreshContext ctx = (RefreshContext) refreshContext;
                RssRuntime.RuntimeGeneration gen = ctx.generation;
                RssUpstreamManager manager = gen.upstreamManager;
                TrafficUser effectiveUser = null;
                UserRuleMatcher matcher;
                if (ctx.shadowAuthenticated) {
                    ShadowUser current = runtime.authenticator.getShadowStore().get(ctx.user);
                    if (current == null) {
                        return null;
                    }
                    effectiveUser = current;
                    matcher = current.getRouteMatcher() != null ? current.getRouteMatcher() : gen.conf.defaultRouteMatcher;
                } else {
                    matcher = gen.conf.defaultRouteMatcher;
                }
                RouteAction currentAction = matcher == null ? RouteAction.PROXY : matcher.match(domain, 53, ctx.source);
                if (ctx.builtIn && domain.endsWith(".lan") && currentAction != RouteAction.BLOCK) {
                    currentAction = RouteAction.DIRECT;
                }
                if (currentAction == RouteAction.BLOCK || currentAction != ctx.action) {
                    return null;
                }
                if (!manager.tryRetainDnsQuery()) {
                    return null;
                }
                DefaultDnsQuery synthetic = new DefaultDnsQuery(0);
                try {
                    synthetic.setRecursionDesired((ctx.reqFlags & 0x0100) != 0);
                    synthetic.setZ((ctx.reqFlags >>> 4) & 0x07);
                    DefaultDnsQuestion question = new DefaultDnsQuestion(domain, DnsRecordType.valueOf(qType), qClass);
                    synthetic.addRecord(DnsSection.QUESTION, question);
                    int ttl = 60 * gen.conf.dnsTtlMinutes;
                    boolean address = question.type().equals(DnsRecordType.A) || question.type().equals(DnsRecordType.AAAA);
                    if (ctx.action == RouteAction.DIRECT) {
                        return fetchDirectFresh(gen, gen.dnsServer, question, domain, qType, address, ttl, synthetic, false);
                    }
                    return fetchProxyFresh(gen, manager, ctx.destination, question, domain, qType, address, ttl,
                            effectiveUser, ctx.source, ctx.builtIn, synthetic, false, ctx.reqFlags, ctx.dnssecOk);
                } finally {
                    synthetic.release();
                    manager.releaseDnsQuery();
                }
            }
        };
    }

    private static byte[] resolve(RssRuntime runtime, InetSocketAddress destination, InetSocketAddress source,
                                  String user, boolean shadowAuthenticated, boolean builtIn,
                                  DefaultDnsQuery query, boolean tcp) throws Exception {
        RssRuntime.RuntimeGeneration gen = runtime == null ? null : runtime.currentGeneration();
        if (gen == null || gen.conf == null || gen.upstreamManager == null) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        DefaultDnsQuestion question = query.recordAt(DnsSection.QUESTION);
        if (question == null) {
            return error(query, DnsResponseCode.FORMERR);
        }
        String rawName = question.name() == null ? "" : question.name().toLowerCase(Locale.ROOT);
        String domain = rawName.endsWith(".") ? rawName.substring(0, rawName.length() - 1) : rawName;

        TrafficUser effectiveUser = null;
        UserRuleMatcher matcher;
        if (shadowAuthenticated) {
            ShadowUser current = runtime.authenticator.getShadowStore().get(user);
            if (current == null) {
                return error(query, DnsResponseCode.REFUSED);
            }
            effectiveUser = current;
            matcher = current.getRouteMatcher() != null ? current.getRouteMatcher() : gen.conf.defaultRouteMatcher;
        } else {
            matcher = gen.conf.defaultRouteMatcher;
        }

        // Authorization / ACL ALWAYS runs before hosts, cache, or local special cases.
        RouteAction action = matcher == null ? RouteAction.PROXY : matcher.match(domain, 53, source);
        if (action == RouteAction.BLOCK) {
            return error(query, DnsResponseCode.REFUSED);
        }
        if (question.dnsClass() != DnsRecord.CLASS_IN) {
            return error(query, DnsResponseCode.NOTIMP);
        }
        int qType = question.type().intValue();
        if (qType < 1 || (qType >= 249 && qType <= 255) || qType > 65535) {
            return error(query, DnsResponseCode.NOTIMP);
        }

        RssUpstreamManager manager = gen.upstreamManager;
        if (!manager.tryRetainDnsQuery()) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        try {
            DnsServer dns = gen.dnsServer;
            int ttl = 60 * gen.conf.dnsTtlMinutes;
            boolean address = question.type().equals(DnsRecordType.A) || question.type().equals(DnsRecordType.AAAA);
            if (builtIn && address && domain.endsWith(SocksRpcContract.FAKE_HOST_SUFFIX)) {
                return encode(DnsMessageUtil.newAddressResponse(query, true, question, Short.MAX_VALUE,
                        Collections.singletonList(Sockets.getLoopbackAddress())));
            }
            if (address && dns != null) {
                List<InetAddress> hosts = dns.getHosts(domain);
                if (!hosts.isEmpty()) {
                    return encode(DnsMessageUtil.newAddressResponse(query, true, question, ttl, hosts));
                }
            }
            if (builtIn && domain.endsWith(".lan")) {
                action = RouteAction.DIRECT;
            }
            int reqFlags = (query.isRecursionDesired() ? 0x0100 : 0) | ((query.z() & 0x07) << 4);
            boolean dnssecOk = DoHMessageCodec.extractEdnsDnssecOk(query);
            int flagsKey = reqFlags | (dnssecOk ? 0x10000 : 0);
            String dstScope = (!builtIn && destination != null && !isSelfOrWildcardEndpoint(destination, gen.conf))
                    ? destination.getHostString() + ":" + destination.getPort() : "";
            String cacheKey = unifiedCacheKey(action, user, source, dstScope, domain, qType, question.dnsClass(), flagsKey);
            RefreshContext refreshCtx = new RefreshContext(gen, action, user, shadowAuthenticated, source,
                    destination, builtIn, reqFlags, dnssecOk);

            final RouteAction finalAction = action;
            final TrafficUser finalUser = effectiveUser;
            DnsServer.WireFetcher fetcher = () -> {
                if (finalAction == RouteAction.DIRECT) {
                    return fetchDirectFresh(gen, dns, question, domain, qType, address, ttl, query, tcp);
                }
                return fetchProxyFresh(gen, manager, destination, question, domain, qType, address, ttl,
                        finalUser, source, builtIn, query, tcp, reqFlags, dnssecOk);
            };

            byte[] reply = dns != null
                    ? dns.resolveCachedWire(cacheKey, query, tcp, refreshCtx, fetcher)
                    : fetcher.fetch();
            return (reply == null || reply.length < 12) ? error(query, DnsResponseCode.SERVFAIL) : reply;
        } finally {
            manager.releaseDnsQuery();
        }
    }

    private static byte[] fetchDirectFresh(RssRuntime.RuntimeGeneration gen, DnsServer dns,
                                           DefaultDnsQuestion question, String domain, int qType, boolean address,
                                           int ttl, DefaultDnsQuery query, boolean tcp) throws Exception {
        List<InetSocketAddress> directServers = directResolversExcludingSelf(gen.conf);
        if (!directServers.isEmpty()) {
            try {
                byte[] reply = DnsRecordExchange.query(directServers, domain, qType, tcp);
                if (reply != null && reply.length >= 12 && reply.length <= 65535) {
                    return stampId(reply, query.id());
                }
            } catch (Exception ignored) {
                if (!address) {
                    return error(query, DnsResponseCode.SERVFAIL);
                }
            }
        }
        if (!address) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        if (dns == null) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        List<InetAddress> result = dns.resolveDirectAddresses(domain);
        if (result == null) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        if (result.isEmpty()) {
            return error(query, DnsResponseCode.NXDOMAIN);
        }
        return encode(DnsMessageUtil.newAddressResponse(query, true, question, ttl, result));
    }

    private static byte[] fetchProxyFresh(RssRuntime.RuntimeGeneration gen, RssUpstreamManager manager,
                                          InetSocketAddress destination, DefaultDnsQuestion question, String domain,
                                          int qType, boolean address, int ttl, TrafficUser effectiveUser,
                                          InetSocketAddress source, boolean builtIn, DefaultDnsQuery query, boolean tcp,
                                          int reqFlags, boolean dnssecOk) {
        List<UpstreamSupport> candidates = manager.selectDnsCandidates(effectiveUser, tcp, MAX_PROXY_UPSTREAM_ATTEMPTS);
        if (candidates.isEmpty()) {
            return error(query, DnsResponseCode.SERVFAIL);
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resolveDnsDeadlineMillis(gen.conf));
        SocksConfig standardConf = gen.standardConf != null ? gen.standardConf : RssClient.standardSocksConfig(gen.conf);
        byte[] lastServfail = null;

        for (UpstreamSupport peer : candidates) {
            if (deadlineNanos - System.nanoTime() <= 0L) {
                break;
            }
            if (peer.getFacade() != null) {
                byte[] reply = fetchViaRpc(peer, question, domain, qType, address, ttl, source, query, tcp);
                if (reply != null) {
                    return reply;
                }
            } else if (peer.isStandardSocks5()) {
                byte[] reply = fetchViaStandardSocks5(gen, manager, peer, standardConf, destination,
                        question, domain, qType, builtIn, query, tcp, reqFlags, dnssecOk, deadlineNanos);
                if (reply != null) {
                    int rcode = reply[3] & 0x0f;
                    if (rcode == DnsResponseCode.SERVFAIL.intValue()) {
                        lastServfail = reply;
                        continue;
                    }
                    return reply;
                }
            }
        }
        return lastServfail != null ? lastServfail : error(query, DnsResponseCode.SERVFAIL);
    }

    private static byte[] fetchViaRpc(UpstreamSupport peer, DefaultDnsQuestion question,
                                      String domain, int qType, boolean address, int ttl,
                                      InetSocketAddress source, DefaultDnsQuery query, boolean tcp) {
        SocksRpcContract rpc = peer.getFacade();
        if (rpc == null) {
            return null;
        }
        // D7: Prefer queryDnsRecord RPC for ALL record types (including A/AAAA) to get real wire TTL, CNAME, SOA, RCODE;
        // gracefully fall back to resolveHost with conservative TTL when peer/mock does not support queryDnsRecord.
        try {
            byte[] reply = rpc.queryDnsRecord(domain, qType, tcp, SocksRpcContract.rpcToken());
            if (reply != null && reply.length >= 12 && reply.length <= 65535) {
                peer.recordSuccess(UpstreamSupport.Capability.RPC);
                return stampId(reply, query.id());
            }
            if (!address) {
                peer.recordFailure(UpstreamSupport.Capability.RPC);
                return null;
            }
        } catch (UnsupportedOperationException legacyMock) {
            if (!address) {
                peer.recordFailure(UpstreamSupport.Capability.RPC);
                return null;
            }
        } catch (Exception e) {
            if (!address) {
                peer.recordFailure(UpstreamSupport.Capability.RPC);
                log.debug("RSS RPC DNS record query failed route={} domain={} type={}",
                        peer.getRouteId(), domain, qType, e);
                return null;
            }
        }

        // Legacy fallback for A/AAAA when peer/mock only implements resolveHost
        SocksRpcContract delegate = rpc instanceof RssUpstreamManager.ForwardingSocksRpcContract
                ? ((RssUpstreamManager.ForwardingSocksRpcContract) rpc).delegate : rpc;
        List<InetAddress> result;
        try {
            result = delegate.resolveHost(source == null ? null : source.getAddress(), domain);
        } catch (Exception e) {
            peer.recordFailure(UpstreamSupport.Capability.RPC);
            log.debug("RSS RPC DNS resolveHost failed route={} domain={}", peer.getRouteId(), domain, e);
            return null;
        }
        if (result == null) {
            peer.recordFailure(UpstreamSupport.Capability.RPC);
            return null;
        }
        peer.recordSuccess(UpstreamSupport.Capability.RPC);
        if (result.isEmpty()) {
            return error(query, DnsResponseCode.NXDOMAIN);
        }
        int conservativeTtl = Math.max(1, Math.min(ttl, LEGACY_RESOLVE_HOST_FALLBACK_TTL_CAP_SECONDS));
        try {
            return encode(DnsMessageUtil.newAddressResponse(query, true, question, conservativeTtl, result));
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] fetchViaStandardSocks5(RssRuntime.RuntimeGeneration gen, RssUpstreamManager manager,
                                                 UpstreamSupport peer, SocksConfig standardConf,
                                                 InetSocketAddress explicitDestination, DefaultDnsQuestion question,
                                                 String domain, int qType, boolean builtIn, DefaultDnsQuery query,
                                                 boolean tcp, int reqFlags, boolean dnssecOk, long deadlineNanos) {
        List<InetSocketAddress> resolvers = selectStandardSocks5Resolvers(gen.conf, explicitDestination, builtIn);
        if (resolvers.isEmpty()) {
            return null;
        }
        int qClass = question.dnsClass();
        byte[] lastServfail = null;

        for (InetSocketAddress resolver : resolvers) {
            if (deadlineNanos - System.nanoTime() <= 0L) {
                break;
            }
            byte[] reply = exchangeStandardSocks5SingleResolver(manager, peer, standardConf, resolver,
                    domain, qType, qClass, reqFlags, dnssecOk, tcp, deadlineNanos);
            if (reply == null) {
                continue;
            }
            int rcode = reply[3] & 0x0f;
            if (rcode == DnsResponseCode.SERVFAIL.intValue()) {
                lastServfail = stampId(reply, query.id());
                continue;
            }
            return stampId(reply, query.id());
        }
        return lastServfail;
    }

    private static byte[] exchangeStandardSocks5SingleResolver(RssUpstreamManager manager, UpstreamSupport peer,
                                                               SocksConfig standardConf, InetSocketAddress resolver,
                                                               String domain, int qType, int qClass,
                                                               int reqFlags, boolean dnssecOk, boolean tcp,
                                                               long deadlineNanos) {
        RssSocks5DnsTransport transport = manager.socks5Dns;
        long now = System.nanoTime();
        long totalRemainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - now);
        if (totalRemainMs <= 0L) {
            return null;
        }
        if (tcp || !peer.isCapabilityHealthy(UpstreamSupport.Capability.DNS_UDP)) {
            long tcpDeadline = now + TimeUnit.MILLISECONDS.toNanos(Math.min(totalRemainMs, 1800L));
            try {
                byte[] resp = transport.exchangeTcp(peer, standardConf, resolver, domain, qType, qClass,
                        reqFlags, DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE, dnssecOk, tcpDeadline);
                peer.recordSuccess(UpstreamSupport.Capability.DNS_TCP);
                return resp;
            } catch (Exception e) {
                peer.recordFailure(UpstreamSupport.Capability.DNS_TCP);
                log.debug("SOCKS5 TCP DNS failed route={} resolver={} domain={} type={}",
                        peer.getRouteId(), resolver, domain, qType, e);
                return null;
            }
        }

        long udpCapMs = Math.min(totalRemainMs, Math.max(800L, Math.min(1200L, totalRemainMs / 2L)));
        long udpDeadline = now + TimeUnit.MILLISECONDS.toNanos(udpCapMs);
        try {
            byte[] resp = transport.exchangeUdp(peer, standardConf, resolver, domain, qType, qClass,
                    reqFlags, DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE, dnssecOk,
                    DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE, udpDeadline);
            peer.recordSuccess(UpstreamSupport.Capability.DNS_UDP);

            int rcode = resp[3] & 0x0f;
            if (rcode == DnsResponseCode.FORMERR.intValue() || rcode == DnsResponseCode.NOTIMP.intValue()) {
                long remain = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remain > MIN_LEGACY_EDNS_RETRY_BUDGET_MILLIS) {
                    try {
                        resp = transport.exchangeUdp(peer, standardConf, resolver, domain, qType, qClass,
                                reqFlags, 0, false, 512, deadlineNanos);
                    } catch (Exception ignored) {
                    }
                }
            }
            if ((resp[2] & 0x02) != 0) {
                long remain = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remain > MIN_TCP_RETRY_BUDGET_MILLIS) {
                    try {
                        byte[] tcpResp = transport.exchangeTcp(peer, standardConf, resolver, domain, qType, qClass,
                                reqFlags, DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE, dnssecOk, deadlineNanos);
                        peer.recordSuccess(UpstreamSupport.Capability.DNS_TCP);
                        return tcpResp;
                    } catch (Exception tcpErr) {
                        peer.recordFailure(UpstreamSupport.Capability.DNS_TCP);
                        log.debug("SOCKS5 TCP upgrade after TC=1 failed route={} resolver={}",
                                peer.getRouteId(), resolver, tcpErr);
                    }
                }
            }
            return resp;
        } catch (Exception udpErr) {
            peer.recordFailure(UpstreamSupport.Capability.DNS_UDP);
            if (isProxyTcpUnreachable(udpErr)) {
                peer.recordFailure(UpstreamSupport.Capability.DNS_TCP);
                log.debug("SOCKS5 proxy TCP unreachable during UDP DNS route={} resolver={} domain={}, failing over",
                        peer.getRouteId(), resolver, domain, udpErr);
                return null;
            }
            log.debug("SOCKS5 UDP DNS failed route={} resolver={} domain={}, trying TCP fallback",
                    peer.getRouteId(), resolver, domain, udpErr);
            long remain = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remain <= MIN_TCP_RETRY_BUDGET_MILLIS) {
                return null;
            }
            long tcpFallbackDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(remain, 1500L));
            try {
                byte[] tcpResp = transport.exchangeTcp(peer, standardConf, resolver, domain, qType, qClass,
                        reqFlags, DnsRecordExchange.EDNS_UDP_PAYLOAD_SIZE, dnssecOk, tcpFallbackDeadline);
                peer.recordSuccess(UpstreamSupport.Capability.DNS_TCP);
                return tcpResp;
            } catch (Exception tcpErr) {
                peer.recordFailure(UpstreamSupport.Capability.DNS_TCP);
                log.debug("SOCKS5 TCP DNS fallback failed route={} resolver={} domain={}",
                        peer.getRouteId(), resolver, domain, tcpErr);
                return null;
            }
        }
    }

    private static boolean isProxyTcpUnreachable(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 8; depth++, cursor = cursor.getCause()) {
            if (cursor instanceof io.netty.handler.proxy.ProxyConnectException) {
                return false;
            }
            if (cursor instanceof java.net.ConnectException
                    || cursor instanceof java.net.NoRouteToHostException
                    || cursor instanceof java.net.UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    static List<InetSocketAddress> selectStandardSocks5Resolvers(RssClientConf conf, InetSocketAddress explicitDestination,
                                                                 boolean builtIn) {
        if (!builtIn && explicitDestination != null && !isSelfOrWildcardEndpoint(explicitDestination, conf)) {
            return Collections.singletonList(explicitDestination);
        }
        return remoteResolversExcludingSelf(conf);
    }

    static List<InetSocketAddress> remoteResolversExcludingSelf(RssClientConf conf) {
        return filterOutSelf(DnsClient.remoteNameServers(), conf);
    }

    static List<InetSocketAddress> directResolversExcludingSelf(RssClientConf conf) {
        return filterOutSelf(DnsRecordExchange.directResolvers(), conf);
    }

    private static List<InetSocketAddress> filterOutSelf(List<InetSocketAddress> servers, RssClientConf conf) {
        if (servers == null || servers.isEmpty()) {
            return Collections.emptyList();
        }
        List<InetSocketAddress> result = new ArrayList<>(servers.size());
        for (InetSocketAddress ep : servers) {
            if (ep != null && !isSelfOrWildcardEndpoint(ep, conf)) {
                result.add(ep);
            }
        }
        return result;
    }

    static boolean isSelfOrWildcardEndpoint(InetSocketAddress endpoint, RssClientConf conf) {
        if (endpoint == null || endpoint.getPort() <= 0) {
            return true;
        }
        InetAddress addr = endpoint.getAddress();
        if (addr != null && addr.isAnyLocalAddress()) {
            return true;
        }
        if (conf != null && endpoint.getPort() == conf.shadowDnsPort) {
            if (addr != null && addr.isLoopbackAddress()) {
                return true;
            }
            String host = endpoint.getHostString();
            if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host)) {
                return true;
            }
        }
        return false;
    }

    private static int resolveDnsDeadlineMillis(RssClientConf conf) {
        if (conf != null && conf.rpcRequestTimeoutMillis > 0) {
            return Math.max(1500, Math.min(8000, conf.rpcRequestTimeoutMillis));
        }
        return 3500;
    }

    private static byte[] stampId(byte[] reply, int id) {
        reply[0] = (byte) ((id >>> 8) & 0xff);
        reply[1] = (byte) (id & 0xff);
        return reply;
    }

    private static String unifiedCacheKey(RouteAction action, String user, InetSocketAddress source,
                                          String dstScope, String domain, int qType, int qClass, int flagsKey) {
        return "rss:" + action.ordinal() + "/" + user.length() + ":" + user + "/"
                + (source == null ? "" : source.getAddress())
                + "/" + dstScope + "/" + domain + "/" + qType + "/" + qClass + "/" + flagsKey;
    }
}
