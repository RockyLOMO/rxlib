package org.rx.net.socks;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.rx.codec.CodecUtil;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;

import java.io.Serializable;
import java.net.InetSocketAddress;

@Getter
@EqualsAndHashCode
@RequiredArgsConstructor
public final class TcpWarmPoolKey implements Serializable {
    private static final long serialVersionUID = 5233525606849670764L;

    public static TcpWarmPoolKey from(AuthenticEndpoint endpoint, SocketConfig config, String reactorName) {
        return from(endpoint, config, reactorName, null);
    }

    public static TcpWarmPoolKey from(AuthenticEndpoint endpoint, SocketConfig config, String reactorName,
                                      InetSocketAddress adaptiveUdpClient) {
        String addr = Sockets.toString(endpoint.getEndpoint());
        long cipherKeyHash = config.getCipherKey() == null ? 0L : CodecUtil.hash64(config.getCipherKey());
        boolean udpHop = config instanceof SocksConfig && ((SocksConfig) config).isUdpHop();
        boolean udp2raw = config instanceof SocksConfig && ((SocksConfig) config).isUdp2raw();
        String adaptiveUdpText = !udpHop && adaptiveUdpClient != null ? Sockets.toString(adaptiveUdpClient) : null;
        return new TcpWarmPoolKey(endpoint.getParameters().get(org.rx.net.support.UpstreamSupport.POOL_GENERATION), endpoint.getParameters().get(SocksConnectionTagRegistry.PARAM_NAME), addr, endpoint.getUsername(), endpoint.getPassword(),
                reactorName, config.getConnectTimeoutMillis(), config.getTransportFlags().getValue(), config.getCipher(), cipherKeyHash,
                config instanceof SocksConfig && ((SocksConfig) config).isAdaptiveTcp(),
                config instanceof SocksConfig ? ((SocksConfig) config).getAdaptiveProfile() : 0, config.getTcpCompressionLevel(),
                udpHop, udp2raw, adaptiveUdpText,
                config instanceof SocksConfig
                        ? ((SocksConfig) config).effectiveClientEgressConfig().copy()
                        : (config.getEgressConfig() != null ? config.getEgressConfig().copy() : org.rx.net.EgressConfig.none()),
                config instanceof SocksConfig && ((SocksConfig) config).isAdaptiveTcp() ? ((SocksConfig) config).resolveDailyUdpMtu() : 0,
                config instanceof SocksConfig && ((SocksConfig) config).isRssPrivateTransport(),
                config instanceof SocksConfig ? ((SocksConfig) config).effectiveHandshakeMode() : org.rx.net.HandshakeMode.LIGHTWEIGHT,
                config instanceof SocksConfig ? ((SocksConfig) config).effectiveSecurityMode() : org.rx.net.SecurityMode.FAST);
    }

    private final String routeGeneration;
    private final String trafficUser;
    private final String endpointText;
    private final String username;
    private final String password;
    private final String reactorName;
    private final int connectTimeoutMillis;
    private final int transportFlagsBits;
    private final short cipher;
    private final long cipherKeyHash;
    private final boolean adaptiveTcp;
    private final int adaptiveProfile;
    private final int tcpCompressionLevel;
    private final boolean udpHop;
    private final boolean udp2raw;
    private final String adaptiveUdpClientText;
    private final org.rx.net.EgressConfig egressConfig;
    private final int adaptiveUdpMtu;
    private final boolean rssPrivateTransport;
    private final org.rx.net.HandshakeMode handshakeMode;
    private final org.rx.net.SecurityMode securityMode;

    public org.rx.net.EgressCodec getEgressCodec() {
        return egressConfig == null ? org.rx.net.EgressCodec.NONE : egressConfig.getTcpCodec();
    }

    public TcpWarmPoolKey(String trafficUser, String endpointText, String username, String password,
                          String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                          long cipherKeyHash, boolean adaptiveTcp, int adaptiveProfile, int tcpCompressionLevel,
                          boolean udpHop, String adaptiveUdpClientText) {
        this(null, trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, adaptiveTcp, adaptiveProfile, tcpCompressionLevel, udpHop, false, adaptiveUdpClientText,
                org.rx.net.EgressConfig.none(), 0, false, org.rx.net.HandshakeMode.LIGHTWEIGHT, org.rx.net.SecurityMode.FAST);
    }

    public TcpWarmPoolKey(String trafficUser, String endpointText, String username, String password,
                          String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                          long cipherKeyHash, boolean adaptiveTcp) {
        this(trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, adaptiveTcp, 0, -1, false, null);
    }

    public TcpWarmPoolKey(String trafficUser, String endpointText, String username, String password,
                          String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                          long cipherKeyHash, boolean adaptiveTcp, int adaptiveProfile, int tcpCompressionLevel) {
        this(trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, adaptiveTcp, adaptiveProfile, tcpCompressionLevel, false, null);
    }

    public TcpWarmPoolKey(String trafficUser, String endpointText, String username, String password,
                          String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                          long cipherKeyHash, boolean adaptiveTcp, int adaptiveProfile, int tcpCompressionLevel,
                          boolean udpHop) {
        this(trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, adaptiveTcp, adaptiveProfile, tcpCompressionLevel, udpHop, null);
    }

    public boolean isSameEndpoint(AuthenticEndpoint endpoint) {
        return eq(routeGeneration, endpoint.getParameters().get(org.rx.net.support.UpstreamSupport.POOL_GENERATION))
                && endpointText.equals(Sockets.toString(endpoint.getEndpoint()))
                && eq(username, endpoint.getUsername())
                && eq(password, endpoint.getPassword());
    }

    private static boolean eq(String a, String b) {
        if (a == null) {
            return b == null;
        }
        return a.equals(b);
    }
}
