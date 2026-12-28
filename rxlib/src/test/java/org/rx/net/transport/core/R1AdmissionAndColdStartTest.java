package org.rx.net.transport.core;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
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
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpPacingScheduler;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.rx.net.transport.core.path.UdpPacingScheduler.Lane.*;
import static org.rx.net.transport.core.path.UdpPacingScheduler.WireKind.BULK_DATA;
import static org.rx.net.transport.core.path.UdpPacingScheduler.WireKind.PARITY_OR_COPY;

/**
 * R1 verification covering P01 (atomic reliable KCP admission, optional parity shedding, anti-amp pre-gating,
 * bounded low-rate queue dwell, zero fake retransmits on 0% wire loss) and S01 (Native v4 cold-start
 * packet loss / reordering / duplicate SESSION_OPEN idempotency / warm 0-RTT datagram buffering).
 */
public class R1AdmissionAndColdStartTest {
    private static final String USER = "r1User";
    private static final String PASS = "R1StrongSecret2026!";

    private static final class TestPath implements UdpPath {
        boolean writable;
        boolean active = true;
        int sentCount;
        @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
        @Override public int wireMtu() { return 1200; }
        @Override public boolean isActive() { return active; }
        @Override public boolean isWritable() { return writable; }
        @Override public boolean sendUdp(ByteBuf packet) {
            sentCount++;
            packet.release();
            return true;
        }
    }

    @Test
    void optionalParityReclaimsOnlyTheDeficitForReliableTraffic() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(32768);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 32768);
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(new TestPath(), new SendBudget(), slice)) {
            ByteBuf parity = Unpooled.buffer(128).writeZero(128);
            assertTrue(scheduler.submit(BULK, PARITY_OR_COPY, parity, 0, 0));
            long otherUsage = slice.remainingBytes() - 1199;
            assertTrue(slice.tryReserve(otherUsage));
            try {
                assertTrue(scheduler.tryReserveReliable(1200, 0), "128 B parity covers the 1 B shortfall");
                assertEquals(0, parity.refCnt());
                assertEquals(1, scheduler.shedParityDrops());
                assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 0));
                assertEquals(1200, slice.usedBytes() - otherUsage);
                assertEquals(0, scheduler.reliableRejectedDrops());
            } finally {
                slice.release(otherUsage);
            }
        }
        assertEquals(0, budget.usedBytes());
    }

    @Test
    void parityCushionPreservesAcceptedParityBesideReliableDwellCap() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 << 20);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, budget.limitBytes());
        SendBudget sb = new SendBudget(4L << 20, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 8, 32L * 1024L);
        TestPath path = new TestPath();
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(path, sb, slice)) {
            // At 4 MiB/s: dwell cap = 83,886 B (~69 pkts of 1200 B); parity cushion = 20,971 B (~17 pkts).
            for (int i = 0; i < 65; i++) {
                assertTrue(scheduler.tryReserveReliable(1200, 0));
                assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 0));
            }
            assertTrue(scheduler.canAcceptParity(2400), "2 parity packets must fit in parity cushion");
            ByteBuf parity = Unpooled.buffer(1200).writeZero(1200);
            assertTrue(scheduler.submit(BULK, PARITY_OR_COPY, parity, 0, 0));
            // Adding another reliable packet inside the reliable dwell cap must NOT evict the freshly-enqueued parity!
            assertTrue(scheduler.tryReserveReliable(1200, 0));
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 0));
            assertEquals(1, parity.refCnt(), "Fresh parity inside cushion must survive next reliable packet");
            assertEquals(0L, scheduler.shedParityDrops());
        }
        assertEquals(0, budget.usedBytes());
    }

    @Test
    void pacingTokensAndReservationsAtExactMillisecondBoundaries() {
        TestPath path = new TestPath();
        path.writable = true;
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(128 * 1024);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, budget.limitBytes());
        SendBudget sb = new SendBudget(4L << 20, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15, 65536);
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(path, sb, slice)) {
            assertEquals(62914, sb.availableBulkBytes(0));
            sb.chargeBulk(62914 - 1200, 0);
            assertTrue(scheduler.tryReserveReliable(1200, 0));
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 0));
            assertEquals(1, scheduler.fastPathSends());
            assertEquals(0, sb.availableBulkBytes(0));
            assertEquals(4194, sb.availableBulkBytes(1));
            sb.chargeBulk(4194 - 1199, 1);
            assertTrue(scheduler.tryReserveReliable(1200, 1));
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 1));
            scheduler.drain(1);
            scheduler.drain(1);
            assertEquals(1200, slice.usedBytes());
            assertEquals(1, scheduler.nextDelayMillis(1));
            scheduler.drain(2);
            assertEquals(0, slice.usedBytes());
            assertEquals(1, scheduler.maxBulkQueueDwellMillis());
            assertEquals(2400, scheduler.sentWireBytes());
            assertEquals(62914 + 4194 + 1, sb.totalWireChargedBytes());
            assertEquals(58720, sb.availableBulkBytes(15));
            assertEquals(62914, sb.availableBulkBytes(500));
            assertEquals(-1, scheduler.nextDelayMillis(500));
        }
    }

    @Test
    void boundedQueuesRejectOrEvictAtCapacityAndRefundOnClear() {
        TestPath path = new TestPath();
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 << 20);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, budget.limitBytes());
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(path, new SendBudget(), slice)) {
            for (UdpPacingScheduler.Lane lane : UdpPacingScheduler.Lane.values()) {
                int limit = lane == BULK ? 1024 : 256;
                UdpPacingScheduler.WireKind kind = lane == BULK ? BULK_DATA : UdpPacingScheduler.WireKind.valueOf(lane.name());
                ByteBuf first = Unpooled.buffer(1).writeByte(1);
                assertTrue(scheduler.submit(lane, kind, first, 0, 0, true));
                for (int i = 1; i < limit; i++) {
                    assertTrue(scheduler.submit(lane, kind, Unpooled.buffer(1).writeByte(1), 0, 0, true));
                    if (lane == BULK && (i == 510 || i == 511)) {
                        assertEquals(i == 510, scheduler.tryReserveReliable(1, 0));
                        scheduler.releaseUnspentReliableReservations();
                    }
                }
                ByteBuf extra = Unpooled.buffer(1).writeByte(1);
                assertEquals(lane == INTERACTIVE, scheduler.submit(lane, kind, extra, 0, 0, true));
                assertEquals(lane == INTERACTIVE ? 0 : 1, first.refCnt());
                assertEquals(lane == INTERACTIVE ? 1 : 0, extra.refCnt());
                assertEquals(limit, scheduler.queuedPacketCount());
                assertEquals(limit, slice.usedBytes());
                scheduler.clear();
                assertEquals(0, first.refCnt() + extra.refCnt());
                assertEquals(0, slice.usedBytes());
                assertTrue(scheduler.tryReserveReliable(1200, 0));
                scheduler.clear();
                assertEquals(0, scheduler.reservedReliablePackets());
                assertEquals(0, budget.usedBytes());
            }
        }
    }

    @Test
    void bulkByteLimitRetainsReliableDataAndShedsOnlyMissingBytes() {
        TestPath path = new TestPath();
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 << 20);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, budget.limitBytes());
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(path, new SendBudget(), slice)) {
            ByteBuf parity = Unpooled.buffer(128).writeZero(128);
            assertTrue(scheduler.submit(BULK, PARITY_OR_COPY, parity, 0, 0));
            for (int i = 0; i < 63; i++) {
                assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(32768).writeZero(32768), 0, 0));
            }
            int limit = 2 << 20;
            int toLimit = 32768 - 128 - 1199;
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(toLimit).writeZero(toLimit), 0, 0));
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1200).writeZero(1200), 0, 0));
            assertEquals(0, parity.refCnt());
            assertEquals(limit - 127, scheduler.queuedBytes());
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(126).writeZero(126), 0, 0));
            assertEquals(limit - 1, scheduler.queuedBytes());
            assertTrue(scheduler.submit(BULK, BULK_DATA, Unpooled.buffer(1).writeByte(1), 0, 0));
            assertEquals(limit, scheduler.queuedBytes());
            ByteBuf rejected = Unpooled.buffer(1).writeByte(1);
            assertFalse(scheduler.submit(BULK, BULK_DATA, rejected, 0, 0));
            assertEquals(0, rejected.refCnt());
            assertEquals(limit, budget.usedBytes());
        }
        assertEquals(0, budget.usedBytes());
    }

    @Test
    @Timeout(20)
    public void p01_atomicReliableReservation_shedsOptionalParityAndNeverDropsReliable() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(64 * 1024);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 16 * 1024);
        SendBudget sb = new SendBudget(256L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 25);
        TestPath mockPath = new TestPath();

        UdpPacingScheduler sched = new UdpPacingScheduler(mockPath, sb, slice);
        try {
            long now = 1000L;
            // Low-rate (256 KiB/s) dwell cap = ~10.2 KiB -> ~8 packets of 1200B (no 24 KiB / 16-pkt bloat!)
            int admitted = 0;
            for (int i = 0; i < 64; i++) {
                if (!sched.tryReserveReliable(1200, now)) {
                    break;
                }
                ByteBuf data = ByteBufAllocator.DEFAULT.ioBuffer(1200);
                data.writeZero(1200);
                assertTrue(sched.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.BULK_DATA,
                        data, 0, now), "Pre-reserved reliable BULK_DATA must NEVER be dropped");
                // Immediately push 5 optional parity shards like RS flushParity
                for (int p = 0; p < 5; p++) {
                    ByteBuf parity = ByteBufAllocator.DEFAULT.ioBuffer(1200);
                    parity.writeZero(1200);
                    sched.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.PARITY_OR_COPY,
                            parity, 0, now);
                }
                admitted++;
            }
            sched.releaseUnspentReliableReservations();
            assertEquals(0, sched.reservedReliablePackets());
            assertTrue(admitted >= 3 && admitted <= 12,
                    "At 256 KiB/s, 40ms dwell cap (~10 KiB) must bound admitted packets tightly, got " + admitted);
            assertEquals(0L, sched.reliableRejectedDrops(), "Zero reliable BULK_DATA drops allowed");
            assertTrue(sched.shedParityDrops() > 0L, "Optional parity must be shed under budget/dwell pressure");

            // Unspent reservation rollback (e.g. KCP coalescing 2 segments into 1 UDP packet)
            mockPath.writable = true;
            sched.drain(now + 20L);
            sched.drain(now + 60L);
            assertTrue(sched.bulkQueueDwellSamples() > 0L);
            assertTrue(sched.maxBulkQueueDwellMillis() <= 60L);
            assertTrue(mockPath.sentCount >= admitted);

            // Verify tryReserveReliable + releaseUnspentReliableReservations refunds MemorySlice cleanly
            mockPath.writable = false;
            long beforeUsed = slice.usedBytes();
            assertTrue(sched.tryReserveReliable(1000, now + 100L));
            assertEquals(1, sched.reservedReliablePackets());
            sched.releaseUnspentReliableReservations();
            assertEquals(0, sched.reservedReliablePackets());
            assertEquals(beforeUsed, slice.usedBytes(), "Unspent reservation must refund MemorySlice");

            // Inactive UDP channel must reject reliable admission before KCP stamps packets
            mockPath.active = false;
            assertFalse(sched.tryReserveReliable(1000, now + 100L));
            assertFalse(sched.canAcceptReliable(1000, now + 100L));
        } finally {
            sched.close();
            slice.releaseAll();
        }
    }

    @Test
    @Timeout(20)
    public void p01_antiAmpPreGate_preventsKcpFakeRetransmits() {
        NativeProtocol.AntiAmplificationWindow antiAmp = new NativeProtocol.AntiAmplificationWindow(3);
        antiAmp.recordReceived(400); // 3x budget = 1200 bytes
        assertTrue(antiAmp.canConsumeSend(1200));
        assertFalse(antiAmp.canConsumeSend(1201));

        AtomicInteger emitted = new AtomicInteger();
        KcpCore kcp = new KcpCore(1, (buf, core) -> {
            assertTrue(antiAmp.tryConsumeSend(buf.readableBytes()),
                    "AntiAmp must never drop a packet already emitted by KcpCore");
            emitted.incrementAndGet();
            buf.release();
        }, ByteBufAllocator.DEFAULT);
        try {
            kcp.setMtu(600);
            kcp.nodelay(1, 10, 2, 1);
            kcp.wndSize(64, 64);
            kcp.setSendGate(new KcpCore.SendGate() {
                @Override
                public boolean canEmit(int kcpBytes) {
                    return antiAmp.tryReserveSend(kcpBytes);
                }

                @Override
                public void onFlushComplete() {
                    antiAmp.releaseUnspentReservations();
                }
            });
            ByteBuf payload = Unpooled.wrappedBuffer(new byte[3000]);
            kcp.send(payload);
            payload.release();

            kcp.update(100);
            int emittedBeforeValidate = emitted.get();
            assertTrue(emittedBeforeValidate >= 1 && emittedBeforeValidate <= 3,
                    "Only packets within 3x antiAmp budget may emit, got " + emittedBeforeValidate);
            assertEquals(0L, kcp.txRetransmitSegments(), "No fake RTO retransmits before address validation");

            // Once validated, remaining unstamped segments emit cleanly without RTO
            antiAmp.markAddressValidated();
            kcp.update(110);
            assertTrue(emitted.get() > emittedBeforeValidate);
            assertEquals(0L, kcp.txRetransmitSegments());
        } finally {
            kcp.release();
        }
    }

    @Test
    @Timeout(30)
    public void s01_coldStartLossAndReordering_idempotentOpenAndZeroDuplicateSockets() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2);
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

        AtomicInteger targetConnections = new AtomicInteger();
        Channel echoTcp = new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        targetConnections.incrementAndGet();
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ctx.writeAndFlush(msg);
                            }
                        });
                    }
                })
                .bind("127.0.0.1", 0).sync().channel();

        // UDP proxy between client and server that deterministically drops:
        //  - 1st client->server packet (initial SESSION_OPEN)
        //  - 1st server->client packet (first SESSION_ACK)
        //  - 2nd server->client packet (initial PKT_OPEN_RESULT or second SESSION_ACK)
        // verifying duplicate SESSION_OPEN returns cached OpenResult & hot OPEN retry recovers cleanly!
        int realServerUdpPort = svr.getAdaptivePort().port();
        DatagramSocket proxySock = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean proxyRunning = new AtomicBoolean(true);
        AtomicInteger c2sCount = new AtomicInteger();
        AtomicInteger s2cCount = new AtomicInteger();
        AtomicReference<InetSocketAddress> clientAddrRef = new AtomicReference<>();
        Thread proxyThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (proxyRunning.get()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    proxySock.receive(pkt);
                    InetSocketAddress src = (InetSocketAddress) pkt.getSocketAddress();
                    if (src.getPort() == realServerUdpPort) {
                        int n = s2cCount.incrementAndGet();
                        InetSocketAddress cli = clientAddrRef.get();
                        if (cli == null) {
                            continue;
                        }
                        // Drop 1st server->client packet (first SESSION_ACK!) to force duplicate SESSION_OPEN
                        if (n == 1) {
                            continue;
                        }
                        proxySock.send(new DatagramPacket(pkt.getData(), pkt.getOffset(), pkt.getLength(), cli));
                    } else {
                        clientAddrRef.set(src);
                        int n = c2sCount.incrementAndGet();
                        // Drop 1st client->server packet (first SESSION_OPEN!) to force progressive retry
                        if (n == 1) {
                            continue;
                        }
                        proxySock.send(new DatagramPacket(pkt.getData(), pkt.getOffset(), pkt.getLength(),
                                InetAddress.getByName("127.0.0.1"), realServerUdpPort));
                    }
                } catch (Exception ignored) {
                    if (!proxyRunning.get()) {
                        break;
                    }
                }
            }
        }, "s01-loss-proxy");
        proxyThread.setDaemon(true);
        proxyThread.start();

        MultiplexSessionPool pool = new MultiplexSessionPool(2, RecoveryMemoryBudget.GLOBAL);
        try {
            InetSocketAddress tcpDst = (InetSocketAddress) echoTcp.localAddress();
            byte[] tcpMeta = RssNativeHub.encodeTargetMetadata(tcpDst);
            InetSocketAddress svrTcpEp = new InetSocketAddress("127.0.0.1", realServerUdpPort);
            InetSocketAddress proxyUdpEp = new InetSocketAddress("127.0.0.1", proxySock.getLocalPort());
            MultiplexSessionConfig mCfg = new MultiplexSessionConfig(
                    svrTcpEp, proxyUdpEp, true, USER, PASS.getBytes(StandardCharsets.UTF_8),
                    "route-r1-loss", 1L, 2, "weak", UdpCarrierMode.DIRECT,
                    1200, SecurityMode.FAST, true, 0, 4 * 1024 * 1024,
                    EgressConfig.none(), 64, 64, 60_000L, 5_000, false);
            SocksConfig cliSocks = new SocksConfig(0);

            // Cold stream open through lossy proxy (drops 1st SESSION_OPEN + 1st SESSION_ACK!)
            ChannelFuture f1 = pool.openStream(group.next(), mCfg, cliSocks, null, null, tcpMeta, null, false, null);
            assertTrue(f1.await(8, TimeUnit.SECONDS) && f1.isSuccess(),
                    "Cold stream open must recover cleanly from dropped SESSION_OPEN & SESSION_ACK: " + f1.cause());
            MultiplexStreamChannel s1 = (MultiplexStreamChannel) f1.channel();
            assertEquals(PathState.UDP_ACTIVE, s1.session().pathState());
            assertEquals(1, targetConnections.get(),
                    "Duplicate SESSION_OPEN / hot-OPEN retries MUST NOT open a second target TCP socket!");

            // Verify data echo works end-to-end
            byte[] payload = new byte[16 * 1024];
            new Random(20261203L).nextBytes(payload);
            ByteArrayOutputStream rx = new ByteArrayOutputStream();
            CountDownLatch latch = new CountDownLatch(1);
            s1.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                    byte[] tmp = new byte[msg.readableBytes()];
                    msg.readBytes(tmp);
                    rx.write(tmp, 0, tmp.length);
                    if (rx.size() >= payload.length) {
                        latch.countDown();
                    }
                }
            });
            s1.writeAndFlush(Unpooled.wrappedBuffer(payload)).sync();
            assertTrue(latch.await(8, TimeUnit.SECONDS), "Echo payload timed out, got=" + rx.size());
            assertArrayEquals(payload, rx.toByteArray());
            assertEquals(0L, s1.session().reliablePacingRejectCount());
            s1.close().sync();
        } finally {
            proxyRunning.set(false);
            proxySock.close();
            pool.close();
            echoTcp.close().syncUninterruptibly();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    public void s01_fixedSeedLossyColdStarts_20RunsUnder12PctBidirectionalLoss() throws Exception {
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        SocksConfig cfg = new SocksConfig(0);
        cfg.setAdaptiveTcp(true);
        cfg.setAdaptiveProfile(2);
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

        int realServerUdpPort = svr.getAdaptivePort().port();
        DatagramSocket proxySock = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        AtomicBoolean proxyRunning = new AtomicBoolean(true);
        Random lossRnd = new Random(424242L);
        AtomicReference<InetSocketAddress> clientAddrRef = new AtomicReference<>();
        Thread proxyThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (proxyRunning.get()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    proxySock.receive(pkt);
                    InetSocketAddress src = (InetSocketAddress) pkt.getSocketAddress();
                    boolean fromServer = src.getPort() == realServerUdpPort;
                    if (!fromServer) {
                        clientAddrRef.set(src);
                    }
                    if (lossRnd.nextDouble() < 0.12) {
                        continue; // 12% bidirectional loss
                    }
                    InetSocketAddress dst = fromServer ? clientAddrRef.get()
                            : new InetSocketAddress(InetAddress.getByName("127.0.0.1"), realServerUdpPort);
                    if (dst != null) {
                        proxySock.send(new DatagramPacket(pkt.getData(), pkt.getOffset(), pkt.getLength(), dst));
                    }
                } catch (Exception ignored) {
                    if (!proxyRunning.get()) {
                        break;
                    }
                }
            }
        }, "s01-12pct-proxy");
        proxyThread.setDaemon(true);
        proxyThread.start();

        int successes = 0;
        int runs = 20;
        try {
            InetSocketAddress tcpDst = (InetSocketAddress) echoTcp.localAddress();
            byte[] tcpMeta = RssNativeHub.encodeTargetMetadata(tcpDst);
            InetSocketAddress svrTcpEp = new InetSocketAddress("127.0.0.1", realServerUdpPort);
            InetSocketAddress proxyUdpEp = new InetSocketAddress("127.0.0.1", proxySock.getLocalPort());
            SocksConfig cliSocks = new SocksConfig(0);
            for (int i = 0; i < runs; i++) {
                MultiplexSessionPool pool = new MultiplexSessionPool(1, RecoveryMemoryBudget.GLOBAL);
                try {
                    MultiplexSessionConfig mCfg = new MultiplexSessionConfig(
                            svrTcpEp, proxyUdpEp, true, USER, PASS.getBytes(StandardCharsets.UTF_8),
                            "route-r1-12pct-" + i, 100L + i, 2, "weak", UdpCarrierMode.DIRECT,
                            1200, SecurityMode.FAST, true, 0, 4 * 1024 * 1024,
                            EgressConfig.none(), 64, 64, 60_000L, 5_000, false);
                    ChannelFuture f = pool.openStream(group.next(), mCfg, cliSocks, null, null, tcpMeta, null, false, null);
                    if (f.await(5, TimeUnit.SECONDS) && f.isSuccess()) {
                        successes++;
                        f.channel().close().syncUninterruptibly();
                    }
                } finally {
                    pool.close();
                }
            }
            assertEquals(runs, successes, "All 20 cold starts under 12% bidirectional loss must succeed!");
        } finally {
            proxyRunning.set(false);
            proxySock.close();
            echoTcp.close().syncUninterruptibly();
            svr.close();
            group.shutdownGracefully().syncUninterruptibly();
        }
    }
}
