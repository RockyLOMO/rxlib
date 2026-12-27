package org.rx.net.socks;

import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.rx.net.Sockets;
import org.rx.net.socks.encryption.CipherKind;
import org.rx.net.socks.encryption.ICrypto;
import org.rx.net.socks.upstream.SocksUdpUpstream;
import org.rx.net.socks.upstream.Upstream;
import org.rx.net.support.UpstreamSupport;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession.DatagramFlowHandle;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.rx.net.socks.ShadowsocksServerIntegrationTest.*;
import static org.rx.net.transport.core.wire.NativeProtocol.*;

@Timeout(15)
class RssUdpColdStartTest {
    enum Fault { NONE, LOSE_OPEN, LOSE_RESULT, BIND_FAILURE, CANCEL_BEFORE_BIND_SUCCESS }

    static Stream<Arguments> cases() {
        return Stream.of(256, 8192).flatMap(size -> Stream.of(false, true).flatMap(reuse ->
                Arrays.stream(Fault.values()).map(fault -> Arguments.of(size, reuse, fault))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void nativeDatagramOpen(int size, boolean reuse, Fault fault) throws Exception {
        try (ExitServer server = new ExitServer(); NativeDatagramFixture fixture = new NativeDatagramFixture(server)) {
            DatagramFlowHandle sibling = reuse ? fixture.open().get(5, TimeUnit.SECONDS) : null;
            DropOnce loss = new DropOnce(fault == Fault.LOSE_OPEN ? (reuse ? PKT_DATAGRAM_OPEN : PKT_SESSION_OPEN)
                    : fault == Fault.LOSE_RESULT ? PKT_OPEN_RESULT : 0);
            server.getAdaptivePort().primaryChannel().pipeline().addFirst(loss);
            server.fault = fault;
            CompletableFuture<DatagramFlowHandle> opening = fixture.open();
            if (fault == Fault.CANCEL_BEFORE_BIND_SUCCESS) {
                ChannelPromise delayed = server.pending.get(3, TimeUnit.SECONDS);
                assertTrue(opening.cancel(false));
                delayed.setSuccess();
                assertTrue(opening.isCancelled());
            } else if (fault == Fault.BIND_FAILURE) {
                ExecutionException failed = assertThrows(ExecutionException.class, () -> opening.get(5, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().contains("status=" + OPEN_STATUS_CONNECT_FAILED));
            } else {
                DatagramFlowHandle flow = opening.get(5, TimeUnit.SECONDS);
                assertEquals(PathState.UDP_ACTIVE, flow.session().pathState());
                if (reuse) {
                    assertSame(sibling.session(), flow.session());
                    assertNotEquals(sibling.flowId(), flow.flowId());
                }
                fixture.verifyDatagramEcho(flow, payload(size, fault.ordinal(), reuse ? 1 : 0));
                flow.close();
            }
            if (sibling != null) {
                assertFalse(sibling.isClosed());
                sibling.close();
            }
            int expected = reuse ? 2 : 1;
            assertEquals(expected, server.exits.size(), "duplicate exit bind");
            assertEquals(loss.dropType == 0 ? 0 : 1, loss.dropped.get());
            for (Channel exit : server.exits) {
                assertTrue(exit.closeFuture().await(2, TimeUnit.SECONDS), "orphaned UDP socket");
            }
            assertEquals(1, fixture.pool.activeSessionCount());
            assertEquals(1, server.getNativeHub().activeSessionCount());
            assertDrained(fixture.pool.snapshotSessions().get(0), expected);
            assertDrained(server.getNativeHub().snapshotSessions().iterator().next(), expected);
            assertEquals(fault == Fault.BIND_FAILURE || fault == Fault.CANCEL_BEFORE_BIND_SUCCESS ? 0 : 1,
                    fixture.deliveries.get(), "business delivery count");
        }
    }

    private static void assertDrained(MultiplexTransportSession session, int expected) throws Exception {
        assertEquals(0, (int) session.eventLoop().submit(session::activeFlowCount).get(2, TimeUnit.SECONDS));
        assertEquals(expected, session.totalFlowsOpened());
    }

    private static byte[] payload(int size, int round, int seq) {
        byte[] data = new byte[size];
        new Random(271L + round).nextBytes(data);
        ByteBuffer.wrap(data).putInt(round).putInt(seq);
        return data;
    }

    @Test
    void routeSeesDomainBeforeExitResolutionAndOuterMtuDoesNotCapPayload() throws Exception {
        SocksConfig cfg = NativeDatagramFixture.serverConfig();
        cfg.setUdpMtu(1200);
        try (SocksProxyServer server = new SocksProxyServer(cfg, NativeDatagramFixture.auth());
             NativeDatagramFixture fixture = new NativeDatagramFixture(server)) {
            InetSocketAddress domain = InetSocketAddress.createUnresolved("udp-route.test", fixture.target.getPort());
            CompletableFuture<InetSocketAddress> routed = new CompletableFuture<>();
            server.onUdpRoute.replace((s, e) -> {
                routed.complete(e.getFirstDestination());
                // Exercise the real async guard with a numeric name, avoiding external DNS in this test.
                e.setUpstream(new Upstream(InetSocketAddress.createUnresolved("127.0.0.1", fixture.target.getPort())));
            });
            DatagramFlowHandle flow = fixture.open().get(5, TimeUnit.SECONDS);
            fixture.verifyDatagramEcho(flow, domain, payload(8192, 2, 0));
            assertEquals(domain, routed.get(1, TimeUnit.SECONDS));
            flow.close();
        }
    }

    static Stream<Arguments> shadowCases() {
        return Stream.of(256, 8192).flatMap(size -> Stream.of(0, UdpFirstProtocol.PKT_HELLO, UdpFirstProtocol.PKT_HELLO_ACK)
                .map(drop -> Arguments.of(size, drop)));
    }

    // Original benchmark path uses Shadowsocks and RssUdpFirstSession, independently of Native v4.
    @ParameterizedTest
    @MethodSource("shadowCases")
    void directAndShadowsocksWithoutWarmup(int size, int drop) throws Exception {
        // Match RssLauncher startup: load the runtime (including H2) before accepting the first packet.
        Class.forName(org.rx.core.Sys.class.getName());
        String method = CipherKind.AES_256_GCM.getCipherName();
        String password = "udp-test";
        try (ExitServer server = new ExitServer();
             NativeDatagramFixture fixture = new NativeDatagramFixture(server);
             DatagramSocket client = new DatagramSocket(Sockets.newLoopbackEndpoint(0));
             ShadowsocksServer shadow = new ShadowsocksServer(new ShadowsocksConfig(Sockets.newLoopbackEndpoint(0), method, password))) {
            client.setSoTimeout(2000);
            byte[] direct = payload(size, 0, 0);
            client.send(new java.net.DatagramPacket(direct, size, fixture.target));
            java.net.DatagramPacket received = new java.net.DatagramPacket(new byte[size + 1], size + 1);
            client.receive(received);
            assertEquals(fixture.target, received.getSocketAddress());
            assertArrayEquals(direct, Arrays.copyOf(received.getData(), received.getLength()));

            DropOnce loss = new DropOnce(drop);
            server.getAdaptivePort().primaryChannel().pipeline().addFirst(loss);
            UpstreamSupport support = new UpstreamSupport(fixture.endpoint, null);
            SocksConfig cfg = NativeDatagramFixture.weakConfig();
            shadow.onUdpRoute.replace((s, e) -> e.setUpstream(new SocksUdpUpstream(e.getFirstDestination(), cfg, support)));
            int port = ((InetSocketAddress) shadow.udpChannels.get(0).localAddress()).getPort();
            ICrypto crypto = ICrypto.get(method, password, true);
            try {
                for (int seq = 0; seq < 2; seq++) {
                    byte[] data = payload(size, 1, seq);
                    sendUdpRequest(client, port, crypto, data, fixture.target.getPort());
                    assertArrayEquals(data, receiveUdpEcho(client, crypto, fixture.target.getPort()));
                }
            } finally {
                ((AutoCloseable) crypto).close();
            }
            assertEquals(drop == 0 ? 0 : 1, loss.dropped.get());
            assertEquals(1, server.getUdpFirstHub().activeSessionCount());
            assertEquals(1, server.exits.size());
            assertEquals(3, fixture.deliveries.get());
        }
    }

    private static final class ExitServer extends SocksProxyServer {
        final ConcurrentLinkedQueue<Channel> exits = new ConcurrentLinkedQueue<>();
        final CompletableFuture<ChannelPromise> pending = new CompletableFuture<>();
        volatile Fault fault = Fault.NONE;

        ExitServer() {
            super(NativeDatagramFixture.serverConfig(), NativeDatagramFixture.auth());
        }

        @Override
        ChannelFuture bindDatagramRelay(EventLoop loop, ChannelHandler handler) {
            if (fault == Fault.BIND_FAILURE) {
                handler = new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void bind(ChannelHandlerContext ctx, SocketAddress address, ChannelPromise promise) {
                        promise.setFailure(new BindException("injected exit failure"));
                    }
                };
            }
            ChannelFuture bound = super.bindDatagramRelay(loop, handler);
            exits.add(bound.channel());
            if (fault != Fault.CANCEL_BEFORE_BIND_SUCCESS) {
                return bound;
            }
            ChannelPromise delayed = bound.channel().newPromise();
            bound.addListener(f -> {
                if (f.isSuccess()) {
                    pending.complete(delayed);
                } else {
                    pending.completeExceptionally(f.cause());
                }
            });
            return delayed;
        }
    }

    private static final class DropOnce extends ChannelDuplexHandler {
        final int dropType;
        final AtomicInteger dropped = new AtomicInteger();

        DropOnce(int dropType) {
            this.dropType = dropType;
        }

        private boolean drop(Object msg) {
            if (dropType == 0 || !(msg instanceof DatagramPacket)) {
                return false;
            }
            ByteBuf body = ((DatagramPacket) msg).content();
            int i = body.readerIndex();
            int magic = body.getInt(i);
            int type = body.getUnsignedByte(i + (magic == NativeProtocol.MAGIC || magic == UdpFirstProtocol.MAGIC ? 5 : 1));
            if (type != dropType || !dropped.compareAndSet(0, 1)) {
                return false;
            }
            ReferenceCountUtil.release(msg);
            return true;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!drop(msg)) {
                ctx.fireChannelRead(msg);
            }
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (drop(msg)) {
                promise.trySuccess();
            } else {
                ctx.write(msg, promise);
            }
        }
    }
}
