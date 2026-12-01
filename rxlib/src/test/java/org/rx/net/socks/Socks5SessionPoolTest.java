package org.rx.net.socks;

import org.rx.net.rss.tcp.AdaptiveTcpHandler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandResponse;
import io.netty.handler.codec.socksx.v5.DefaultSocks5InitialResponse;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.handler.codec.socksx.v5.Socks5AuthMethod;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import org.junit.jupiter.api.Test;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import java.net.InetSocketAddress;
import org.rx.net.support.UpstreamSupport;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Socks5SessionPoolTest {
    @Test
    void tcpWarmPoolKey_usesEndpointSnapshotEquality() {
        SocksConfig config = new SocksConfig(1080);
        AuthenticEndpoint left = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 18080), "u", "p");
        AuthenticEndpoint right = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 18080), "u", "p");

        TcpWarmPoolKey leftKey = TcpWarmPoolKey.from(left, config, "reactor-a");
        TcpWarmPoolKey rightKey = TcpWarmPoolKey.from(right, config, "reactor-a");

        assertEquals(leftKey, rightKey);
        assertEquals(leftKey.hashCode(), rightKey.hashCode());

        config.setAdaptiveTcp(true);
        config.setAdaptiveProfile(1);
        TcpWarmPoolKey game = TcpWarmPoolKey.from(left, config, "reactor-a");
        config.setAdaptiveProfile(2);
        TcpWarmPoolKey weak = TcpWarmPoolKey.from(left, config, "reactor-a");
        assertNotEquals(game, weak);
        config.setTcpCompressionLevel(1);
        TcpWarmPoolKey compressed = TcpWarmPoolKey.from(left, config, "reactor-a");
        assertNotEquals(weak, compressed);
        config.setUdpHop(true);
        TcpWarmPoolKey hopping = TcpWarmPoolKey.from(left, config, "reactor-a");
        assertNotEquals(compressed, hopping);
        config.setUdpHop(false);
        config.setUdp2raw(true);
        TcpWarmPoolKey raw = TcpWarmPoolKey.from(left, config, "reactor-a");
        assertNotEquals(compressed, raw);
        assertNotEquals(hopping, raw);
        config.setDailyUdpMtu(512);
        assertNotEquals(raw, TcpWarmPoolKey.from(left, config, "reactor-a"));
        SocksConfig rssPlain = new SocksConfig(1080);
        rssPlain.setRssPrivateTransport(true);
        SocksConfig stdPlain = new SocksConfig(1080);
        assertNotEquals(TcpWarmPoolKey.from(left, rssPlain, "reactor-a"),
                TcpWarmPoolKey.from(left, stdPlain, "reactor-a"));
    }

    @Test
    void warmChannelRejectsUnexpectedAuthMethodCleanly() {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", 1080);
        Socks5WarmupHandler warm = new Socks5WarmupHandler(address, "u", "p", 0);
        EmbeddedChannel ch = new EmbeddedChannel(warm) {
            @Override protected java.net.SocketAddress remoteAddress0() { return address; }
        };
        try {
            ByteBuf greeting = ch.readOutbound();
            if (greeting != null) {
                greeting.release();
            }
            ch.writeInbound(new DefaultSocks5InitialResponse(Socks5AuthMethod.UNACCEPTED));
            java.util.concurrent.CompletionException error = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> warm.readyFuture().join());
            assertTrue(error.getCause() instanceof ProxyConnectException);
            assertNull(ch.pipeline().get(AdaptiveTcpHandler.class));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void udpLeasePoolKey_usesEndpointSnapshotEquality() {
        SocksConfig config = new SocksConfig(1080);
        AuthenticEndpoint left = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 18081), "u", "p");
        AuthenticEndpoint right = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 18081), "u", "p");

        UdpLeasePoolKey leftKey = UdpLeasePoolKey.from(left, config, "reactor-b");
        UdpLeasePoolKey rightKey = UdpLeasePoolKey.from(right, config, "reactor-b");

        assertEquals(leftKey, rightKey);
        assertEquals(leftKey.hashCode(), rightKey.hashCode());
        config.setDailyUdpFeatures(4);
        UdpLeasePoolKey dailyDirect = UdpLeasePoolKey.from(left, config, "reactor-b");
        config.setUdpHop(true);
        UdpLeasePoolKey dailyHop = UdpLeasePoolKey.from(left, config, "reactor-b");
        assertNotEquals(dailyDirect, dailyHop);
        config.setUdpHop(false);
        config.setUdp2raw(true);
        UdpLeasePoolKey dailyRaw = UdpLeasePoolKey.from(left, config, "reactor-b");
        assertNotEquals(dailyDirect, dailyRaw);
        assertNotEquals(dailyHop, dailyRaw);
    }

    @Test
    void tcpWarmPoolKey_isolatesAdaptiveUdpClientOnlyWhenNoHop() {
        SocksConfig config = new SocksConfig(1080);
        config.setAdaptiveTcp(true);
        config.setUdpHop(false);
        AuthenticEndpoint ep = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 18082), "u", "p");
        InetSocketAddress rawA = new InetSocketAddress("127.0.0.1", 4080);
        InetSocketAddress rawB = new InetSocketAddress("127.0.0.1", 4081);

        TcpWarmPoolKey direct = TcpWarmPoolKey.from(ep, config, "reactor-a", null);
        TcpWarmPoolKey viaA = TcpWarmPoolKey.from(ep, config, "reactor-a", rawA);
        TcpWarmPoolKey viaB = TcpWarmPoolKey.from(ep, config, "reactor-a", rawB);
        assertNotEquals(direct, viaA);
        assertNotEquals(viaA, viaB);
        assertEquals(viaA, TcpWarmPoolKey.from(ep, config, "reactor-a", new InetSocketAddress("127.0.0.1", 4080)));

        // When udpHop=true, adaptiveUdpClient is unused so keys match.
        config.setUdpHop(true);
        assertEquals(TcpWarmPoolKey.from(ep, config, "reactor-a", null),
                TcpWarmPoolKey.from(ep, config, "reactor-a", rawA));
    }

    @Test
    void udpRelayIdleHint_appliesSafetyMargin() {
        HashMap<String, String> parameters = new HashMap<>();
        parameters.put("udpRelayIdleSeconds", "45");
        AuthenticEndpoint endpoint = new AuthenticEndpoint(new InetSocketAddress("127.0.0.1", 19080), null, null, parameters);
        SocksUdpUpstream upstream = new SocksUdpUpstream(org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 53), new SocksConfig(1080),
                new UpstreamSupport(endpoint, null));

        assertEquals(40_000L, upstream.resolveRelayIdleHintMillis());
    }

    @Test
    void warmupHandler_callbackRunsBeforePromiseSuccess() {
        Socks5WarmupHandler handler = new Socks5WarmupHandler(new InetSocketAddress("127.0.0.1", 1080), null, null, 5000);
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            channel.writeInbound(new DefaultSocks5InitialResponse(Socks5AuthMethod.NO_AUTH));
            assertTrue(handler.readyFuture().isDone());

            List<String> events = new ArrayList<>();
            handler.setConnectedCallback(() -> events.add("callback"));
            ChannelFuture future = handler.connect(org.rx.net.Sockets.newUnresolvedEndpoint("example.com", 443));
            future.addListener(f -> events.add("promise"));

            channel.writeInbound(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, Socks5AddressType.DOMAIN));

            assertEquals(2, events.size());
            assertEquals("callback", events.get(0));
            assertEquals("promise", events.get(1));
            assertNull(channel.pipeline().get(Socks5WarmupHandler.class));
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
