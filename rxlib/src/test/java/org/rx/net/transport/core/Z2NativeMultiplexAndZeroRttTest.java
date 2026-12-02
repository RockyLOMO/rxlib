package org.rx.net.transport.core;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.socks.RssNativeHub;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksRpcCapabilities;
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Z2 milestone verification covering Native v4 0-RTT / cold / hot OPEN, Scheme B multi-stream
 * multiplexing + independent DatagramFlow, grant revocation/NOT_EXECUTED recovery, pool key isolation,
 * and SAME multi-stream session UDP -> TCP -> UDP failover under PARANOID leak detection.
 */
public class Z2NativeMultiplexAndZeroRttTest {
    private static final String USER = "natUser";
    private static final String PASS = "NativeV4SecretPass2026!";

    private static SocksProxyServer startNativeServer(SocksUser... users) {
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2); // weak
        cfg.setUdpHop(false);
        cfg.setUdp2raw(false);
        cfg.setSecurityMode(SecurityMode.FAST);
        cfg.setEgressConfig(EgressConfig.serverAutoAll());
        cfg.setWhiteList(Collections.emptySet());
        cfg.setReadTimeoutSeconds(0);
        cfg.setWriteTimeoutSeconds(0);
        cfg.setTcpIdleTimeoutSeconds(0);
        List<SocksUser> list = new ArrayList<>();
        if (users.length == 0) {
            SocksUser u = new SocksUser(USER);
            u.setPassword(PASS);
            list.add(u);
        } else {
            Collections.addAll(list, users);
        }
        return new SocksProxyServer(cfg, new org.rx.net.socks.SocksAuthenticator(list));
    }

    private static Channel startEchoServer(NioEventLoopGroup group) {
        return new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ctx.writeAndFlush(msg);
                            }
                        });
                    }
                })
                .bind("127.0.0.1", 0).syncUninterruptibly().channel();
    }

    private static MultiplexSessionConfig clientConfig(SocksProxyServer svr, String user, String pass,
                                                       long generation, boolean zeroRtt) {
        int port = svr.getAdaptivePort() != null && svr.getAdaptivePort().port() > 0
                ? svr.getAdaptivePort().port() : svr.getConfig().getListenPort();
        int udpPort = port;
        return new MultiplexSessionConfig(
                new InetSocketAddress("127.0.0.1", port),
                new InetSocketAddress("127.0.0.1", udpPort),
                false,
                user,
                pass.getBytes(StandardCharsets.UTF_8),
                "route-z2",
                generation,
                2, "weak",
                UdpCarrierMode.DIRECT,
                1200,
                SecurityMode.FAST,
                true,
                0,
                4 * 1024 * 1024,
                EgressConfig.none(),
                64, 64,
                60_000L,
                5_000,
                zeroRtt);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static void echoRoundTrip(MultiplexStreamChannel ch, byte[] payload) throws Exception {
        ByteArrayOutputStream rx = new ByteArrayOutputStream(payload.length);
        CountDownLatch done = new CountDownLatch(1);
        SimpleChannelInboundHandler<ByteBuf> handler = new SimpleChannelInboundHandler<ByteBuf>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                byte[] chunk = new byte[msg.readableBytes()];
                msg.readBytes(chunk);
                synchronized (rx) {
                    rx.write(chunk, 0, chunk.length);
                    if (rx.size() >= payload.length) {
                        done.countDown();
                    }
                }
            }
        };
        ch.pipeline().addLast(handler);
        try {
            // Write in 8 KiB slices
            for (int off = 0; off < payload.length; off += 8192) {
                int len = Math.min(8192, payload.length - off);
                ch.writeAndFlush(Unpooled.wrappedBuffer(payload, off, len)).sync();
            }
            assertTrue(done.await(15, TimeUnit.SECONDS),
                    "Timed out waiting for echo bytes: got=" + rx.size() + "/" + payload.length);
            assertArrayEquals(sha256(payload), sha256(rx.toByteArray()), "Echo SHA-256 mismatch");
        } finally {
            if (ch.pipeline().context(handler) != null) {
                ch.pipeline().remove(handler);
            }
        }
    }

    @Test
    @Timeout(30)
    void coldWarmRevokedAndMultiplex16StreamsPlusDatagramFlow() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        SocksProxyServer svr = startNativeServer();
        Channel echoTcp = startEchoServer(group);
        // Simple UDP echo thread
        DatagramSocket udpEcho = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean udpRunning = new AtomicBoolean(true);
        Thread udpThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (udpRunning.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpEcho.receive(p);
                    udpEcho.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    break;
                }
            }
        }, "z2-udp-echo");
        udpThread.setDaemon(true);
        udpThread.start();

        MultiplexSessionPool pool = new MultiplexSessionPool(2, RecoveryMemoryBudget.GLOBAL);
        try {
            // Verify capabilities advertise Native v4 + 0-RTT + Multiplex + Grant
            SocksRpcCapabilities caps = svr.socksRpcCapabilities();
            assertTrue(caps.has(SocksRpcCapabilities.NATIVE_V4));
            assertTrue(caps.has(SocksRpcCapabilities.NATIVE_ZERO_RTT));
            assertTrue(caps.has(SocksRpcCapabilities.NATIVE_MULTIPLEX));
            assertTrue(caps.has(SocksRpcCapabilities.NATIVE_GRANT));
            assertEquals(4, caps.getNativeWireMaxVersion());

            InetSocketAddress tcpDst = (InetSocketAddress) echoTcp.localAddress();
            byte[] tcpMeta = RssNativeHub.encodeTargetMetadata(tcpDst);
            SocksConfig cliSocks = new SocksConfig(0);
            EventLoop loop = group.next();

            // 1. Warm 0-RTT grant OPEN + 15 sibling concurrent streams on ONE shared Scheme B session!
            NativeProtocol.NativeGrant grant = svr.getNativeHub().issueNativeGrant(USER);
            assertNotNull(grant);
            MultiplexSessionConfig cfgWarm = clientConfig(svr, USER, PASS, 1L, true);

            int totalStreams = 16;
            List<ChannelFuture> opens = new ArrayList<>(totalStreams);
            byte[] earlyBytes = "HELLO-0RTT-EARLY".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream s0Rx = new ByteArrayOutputStream();
            CountDownLatch s0Latch = new CountDownLatch(1);
            opens.add(pool.openStream(loop, cfgWarm, cliSocks, () -> grant, null,
                    tcpMeta, earlyBytes, false, ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                            byte[] b = new byte[msg.readableBytes()];
                            msg.readBytes(b);
                            synchronized (s0Rx) {
                                s0Rx.write(b, 0, b.length);
                                if (s0Rx.size() >= earlyBytes.length) {
                                    s0Latch.countDown();
                                }
                            }
                        }
                    })));
            for (int i = 1; i < totalStreams; i++) {
                opens.add(pool.openStream(loop, cfgWarm, cliSocks, () -> grant, null,
                        tcpMeta, null, false, null));
            }

            List<MultiplexStreamChannel> channels = new ArrayList<>(totalStreams);
            for (int i = 0; i < totalStreams; i++) {
                ChannelFuture f = opens.get(i);
                assertTrue(f.await(10, TimeUnit.SECONDS) && f.isSuccess(),
                        "Stream " + i + " failed to open: " + f.cause());
                channels.add((MultiplexStreamChannel) f.channel());
            }

            // Single-flight + live-session reuse -> ONLY 1 shared session for all 16 streams!
            assertEquals(1, pool.activeSessionCount(), "All 16 compatible streams must share 1 Scheme B session");
            assertEquals(1, svr.getNativeHub().activeSessionCount());
            assertTrue(pool.sessionReuseHits() >= totalStreams - 1);
            MultiplexTransportSession sharedSession = channels.get(0).session();
            assertTrue(sharedSession.usedWarmZeroRtt(), "First session must use warm 0-RTT grant");
            assertEquals(0, sharedSession.tcpFallbackDialCount(), "Healthy UDP must dial ZERO fallback TCP sockets");

            // Stream 0 receives its buffered early bytes back from TCP echo once confirmed!
            assertTrue(s0Latch.await(10, TimeUnit.SECONDS), "Warm 0-RTT early bytes must be delivered once confirmed");
            assertArrayEquals(earlyBytes, s0Rx.toByteArray());

            // Close stream 0 -> sibling streams 1..15 remain 100% unaffected!
            channels.get(0).close().sync();
            Random rnd = new Random(2026);
            List<CompletableFuture<Void>> transfers = new ArrayList<>();
            for (int i = 1; i < totalStreams; i++) {
                final MultiplexStreamChannel ch = channels.get(i);
                final byte[] payload = new byte[32 * 1024];
                rnd.nextBytes(payload);
                transfers.add(CompletableFuture.runAsync(() -> {
                    try {
                        echoRoundTrip(ch, payload);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            CompletableFuture.allOf(transfers.toArray(new CompletableFuture[0])).get(20, TimeUnit.SECONDS);

            // Open an independent non-ARQ DatagramFlow on the EXACT SAME shared session!
            MultiplexTransportSession.DatagramFlowHandle dgFlow = pool.openDatagramFlow(
                    loop, cfgWarm, cliSocks, () -> grant, null, new byte[0], null, 500, null).get(10, TimeUnit.SECONDS);
            assertEquals(1, pool.activeSessionCount(), "DatagramFlow must reuse the same compatible session");
            CountDownLatch dgLatch = new CountDownLatch(1);
            AtomicReference<byte[]> dgEchoed = new AtomicReference<>();
            dgFlow.setInboundListener(buf -> {
                try {
                    // Strip 10-byte RFC1928 IPv4 header
                    if (buf.readableBytes() > 10) {
                        byte[] out = new byte[buf.readableBytes() - 10];
                        buf.getBytes(buf.readerIndex() + 10, out);
                        dgEchoed.set(out);
                        dgLatch.countDown();
                    }
                } finally {
                    buf.release();
                }
            });
            byte[] dgPayload = "NATIVE-V4-UDP-DATAGRAM-OK".getBytes(StandardCharsets.UTF_8);
            ByteBuf rfc1928 = Unpooled.buffer(10 + dgPayload.length);
            rfc1928.writeZero(3);
            rfc1928.writeByte(1);
            rfc1928.writeBytes(InetAddress.getByName("127.0.0.1").getAddress());
            rfc1928.writeShort(udpEcho.getLocalPort());
            rfc1928.writeBytes(dgPayload);
            try {
                assertTrue(dgFlow.sendDatagram(rfc1928));
            } finally {
                rfc1928.release();
            }
            assertTrue(dgLatch.await(10, TimeUnit.SECONDS), "Native v4 DatagramFlow echo must arrive");
            assertArrayEquals(dgPayload, dgEchoed.get());
            dgFlow.close();

            // 2. Grant revocation / generation bump -> warm grant returns EARLY_REJECTED_NOT_EXECUTED & safely recovers!
            svr.getNativeHub().bumpGeneration();
            AtomicInteger rejectedCbCount = new AtomicInteger();
            MultiplexSessionConfig cfgGen2 = clientConfig(svr, USER, PASS, 2L, true); // different generation => isolated pool key!
            ChannelFuture fRevoked = pool.openStream(loop, cfgGen2, cliSocks, () -> grant,
                    rejectedCbCount::incrementAndGet, tcpMeta, "STALE-EARLY".getBytes(StandardCharsets.UTF_8), false, null);
            assertTrue(fRevoked.await(10, TimeUnit.SECONDS) && fRevoked.isSuccess(),
                    "Stale grant must safely fall back to cold resubmission on NOT_EXECUTED: " + fRevoked.cause());
            MultiplexStreamChannel chGen2 = (MultiplexStreamChannel) fRevoked.channel();
            assertNotSame(sharedSession, chGen2.session(), "Different configGeneration must isolate sessions");
            assertTrue(chGen2.session().wasWarmRejectedNotExecuted(), "Server must signal EARLY_REJECTED_NOT_EXECUTED");
            assertEquals(1, rejectedCbCount.get());
            byte[] postRevokePayload = new byte[16 * 1024];
            rnd.nextBytes(postRevokePayload);
            echoRoundTrip(chGen2, postRevokePayload);

            for (int i = 1; i < totalStreams; i++) {
                channels.get(i).close().sync();
            }
            chGen2.close().sync();
        } finally {
            udpRunning.set(false);
            udpEcho.close();
            pool.close();
            echoTcp.close().syncUninterruptibly();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void sameMultiStreamSessionFailoverUdpToTcpAndBackToUdp() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        SocksProxyServer svr = startNativeServer();
        Channel echoTcp = startEchoServer(group);
        MultiplexSessionPool pool = new MultiplexSessionPool(2, RecoveryMemoryBudget.GLOBAL);
        try {
            InetSocketAddress tcpDst = (InetSocketAddress) echoTcp.localAddress();
            byte[] tcpMeta = RssNativeHub.encodeTargetMetadata(tcpDst);
            SocksConfig cliSocks = new SocksConfig(0);
            MultiplexSessionConfig cfg = clientConfig(svr, USER, PASS, 10L, false);
            EventLoop loop = group.next();

            ChannelFuture f1 = pool.openStream(loop, cfg, cliSocks, null, null, tcpMeta, null, false, null);
            ChannelFuture f2 = pool.openStream(loop, cfg, cliSocks, null, null, tcpMeta, null, false, null);
            assertTrue(f1.await(10, TimeUnit.SECONDS) && f1.isSuccess());
            assertTrue(f2.await(10, TimeUnit.SECONDS) && f2.isSuccess());
            MultiplexStreamChannel s1 = (MultiplexStreamChannel) f1.channel();
            MultiplexStreamChannel s2 = (MultiplexStreamChannel) f2.channel();
            assertSame(s1.session(), s2.session());
            MultiplexTransportSession sess = s1.session();
            assertEquals(PathState.UDP_ACTIVE, sess.pathState());

            // Phase 1: healthy UDP on both streams
            Random rnd = new Random(99);
            byte[] p1 = new byte[24 * 1024];
            byte[] p2 = new byte[24 * 1024];
            rnd.nextBytes(p1);
            rnd.nextBytes(p2);
            echoRoundTrip(s1, p1);
            echoRoundTrip(s2, p2);
            assertEquals(0, sess.tcpFallbackDialCount());

            // Phase 2: force SAME multi-stream session switch UDP -> TCP_ACTIVE (1 fallback TCP socket for BOTH streams!)
            sess.forcePathSwitchToTcpForTest("z2-test-failover");
            long deadline = System.currentTimeMillis() + 8_000L;
            while (sess.pathState() != PathState.TCP_ACTIVE && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(PathState.TCP_ACTIVE, sess.pathState(), "Session must enter TCP_ACTIVE via T01 TCP_BIND + 4-phase switch");
            assertEquals(1, sess.tcpFallbackDialCount(), "Multiplexed session must dial ONLY 1 fallback TCP socket");
            assertTrue(sess.hasFallbackTcpSocket());

            // Both surviving streams continue transferring over TCP_ACTIVE with exact SHA-256!
            rnd.nextBytes(p1);
            rnd.nextBytes(p2);
            echoRoundTrip(s1, p1);
            echoRoundTrip(s2, p2);

            // Phase 3: UDP is healthy, so recovery probes automatically promote SAME session back to UDP_ACTIVE and close TCP!
            long recDeadline = System.currentTimeMillis() + 18_000L;
            while (sess.pathState() != PathState.UDP_ACTIVE && System.currentTimeMillis() < recDeadline) {
                Thread.sleep(50);
            }
            assertEquals(PathState.UDP_ACTIVE, sess.pathState(), "Session must recover back to UDP_ACTIVE");
            assertTrue(sess.recoverySwitchCount() >= 1);
            assertFalse(sess.hasFallbackTcpSocket(), "Fallback TCP socket must be closed after returning to UDP_ACTIVE");
            assertTrue(sess.tcpFallbackCloseCount() >= 1);

            // Both surviving streams continue transferring over recovered UDP_ACTIVE!
            rnd.nextBytes(p1);
            rnd.nextBytes(p2);
            echoRoundTrip(s1, p1);
            echoRoundTrip(s2, p2);

            s1.close().sync();
            s2.close().sync();
        } finally {
            pool.close();
            echoTcp.close().syncUninterruptibly();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void plainProfileRejectsNativeProtocolAndZeroRtt() {
        org.rx.util.rss.RssTransport tNative = new org.rx.util.rss.RssTransport();
        tNative.profile = "plain";
        tNative.protocol = "native";
        assertNotNull(tNative.validationError(null), "plain + protocol=native must be rejected");

        org.rx.util.rss.RssTransport tZero = new org.rx.util.rss.RssTransport();
        tZero.profile = "plain";
        tZero.zeroRtt = Boolean.TRUE;
        assertNotNull(tZero.validationError(null), "plain + zeroRtt=true must be rejected");

        org.rx.util.rss.RssTransport tWeak = new org.rx.util.rss.RssTransport();
        tWeak.profile = "weak";
        tWeak.protocol = "native";
        tWeak.zeroRtt = Boolean.TRUE;
        assertNull(tWeak.validationError(null), "weak + protocol=native + zeroRtt=true must be valid");
    }
}
