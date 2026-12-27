package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import org.rx.net.AuthenticEndpoint;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession.DatagramFlowHandle;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Shared weak-profile loopback, with a real UDP exit and an independent client memory budget. */
public final class NativeDatagramFixture implements AutoCloseable {
    private static final String USER = "z3user", SECRET = "Z3SecretPass2026!";
    final AtomicInteger deliveries = new AtomicInteger();
    final RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024L);
    final MultiplexSessionPool pool = new MultiplexSessionPool(1, budget);
    final Channel echo;
    final InetSocketAddress target;
    final AuthenticEndpoint endpoint;
    final MultiplexSessionConfig config;

    static SocksConfig weakConfig() {
        SocksConfig cfg = new SocksConfig(Sockets.newLoopbackEndpoint(0));
        cfg.setRssPrivateTransport(true);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(RssProfile.WEAK_ID);
        cfg.setUdpHop(false);
        cfg.setUdp2raw(false);
        cfg.setSecurityMode(SecurityMode.FAST);
        return cfg;
    }

    public static SocksConfig serverConfig() {
        SocksConfig cfg = weakConfig();
        cfg.setEgressConfig(EgressConfig.serverAutoAll());
        cfg.setWhiteList(Collections.emptySet());
        return cfg;
    }

    public static SocksAuthenticator auth() {
        SocksUser user = new SocksUser(USER);
        user.setPassword(SECRET);
        return new SocksAuthenticator(Collections.singletonList(user));
    }

    public NativeDatagramFixture(SocksProxyServer server) throws Exception {
        InetSocketAddress address = Sockets.newLoopbackEndpoint(server.getAdaptivePort().port());
        endpoint = new AuthenticEndpoint(address, USER, SECRET);
        config = new MultiplexSessionConfig(address, address, false, USER, SECRET.getBytes(StandardCharsets.UTF_8),
                "z3-dg", 1L, RssProfile.WEAK_ID, "weak", UdpCarrierMode.DIRECT, 1200, SecurityMode.FAST,
                true, 0, 4 * 1024 * 1024, EgressConfig.none(), 64, 64, 60_000L, 5_000, false);
        echo = Sockets.udpBootstrap(null, ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                deliveries.incrementAndGet();
                ctx.writeAndFlush(new DatagramPacket(packet.content().retain(), packet.sender()));
            }
        })).bind(Sockets.newLoopbackEndpoint(0)).sync().channel();
        target = (InetSocketAddress) echo.localAddress();
    }

    public CompletableFuture<DatagramFlowHandle> open() {
        return pool.openDatagramFlow(echo.eventLoop(), config, new SocksConfig(0), null, null,
                new byte[0], null, 1000, null);
    }

    public void verifyDatagramEcho(DatagramFlowHandle flow, byte[] payload) throws Exception {
        verifyDatagramEcho(flow, target, payload);
    }

    void verifyDatagramEcho(DatagramFlowHandle flow, InetSocketAddress destination, byte[] payload) throws Exception {
        CompletableFuture<byte[]> response = new CompletableFuture<>();
        flow.setInboundListener(buf -> {
            try {
                assertEquals(target, UdpManager.socks5Decode(buf));
                response.complete(ByteBufUtil.getBytes(buf));
            } catch (Throwable error) {
                response.completeExceptionally(error);
            } finally {
                buf.release();
            }
        });
        ByteBuf packet = UdpManager.socks5Encode(Unpooled.wrappedBuffer(payload), destination);
        try {
            assertTrue(flow.sendDatagram(packet));
        } finally {
            packet.release();
        }
        assertArrayEquals(payload, response.get(2, TimeUnit.SECONDS));
    }

    @Override
    public void close() {
        pool.close();
        echo.close().syncUninterruptibly();
        assertEquals(0, budget.usedBytes());
    }
}
