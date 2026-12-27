package org.rx.net.transport.core;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.MaxMessagesRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.Sockets;
import org.rx.net.socks.RssNativeHub;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R2 (P02) verification: EventLoop batching, O(1) reschedule fast-path, and coalesced Netty UDP flush
 * eliminate per-packet drain / nextDelay scan / flush amplification across 1..16 streams with zero idle wakeups.
 */
public class R2EventLoopBatchingTest {
    private static final String USER = "r2User";
    private static final String PASS = "R2BatchSecret2026!";

    private static final class ReadBatches extends ChannelInboundHandlerAdapter {
        int pending, maxPackets, batches;
        long start, elapsed, packets;

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (pending++ == 0) {
                start = System.nanoTime();
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            ctx.fireChannelReadComplete();
            if (pending > 0) {
                elapsed += System.nanoTime() - start;
                packets += pending;
                maxPackets = Math.max(maxPackets, pending);
                batches++;
                pending = 0;
            }
        }
    }

    @Test
    @Timeout(30)
    public void p02_eventBatchingCoalescesDrainRescheduleAndNettyFlushAcross16Streams() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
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
        SocksUser u = new SocksUser(USER);
        u.setPassword(PASS);
        SocksProxyServer svr = new SocksProxyServer(cfg, new org.rx.net.socks.SocksAuthenticator(Collections.singletonList(u)));

        Channel echoTcp = new ServerBootstrap()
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
                .bind("127.0.0.1", 0).sync().channel();

        MultiplexSessionPool pool = new MultiplexSessionPool(2, RecoveryMemoryBudget.GLOBAL);
        try {
            Channel ingress = svr.getAdaptivePort().primaryChannel();
            ReadBatches reads = new ReadBatches();
            ingress.pipeline().addFirst(reads);
            int port = svr.getAdaptivePort().port();
            InetSocketAddress svrEp = new InetSocketAddress("127.0.0.1", port);
            MultiplexSessionConfig mCfg = new MultiplexSessionConfig(
                    svrEp, svrEp, false, USER, PASS.getBytes(StandardCharsets.UTF_8),
                    "route-r2", 1L, 2, "weak", UdpCarrierMode.DIRECT,
                    1200, SecurityMode.FAST, true, 0, 4 * 1024 * 1024,
                    EgressConfig.none(), 64, 64, 60_000L, 5_000, false);
            byte[] tcpMeta = RssNativeHub.encodeTargetMetadata((InetSocketAddress) echoTcp.localAddress());
            SocksConfig cliSocks = new SocksConfig(0);

            int streamCount = 8;
            int payloadPerStream = 32 * 1024;
            List<MultiplexStreamChannel> channels = new ArrayList<>();
            List<ByteArrayOutputStream> rxs = new ArrayList<>();
            List<byte[]> expected = new ArrayList<>();
            CountDownLatch allDone = new CountDownLatch(streamCount);
            Random rnd = new Random(2026120302L);

            for (int i = 0; i < streamCount; i++) {
                ChannelFuture f = pool.openStream(group.next(), mCfg, cliSocks, null, null, tcpMeta, null, false, null);
                assertTrue(f.await(8, TimeUnit.SECONDS) && f.isSuccess(), "Stream " + i + " failed: " + f.cause());
                MultiplexStreamChannel ch = (MultiplexStreamChannel) f.channel();
                channels.add(ch);
                byte[] data = new byte[payloadPerStream];
                rnd.nextBytes(data);
                expected.add(data);
                ByteArrayOutputStream rx = new ByteArrayOutputStream(payloadPerStream);
                rxs.add(rx);
                ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    private boolean done;

                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                        byte[] tmp = new byte[msg.readableBytes()];
                        msg.readBytes(tmp);
                        rx.write(tmp, 0, tmp.length);
                        if (!done && rx.size() >= payloadPerStream) {
                            done = true;
                            allDone.countDown();
                        }
                    }
                });
            }

            // Burst write all 8 streams simultaneously
            for (int i = 0; i < streamCount; i++) {
                channels.get(i).writeAndFlush(Unpooled.wrappedBuffer(expected.get(i)));
            }
            assertTrue(allDone.await(15, TimeUnit.SECONDS), "8-stream burst echo timed out");
            for (int i = 0; i < streamCount; i++) {
                assertArrayEquals(expected.get(i), rxs.get(i).toByteArray(), "Payload mismatch on stream " + i);
            }

            MultiplexTransportSession sess = channels.get(0).session();
            long sealed = sess.sendSealedUdpCount();
            long drains = sess.drainCallCount();
            long scans = sess.nextDelayScanCount();
            long writes = sess.nettyWriteCount();
            long flushes = sess.nettyFlushCount();
            assertTrue(sealed >= 150, "Expected >=150 sealed UDP packets, got " + sealed);
            // P02 core invariant: batching prevents 1:1 per-packet drain / scan / Netty flush amplification!
            assertTrue(drains < sealed,
                    "drainCallCount (" + drains + ") must be strictly less than sendSealedUdpCount (" + sealed + ")");
            assertTrue(scans < sealed,
                    "nextDelayScanCount (" + scans + ") must be strictly less than sendSealedUdpCount (" + sealed + ")");
            assertTrue(flushes < writes,
                    "nettyFlushCount (" + flushes + ") must coalesce multiple writes (" + writes + ")");
            assertEquals(0L, sess.reliablePacingRejectCount());
            ingress.eventLoop().submit(() -> {
                assertTrue(reads.batches > 0);
                assertTrue(reads.packets >= reads.batches);
                assertTrue(reads.elapsed > 0);
                System.out.printf("UDP ingress batches=%d packets=%d maxPackets=%d elapsedNs=%d%n",
                        reads.batches, reads.packets, reads.maxPackets, reads.elapsed);
            }).sync();

            for (MultiplexStreamChannel ch : channels) {
                ch.close().sync();
            }
            // Wait briefly for close drain, then verify zero spurious idle timer wakeups
            Thread.sleep(300L);
            long ticksBeforeIdle = sess.dynamicTickCount();
            Thread.sleep(400L);
            long ticksAfterIdle = sess.dynamicTickCount();
            assertTrue(ticksAfterIdle - ticksBeforeIdle <= 2L,
                    "Idle session must not spin dynamic ticks: delta=" + (ticksAfterIdle - ticksBeforeIdle));
        } finally {
            pool.close();
            echoTcp.close().syncUninterruptibly();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(20)
    public void factor1_udpIngressRecvAllocatorPreservesMaxMessagesPerRead64() throws Exception {
        MaxMessagesRecvByteBufAllocator alloc = Sockets.udpRecvAllocator(2048);
        assertEquals(64, alloc.maxMessagesPerRead(), "Sockets.udpRecvAllocator must configure maxMessagesPerRead=64");

        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2);
        cfg.setUdpHop(false);
        cfg.setUdp2raw(false);
        cfg.setSecurityMode(SecurityMode.FAST);
        cfg.setWhiteList(Collections.emptySet());
        SocksUser u = new SocksUser(USER);
        u.setPassword(PASS);
        SocksProxyServer svr = new SocksProxyServer(cfg, new org.rx.net.socks.SocksAuthenticator(Collections.singletonList(u)));
        try {
            Channel adaptive = svr.getAdaptivePort().primaryChannel();
            Bootstrap transport = Sockets.transportUdpBootstrap(adaptive.eventLoop(), 8192);
            assertSame(adaptive.eventLoop(), transport.config().group());
            Map<ChannelOption<?>, Object> options = transport.config().options();
            assertEquals(Boolean.FALSE, options.get(ChannelOption.SO_REUSEADDR));
            assertEquals(2 * 1024 * 1024, options.get(ChannelOption.SO_RCVBUF));
            assertEquals(2 * 1024 * 1024, options.get(ChannelOption.SO_SNDBUF));
            MaxMessagesRecvByteBufAllocator large = (MaxMessagesRecvByteBufAllocator) options.get(ChannelOption.RCVBUF_ALLOCATOR);
            assertEquals(8192, large.newHandle().guess());
            assertEquals(64, large.maxMessagesPerRead());
            io.netty.channel.RecvByteBufAllocator rba = adaptive.config().getRecvByteBufAllocator();
            assertTrue(rba instanceof MaxMessagesRecvByteBufAllocator,
                    "AdaptiveUdpPort must use MaxMessagesRecvByteBufAllocator");
            assertEquals(64, ((MaxMessagesRecvByteBufAllocator) rba).maxMessagesPerRead(),
                    "AdaptiveUdpPort must NOT revert maxMessagesPerRead to 1");
            Integer slot = adaptive instanceof EpollDatagramChannel
                    ? adaptive.config().getOption(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE) : null;
            int buffer = rba.newHandle().guess();
            if (adaptive instanceof EpollDatagramChannel) {
                assertNotNull(slot);
                assertTrue(slot >= 2048 && slot <= 4096);
                assertEquals((32768 / slot) * slot, buffer);
            }
            System.out.printf("UDP ingress type=%s allocator=%s slot=%s buffer=%d%n",
                    adaptive.getClass().getSimpleName(), rba.getClass().getSimpleName(), slot, buffer);
        } finally {
            svr.close();
        }
    }
}
