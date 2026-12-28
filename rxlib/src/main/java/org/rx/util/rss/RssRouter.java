package org.rx.util.rss;

import lombok.extern.slf4j.Slf4j;
import org.rx.core.Sys;
import org.rx.exception.InvalidException;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksContext;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.TrafficUser;
import org.rx.net.socks.upstream.SocksTcpUpstream;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.util.function.TripleAction;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Unifies route decision evaluation, logging, BLOCK rejection, DIRECT fast-path, DNS 53 interception,
 * and upstream dispatch across SS TCP/UDP and RSS SOCKS TCP/UDP ingress callbacks.
 *
 * <p>Deliberately keeps independent SS and SOCKS verification so external loopback SOCKS callers
 * cannot forge or skip ACL checks, while avoiding per-connection allocation on the routing hot path.
 */
@Slf4j
final class RssRouter {
    private RssRouter() {
    }

    static RouteAction matchRoute(UserRuleMatcher matcher, RssClientConf conf,
                                  String host, int dstPort, InetSocketAddress srcEp) {
        return decide(matcher, conf, host, dstPort, srcEp).action;
    }

    static UserRuleMatcher.Decision decide(UserRuleMatcher matcher, RssClientConf conf,
                                           String host, int dstPort, InetSocketAddress srcEp) {
        UserRuleMatcher effective = matcher != null ? matcher : (conf == null ? null : conf.defaultRouteMatcher);
        return effective == null ? UserRuleMatcher.PROXY : effective.decide(host, null, dstPort, srcEp);
    }

    static RouteAction matchUserRoute(TrafficUser user, RssClientConf conf,
                                      String host, int dstPort, InetSocketAddress srcEp) {
        UserRuleMatcher matcher = user instanceof ShadowUser ? ((ShadowUser) user).getRouteMatcher() : null;
        return matchRoute(matcher, conf, host, dstPort, srcEp);
    }

    static void routeShadow(RssRuntime runtime, RssRuntime.ShadowServerRef ref, SocksConfig toInConf,
                            SocksContext e, boolean tcp) {
        InetSocketAddress dstEp = e.getFirstDestination();
        RssRuntime.RuntimeGeneration gen = runtime == null ? null : runtime.currentGeneration();
        RssClientConf currentConf = gen != null ? gen.conf : RssClient.rssConf;
        boolean routeLog = currentConf != null && currentConf.hasRouteFlag();
        long beginNanos = routeLog ? System.nanoTime() : 0L;
        UserRuleMatcher matcher = ref.routeMatcher;
        boolean userRoute = matcher != null;
        RouteAction action = matchRoute(matcher, currentConf, dstEp.getHostString(), dstEp.getPort(), e.getSource());
        if (action == RouteAction.BLOCK) {
            if (routeLog) {
                log.debug("SS {} route {} BLOCK <- {} {}",
                        tcp ? "TCP" : "UDP", dstEp, userRoute ? "user:route" : "defaultRoute",
                        Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
            }
            throw new InvalidException("rss route rule block user={} trans={} dst={}",
                    ref.username, tcp ? "SS-TCP" : "SS-UDP", dstEp);
        }
        // Preserve SS DIRECT fast-path for non-53 traffic; port 53 always passes to local RSS SOCKS for DNS AOP.
        if (action == RouteAction.DIRECT && dstEp.getPort() != SocksRpcContract.DNS_PORT) {
            if (routeLog) {
                log.debug("SS {} route {} DIRECT <- {} {}",
                        tcp ? "TCP" : "UDP", dstEp, userRoute ? "user:route" : "defaultRoute",
                        Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
            }
            e.setUpstream(new Upstream(dstEp));
            return;
        }
        if (action == RouteAction.PROXY && routeLog) {
            log.debug("SS {} route {} PROXY <- {} {}",
                    tcp ? "TCP" : "UDP", dstEp, userRoute ? "user:route" : "defaultRoute",
                    Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
        }
        if (currentConf != null && currentConf.hasDebugFlag()) {
            log.debug("SS {} route {} => {}[{}]",
                    tcp ? "TCP" : "UDP", e.getSource(), ref.localUpstream.getEndpoint(), dstEp);
        }
        e.setUpstream(tcp
                ? new SocksTcpUpstream(dstEp, toInConf, ref.localUpstream)
                : RssClient.createUdpRouteUpstream(dstEp, toInConf, ref.localUpstream));
    }

    static void routeSocks(SocksProxyServer server, SocksContext e, boolean tcp,
                           TripleAction<SocksProxyServer, SocksContext> firstRoute,
                           Supplier<RssRuntime.RuntimeGeneration> generationSupplier,
                           AtomicReference<RssTransportPolicy> outConfRef,
                           AtomicReference<SocksConfig> standardConfRef,
                           AtomicBoolean sourceSteeringEnabled) throws Throwable {
        if (e.getUpstream() != null) {
            return;
        }
        InetSocketAddress dstEp = e.getFirstDestination();
        RssRuntime.RuntimeGeneration gen = generationSupplier == null ? null : generationSupplier.get();
        RssClientConf currentConf = gen != null ? gen.conf : RssClient.rssConf;
        boolean routeLog = currentConf != null && currentConf.hasRouteFlag();
        long beginNanos = routeLog ? System.nanoTime() : 0L;
        TrafficUser user = e.getUser();
        UserRuleMatcher userMatcher = user instanceof ShadowUser ? ((ShadowUser) user).getRouteMatcher() : null;
        boolean userRoute = userMatcher != null;
        UserRuleMatcher.Decision decision = decide(userMatcher, currentConf, dstEp.getHostString(), dstEp.getPort(), e.getSource());
        RouteAction action = decision.action;
        if (action == RouteAction.BLOCK) {
            if (routeLog) {
                log.debug("route dst {} {} BLOCK <- {} {}",
                        tcp ? "TCP" : "UDP", dstEp.getHostString(), userRoute ? "user:route" : "defaultRoute",
                        Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
            }
            String username = user == null ? "anonymous" : user.getUsername();
            throw new InvalidException("rss route rule block user={} trans={} dst={}",
                    username, tcp ? "TCP" : "UDP", dstEp);
        }
        // Destination-level BLOCK runs before DNS 53 interception; then firstRoute installs RssDnsInterceptor for port 53.
        firstRoute.invoke(server, e);
        if (e.getUpstream() != null) {
            return;
        }
        if (action == RouteAction.DIRECT) {
            if (routeLog) {
                log.debug("route dst {} {} DIRECT <- {} {}",
                        tcp ? "TCP" : "UDP", dstEp.getHostString(), userRoute ? "user:route" : "defaultRoute",
                        Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
            }
            e.setUpstream(new Upstream(dstEp));
            return;
        }
        if (routeLog) {
            log.debug("route dst {} {} PROXY <- {} {}",
                    tcp ? "TCP" : "UDP", dstEp.getHostString(), userRoute ? "user:route" : "defaultRoute",
                    Sys.formatNanosElapsed(System.nanoTime() - beginNanos));
        }
        RssTransportPolicy profiles = gen != null ? gen.transportPolicy : outConfRef.get();
        SocksConfig standardConf = gen != null ? gen.standardConf : standardConfRef.get();
        RssUpstreamManager routes = gen != null ? gen.upstreamManager : null;
        SocksConfig profile = tcp ? profiles.tcp(user, dstEp.getPort()) : profiles.udp(user, dstEp.getPort());
        if (routes == null) {
            throw new InvalidException("No socks upstream snapshot available for {}", dstEp);
        }
        UpstreamSupport next = routes.selectCompatibleUpstreamForIds(currentConf, e, profile, tcp,
                sourceSteeringEnabled.get(), decision.upstreamIds);
        SocksConfig outboundConf = RssClient.outboundForRoute(profile, standardConf, next, tcp);
        e.setUpstream(tcp
                ? new SocksTcpUpstream(dstEp, outboundConf, next)
                : RssClient.createUdpRouteUpstream(dstEp, outboundConf, next));
    }
}
