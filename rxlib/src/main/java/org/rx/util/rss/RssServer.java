package org.rx.util.rss;

import java.util.Arrays;
import io.netty.handler.codec.http.HttpMethod;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Reflects;
import org.rx.core.RxConfig;
import org.rx.core.Sys;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.NetworkFlowControl;
import org.rx.net.NetworkTrafficConfig;
import org.rx.net.TransportFlags;
import org.rx.net.http.HttpClient;
import org.rx.net.http.HttpServer;
import org.rx.net.rpc.Remoting;
import org.rx.net.rpc.RpcServerConfig;
import org.rx.net.socks.Authenticator;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcContract;
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.TransportServer;
import org.rx.util.Lazy;

import java.util.Map;

import static org.rx.core.Extends.eq;

@Slf4j
public final class RssServer {
    private RssServer() {}

    public static void launch(Map<String, String> options, int port) {
        // The RSS client owns the long-lived answer cache. Coalesce concurrent egress lookups.
        RxConfig.NetConfig net = RxConfig.INSTANCE.getNet();
        net.getDns().setCacheResolverAnswers(false);
        net.setShareTcpAcceptLoop(true);
        if (net.getReactorThreadAmount() <= 0) {
            net.setReactorThreadAmount(1);
        }
        NetworkTrafficConfig limits = net.getGlobalTraffic();
        if (limits.getUdpProcessPendingBytes() == 0) {
            limits.setUdpProcessPendingBytes(4 * 1024 * 1024);
        }
        if (limits.getUdpProcessPendingPackets() == 0) {
            limits.setUdpProcessPendingPackets(4096);
        }
        NetworkFlowControl.refresh();
        if (options.containsKey("udp2rawPort")) {
            throw new IllegalArgumentException("Replace udp2rawPort with fixedUdpPort and configure paired RSS UDP mappings");
        }
        Integer rpcPort = Reflects.convertQuietly(options.get("rpcPort"), Integer.class);
        boolean debugFlag = "1".equals(options.get("debug"));
        AuthenticEndpoint shadowUser = Reflects.convertQuietly(options.get("shadowUser"), AuthenticEndpoint.class);
        if (shadowUser == null) {
            log.info("Invalid shadowUser arg");
            return;
        }
        if (rpcPort != null && (rpcPort <= 0 || rpcPort > 65535)) {
            log.info("Invalid rpcPort arg");
            return;
        }
        SocksUser ssUser = new SocksUser(shadowUser.getUsername());
        ssUser.setPassword(shadowUser.getPassword());

        SocksConfig outConf = new SocksConfig(port);
        configureOutboundConfig(outConf, debugFlag);
        outConf.setFixedUdpPort(Integer.parseInt(options.getOrDefault("fixedUdpPort", "0")));
        if (options.get("udpMtu") != null) {
            int mtu = Integer.parseInt(options.get("udpMtu").trim());
            if (!RssTransport.validUdpMtu(mtu)) {
                throw new IllegalArgumentException("udpMtu must be 0 or 256..65507");
            }
            outConf.setUdpMtu(mtu);
            outConf.setDailyUdpMtu(mtu);
        }
        int compressionLevel = Integer.parseInt(options.getOrDefault("tcpCompressionLevel", "3"));
        if (compressionLevel < 1 || compressionLevel > 9) throw new IllegalArgumentException("tcpCompressionLevel must be 1..9");
        outConf.setTcpCompressionLevel(compressionLevel);
        outConf.setAdaptiveTcp(!"0".equals(options.get("adaptiveTcp")));
        boolean udpHop = !"0".equals(options.get("udpHop")) && !"false".equalsIgnoreCase(options.get("udpHop"));
        outConf.setUdpHop(udpHop);
        outConf.setDailyPortRange(options.getOrDefault("udpHopPorts", SocksConfig.DEFAULT_UDP_HOP_PORT_RANGE));
        if ("1".equals(options.get("managedUdp2raw")) || "true".equalsIgnoreCase(options.get("managedUdp2raw"))) {
            org.rx.net.transport.core.carrier.ManagedUdp2rawConfig mc =
                    new org.rx.net.transport.core.carrier.ManagedUdp2rawConfig().setEnabled(true);
            if (options.get("udp2rawBin") != null) {
                mc.setBinaryPath(options.get("udp2rawBin"));
            }
            if (options.get("udp2rawListenHost") != null) {
                mc.setListenHost(options.get("udp2rawListenHost"));
            }
            if (options.get("udp2rawListenPort") != null) {
                mc.setListenPort(Integer.parseInt(options.get("udp2rawListenPort").trim()));
            }
            if (options.get("udp2rawRawMode") != null) {
                mc.setRawMode(options.get("udp2rawRawMode"));
            }
            if (options.get("udp2rawAuthMode") != null) {
                mc.setAuthMode(options.get("udp2rawAuthMode"));
            }
            if (options.get("udp2rawSecret") != null) {
                mc.setCarrierSecret(options.get("udp2rawSecret"));
            }
            outConf.setManagedUdp2raw(mc);
        }
        if (udpHop && (outConf.getDailyPortLast() - outConf.getDailyPortFirst() < 3 || outConf.getDailyPortFirst() == 0
                || (outConf.getDailyPortLast() - outConf.getDailyPortFirst()) % 2 == 0)) {
            throw new IllegalArgumentException("udpHopPorts requires at least two pairs of dedicated UDP ports");
        }
        if (!udpHop && (outConf.getDailyPortLast() - outConf.getDailyPortFirst() < 1 || outConf.getDailyPortFirst() == 0)) {
            throw new IllegalArgumentException("udpHopPorts requires at least two dedicated UDP ports");
        }
        outConf.setRequiredTcpCipherPorts(parsePorts(options.get("tcpCipherPorts"), RssTransport.cipherPorts()));
        outConf.setRequiredUdpCipherPorts(parsePorts(options.get("udpCipherPorts"), RssTransport.udpCipherPorts()));
        outConf.setEgressConfig(parseServerEgressConfig(options));
        outConf.setHandshakeMode(org.rx.net.HandshakeMode.parse(options.get("handshakeMode")));
        outConf.setSecurityMode(org.rx.net.SecurityMode.parse(options.get("securityMode")));
        if (options.get("maxBusinessInflateBytes") != null) {
            outConf.setMaxBusinessInflateBytes(Integer.parseInt(options.get("maxBusinessInflateBytes").trim()));
        }
        if (outConf.getRequiredTcpCipherPorts().length != 0) {
            if (outConf.effectiveSecurityMode() == org.rx.net.SecurityMode.NONE) {
                throw new IllegalArgumentException("RSS protected TCP ports cannot run with securityMode=none");
            }
            if (!org.rx.net.transport.core.TransportCoreCarrier.isRssTcpPskConfigured()) {
                throw new IllegalArgumentException("RSS protected TCP ports require RSS_TCP_AES_KEY");
            }
        }
        if (outConf.getRequiredUdpCipherPorts().length != 0 && !org.rx.net.rss.udp.RssDatagramHandler.hasCipherKey()) {
            throw new IllegalArgumentException("RSS protected UDP ports require RSS_UDP_AES_KEY");
        }
        Authenticator defAuth = new Authenticator() {
            @Override
            public SocksUser login(String u, String p) {
                return eq(u, ssUser.getUsername()) && eq(p, ssUser.getPassword()) ? ssUser : null;
            }

            @Override
            public String lookupSecret(String u) {
                return eq(u, ssUser.getUsername()) ? ssUser.getPassword() : null;
            }
        };
        int actualRpcPort = rpcPort == null ? port + 1 : rpcPort;
        validateRpcPort(actualRpcPort, outConf, RxConfig.INSTANCE.getNet().getHttp().getServerPort());
        SocksProxyServer outSvr = new SocksProxyServer(outConf, defAuth);
        TransportServer rpcServer = null;
        RssRpcApp app;
        try {
            attachOnDemandHopFirewall(outSvr);
            enforceServerDnsPolicy(outSvr);
            RpcServerConfig rpcConf = configureRssRpcServerConfig(
                    actualRpcPort, options.get("rpcAuthSecret"), ssUser.getUsername(), ssUser.getPassword(),
                    outConf.effectiveServerEgressConfig());
            WowEndpointRegistry wowEndpoints = WowEndpointRegistry.fromEnvironment();
            app = new RssRpcApp(outSvr, wowEndpoints);
            outSvr.setFakeEndpointResolver(app::recoverFakeEndpoint);
            rpcServer = Remoting.register(app, rpcConf);
            HttpServer httpServer = HttpServer.getDefault();
            registerHttpRoutes(httpServer, new Lazy<>(HttpClient::new));
            httpServer.requestAsync("/api/wow/endpoint", wowEndpoints);
        } catch (Throwable e) {
            if (rpcServer != null) {
                try {
                    rpcServer.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                outSvr.close();
            } catch (Throwable ignored) {
            }
            throw org.rx.exception.InvalidException.sneaky(e);
        }
        app.await();
    }

    public static void validateRpcPort(int actualRpcPort, SocksConfig outConf, int httpServerPort) {
        if (actualRpcPort < 1 || actualRpcPort > 65535) {
            throw new IllegalArgumentException("actualRpcPort must be in 1..65535: " + actualRpcPort);
        }
        if (outConf != null) {
            if (actualRpcPort == outConf.getListenPort()) {
                throw new IllegalArgumentException("actualRpcPort conflicts with server listenPort " + outConf.getListenPort());
            }
            if (outConf.getFixedUdpPort() > 0 && actualRpcPort == outConf.getFixedUdpPort()) {
                throw new IllegalArgumentException("actualRpcPort conflicts with fixedUdpPort " + outConf.getFixedUdpPort());
            }
            int first = outConf.getDailyPortFirst();
            int last = outConf.getDailyPortLast();
            if (first > 0 && last >= first && actualRpcPort >= first && actualRpcPort <= last) {
                throw new IllegalArgumentException("actualRpcPort " + actualRpcPort + " conflicts with udpHopPorts " + first + ".." + last);
            }
            org.rx.net.transport.core.carrier.ManagedUdp2rawConfig mc = outConf.getManagedUdp2raw();
            if (mc != null && mc.isEnabled() && mc.getListenPort() > 0 && actualRpcPort == mc.getListenPort()) {
                throw new IllegalArgumentException("actualRpcPort conflicts with managedUdp2raw listenPort " + mc.getListenPort());
            }
        }
        if (httpServerPort > 0 && actualRpcPort == httpServerPort) {
            throw new IllegalArgumentException("actualRpcPort conflicts with HTTP serverPort " + httpServerPort);
        }
    }

    public static RpcServerConfig configureRssRpcServerConfig(
            int rpcPort, String explicitRpcAuthSecret, String shadowUsername, String shadowPassword,
            org.rx.net.EgressConfig egressConfig) {
        org.rx.net.transport.core.TransportConfig tc = RssSupport.buildRssRpcServerTransport(
                rpcPort, explicitRpcAuthSecret, shadowUsername, shadowPassword, egressConfig);
        RpcServerConfig rpcConf = new RpcServerConfig(tc);
        rpcConf.setEventComputeVersion(RpcServerConfig.EVENT_LATEST_COMPUTE);
        rpcConf.getEventBroadcastVersions().add(SocksRpcContract.RPC_EVENT_VERSION);
        rpcConf.setSensitiveMethods(RssSupport.RSS_RPC_SENSITIVE_METHODS);
        return rpcConf;
    }

    /**
     * S04: Attaches on-demand 512-port hop firewall controller to {@link SocksProxyServer#getCarrierManager()}.
     * Never activates nft rules unconditionally at boot unless explicit static-hop compatibility is requested,
     * and failure NEVER disables {@code adaptiveTcp} or non-hop UDP carriers!
     */
    static void attachOnDemandHopFirewall(SocksProxyServer server) {
        if (server == null || server.getConfig() == null) {
            return;
        }
        SocksConfig config = server.getConfig();
        org.rx.net.transport.core.carrier.TransportCarrierManager cm = server.getCarrierManager();
        if (!config.isUdpHop() || cm == null || !System.getProperty("os.name", "").startsWith("Linux")) {
            return;
        }
        int first = config.getDailyPortFirst();
        int targetUdpPort = server.getAdaptivePort() != null && server.getAdaptivePort().port() > 0
                ? server.getAdaptivePort().port() : first;
        String selfPorts = config.isRedirectUdpHops() ? Integer.toString(targetUdpPort) : (first + "," + (first + 1));
        cm.setHopFirewallController((f, l, ownerTag) -> {
            RssUdpFirewall.Handle handle = RssUdpFirewall.startHandle(f, l, RssUdpFirewall.buildOwnerTag(ownerTag), selfPorts, targetUdpPort);
            if (handle == null) {
                throw new java.io.IOException("RSS UDP hop firewall did not report ready for " + f + "-" + l);
            }
            config.setRedirectUdpHops(true);
            return () -> {
                config.setRedirectUdpHops(false);
                handle.close();
            };
        });
        if (Boolean.getBoolean("app.rss.hop.eagerStaticCompat")) {
            if (!cm.retainStaticHopCompatibility()) {
                disableHopOnlyKeepingAdaptiveUdp(config);
            }
        }
    }

    /** S04: Isolated failure handler — disables ONLY hop redirect while preserving non-hop adaptive UDP & udp2raw. */
    static void disableHopOnlyKeepingAdaptiveUdp(SocksConfig config) {
        if (config == null) {
            return;
        }
        config.setUdpHop(false);
        config.setRedirectUdpHops(false);
        log.warn("RSS UDP hop redirect unavailable: disabled udpHop only (non-hop adaptive UDP remains enabled)");
    }

    static void enforceServerDnsPolicy(SocksProxyServer server) {
        SocksConfig config = server.getConfig();
        server.onTcpRoute.replace((s, e) -> {
            if (e.getFirstDestination().getPort() == SocksRpcContract.DNS_PORT
                    && !config.requiresTcpCipher(SocksRpcContract.DNS_PORT)) {
                throw new org.rx.exception.InvalidException("RSS server rejects raw TCP port 53; use authenticated DNS RPC");
            }
            SocksProxyServer.DIRECT_ROUTER.invoke(s, e);
        });
        server.onUdpRoute.replace((s, e) -> {
            if (e.getFirstDestination().getPort() == SocksRpcContract.DNS_PORT
                    && !config.requiresUdpCipher(SocksRpcContract.DNS_PORT)) {
                throw new org.rx.exception.InvalidException("RSS server rejects raw UDP port 53; use authenticated DNS RPC");
            }
            SocksProxyServer.DIRECT_ROUTER.invoke(s, e);
        });
    }

    private static int[] parsePorts(String list, int[] defaults) {
        if (list == null) return defaults;
        return list.trim().isEmpty() ? new int[0] : Arrays.stream(list.split(",", -1))
                .mapToInt(p -> Integer.parseInt(p.trim())).toArray();
    }

    static org.rx.net.EgressConfig parseServerEgressConfig(Map<String, String> options) {
        org.rx.net.EgressCodec codec = org.rx.net.EgressCodec.parseServer(options.get("tcpEgressCodec"));
        org.rx.net.EgressConfig cfg = org.rx.net.EgressConfig.server(codec);
        String allowed = options.get("tcpEgressAllowedCodecs");
        if (allowed != null && !allowed.trim().isEmpty()) {
            java.util.Set<org.rx.net.EgressCodec> set = new java.util.LinkedHashSet<>();
            for (String item : allowed.split(",", -1)) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    set.add(org.rx.net.EgressCodec.parse(trimmed));
                }
            }
            cfg.setAllowedCodecs(set);
        }
        String bodyEnc = options.get("tcpEgressHttpBodyEncoding");
        if (bodyEnc != null && !bodyEnc.trim().isEmpty()) {
            cfg.setHttpBodyEncoding(org.rx.net.EgressCodec.HttpBodyEncoding.parse(bodyEnc));
        }
        String randomHeaders = options.get("tcpEgressHttpRandomHeaders");
        if (randomHeaders != null && !randomHeaders.trim().isEmpty()) {
            cfg.setHttpRandomHeaders(Boolean.parseBoolean(randomHeaders.trim()));
        }
        String allowGet = options.get("tcpEgressHttpAllowGetMethod");
        if (allowGet != null && !allowGet.trim().isEmpty()) {
            cfg.setHttpAllowGetMethod(Boolean.parseBoolean(allowGet.trim()));
        }
        String host = options.get("tcpEgressHttpHost");
        if (host != null && !host.trim().isEmpty()) {
            cfg.setHttpHost(host.trim());
        }
        String path = options.get("tcpEgressHttpPath");
        if (path != null && !path.trim().isEmpty()) {
            cfg.setHttpPath(path.trim());
        }
        if (options.get("tcpEgressMaxHeaderBytes") != null) {
            cfg.setMaxHeaderBytes(Integer.parseInt(options.get("tcpEgressMaxHeaderBytes").trim()));
        }
        if (options.get("tcpEgressMaxBodyBytes") != null) {
            cfg.setMaxBodyBytes(Integer.parseInt(options.get("tcpEgressMaxBodyBytes").trim()));
        }
        if (options.get("tcpEgressMaxInflateBytes") != null) {
            cfg.setMaxInflateBytes(Integer.parseInt(options.get("tcpEgressMaxInflateBytes").trim()));
        }
        if (options.get("tcpEgressDetectTimeoutMillis") != null) {
            cfg.setDetectTimeoutMillis(Integer.parseInt(options.get("tcpEgressDetectTimeoutMillis").trim()));
        }
        cfg.validateServer();
        return cfg;
    }

    static void configureOutboundConfig(SocksConfig config, boolean debugFlag) {
        config.setDebug(debugFlag);
        config.setRssPrivateTransport(true);
        config.setReadTimeoutSeconds(0);
        config.setWriteTimeoutSeconds(0);
        config.setTcpIdleTimeoutSeconds(SocksConfig.DEF_READ_TIMEOUT_SECONDS);
        config.setWhiteListEnabled(true);
        config.setTcpAsyncDnsMode(SocksConfig.TcpAsyncDnsMode.REMOTE);
        config.setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        config.setTcpCompressionLevel(RssSupport.TCP_COMPRESSION_LEVEL);
        config.setOptimalSettings(RssSupport.OUT_OPS);

        config.setUdpMtu(0);
        config.setDailyUdpMtu(SocksConfig.DEFAULT_DAILY_UDP_MTU);
        config.setDailyUdpFeatures(63);
    }

    static void registerHttpRoutes(HttpServer server, Lazy<HttpClient> hfClient) {
        server.requestMapping("/getPublicIp", (request, response) -> response.jsonBody(request.getRemoteEndpoint().getHostString()))
                .requestAsync("/hf", (request, response) -> {
                    String url = request.getQueryString().getFirst("fu");
                    Integer tm = Reflects.convertQuietly(request.getQueryString().getFirst("tm"), Integer.class);
                    HttpClient.Request req = HttpClient.request(HttpMethod.GET, url);
                    if (tm != null) {
                        req.timeoutMillis(tm);
                    }
                    try (HttpClient.Response remote = hfClient.getValue().execute(req)) {
                        response.jsonBody(remote.bodyAsJson());
                    }
                });
    }
}
