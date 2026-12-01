package org.rx.net.socks;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.rx.codec.CodecUtil;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.SocketConfig;
import org.rx.net.Sockets;

import java.io.Serializable;

@Getter
@EqualsAndHashCode
@RequiredArgsConstructor
public final class UdpLeasePoolKey implements Serializable {
    private static final long serialVersionUID = 5165690324203544574L;

    public static UdpLeasePoolKey from(AuthenticEndpoint endpoint, SocketConfig config, String reactorName) {
        String addr = Sockets.toString(endpoint.getEndpoint());
        long cipherKeyHash = config.getCipherKey() == null ? 0L : CodecUtil.hash64(config.getCipherKey());
        int effectiveMtu = config instanceof SocksConfig
                ? (((SocksConfig) config).isDailyUdp() ? ((SocksConfig) config).resolveDailyUdpMtu() : config.getUdpMtu())
                : config.getUdpMtu();
        return new UdpLeasePoolKey(endpoint.getParameters().get(org.rx.net.support.UpstreamSupport.POOL_GENERATION), endpoint.getParameters().get(SocksConnectionTagRegistry.PARAM_NAME), addr, endpoint.getUsername(), endpoint.getPassword(),
                reactorName, config.getConnectTimeoutMillis(), config.getTransportFlags().getValue(), config.getCipher(), cipherKeyHash,
                config instanceof SocksConfig ? ((SocksConfig) config).getDailyUdpFeatures() : 0,
                config instanceof SocksConfig && ((SocksConfig) config).isUdpHop(),
                config instanceof SocksConfig && ((SocksConfig) config).isUdp2raw(),
                effectiveMtu);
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
    private final int dailyFeatures;
    private final boolean udpHop;
    private final boolean udp2raw;
    private final int udpMtu;

    public UdpLeasePoolKey(String trafficUser, String endpointText, String username, String password,
                           String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                           long cipherKeyHash, int dailyFeatures) {
        this(null, trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, dailyFeatures, false, false, 0);
    }

    public UdpLeasePoolKey(String trafficUser, String endpointText, String username, String password,
                           String reactorName, int connectTimeoutMillis, int transportFlagsBits, short cipher,
                           long cipherKeyHash, int dailyFeatures, boolean udpHop) {
        this(null, trafficUser, endpointText, username, password, reactorName, connectTimeoutMillis, transportFlagsBits,
                cipher, cipherKeyHash, dailyFeatures, udpHop, false, 0);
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
