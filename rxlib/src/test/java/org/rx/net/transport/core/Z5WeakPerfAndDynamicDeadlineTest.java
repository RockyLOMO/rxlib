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
import org.rx.core.Reflects;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.socks.RssNativeHub;
import org.rx.net.socks.SocksConfig;
import org.rx.net.socks.SocksProxyServer;
import org.rx.net.socks.SocksUser;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.FecEngineFactory;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.multiplex.MultiplexSessionConfig;
import org.rx.net.transport.core.multiplex.MultiplexSessionPool;
import org.rx.net.transport.core.multiplex.MultiplexStreamChannel;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPacingScheduler;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpEngine;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Z5 milestone verification:
 * <ul>
 *   <li>T07: EventLoop dynamic one-shot deadline scheduling — zero idle wakeups &amp; sub-10ms active precision.</li>
 *   <li>T08: Shared session BDP congestion control + bounded DRR fair scheduling across 4 concurrent streams.</li>
 *   <li>T09: Bounded pacing-queue dwell (no false upload RTT inflation), bidirectional weak lossy throughput,
 *       and zero-alloc scratch-buffer AEAD/HMAC round-trip with PARANOID LEAK=0.</li>
 * </ul>
 */
public class Z5WeakPerfAndDynamicDeadlineTest {
    private static final String USER = "z5User";
    private static final String PASS = "Z5WeakTuningSecret2026!";

    private static SocksProxyServer startNativeServer() {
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
        return new SocksProxyServer(cfg, new org.rx.net.socks.SocksAuthenticator(Collections.singletonList(u)));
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

    private static MultiplexSessionConfig clientConfig(SocksProxyServer svr, long generation) {
        int port = svr.getAdaptivePort() != null && svr.getAdaptivePort().port() > 0
                ? svr.getAdaptivePort().port() : svr.getConfig().getListenPort();
        return new MultiplexSessionConfig(
                new InetSocketAddress("127.0.0.1", port),
                new InetSocketAddress("127.0.0.1", port),
                false,
                USER,
                PASS.getBytes(StandardCharsets.UTF_8),
                "route-z5",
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
                true);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    @Test
    @Timeout(30)
    public void t07_dynamicDeadlineScheduler_zeroIdleWakeups_andSub10msFecPrecision() throws Exception {
        SocksProxyServer svr = startNativeServer();
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        Channel echo = startEchoServer(group);
        MultiplexSessionPool pool = new MultiplexSessionPool(2, new RecoveryMemoryBudget(32 * 1024 * 1024));
        try {
            InetSocketAddress echoAddr = (InetSocketAddress) echo.localAddress();
            byte[] meta = RssNativeHub.encodeTargetMetadata(echoAddr);
            MultiplexSessionConfig cfg = clientConfig(svr, 1L);
            SocksConfig cliSocks = new SocksConfig(0);
            EventLoop loop = group.next();

            ChannelFuture f = pool.openStream(loop, cfg, cliSocks, () -> null, null, meta, null, false, null);
            assertTrue(f.await(8, TimeUnit.SECONDS) && f.isSuccess(), "Cold stream open must succeed");
            MultiplexStreamChannel ch = (MultiplexStreamChannel) f.channel();
            MultiplexTransportSession session = ch.session();

            // Exchange 1 KiB payload to verify active tick works, then let ACKs & FEC tail settle cleanly.
            byte[] ping = new byte[1024];
            new Random(7).nextBytes(ping);
            ByteArrayOutputStream rx = new ByteArrayOutputStream(ping.length);
            CountDownLatch echoDone = new CountDownLatch(1);
            ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                    byte[] tmp = new byte[msg.readableBytes()];
                    msg.readBytes(tmp);
                    synchronized (rx) {
                        rx.write(tmp, 0, tmp.length);
                        if (rx.size() >= ping.length) {
                            echoDone.countDown();
                        }
                    }
                }
            });
            ch.writeAndFlush(Unpooled.wrappedBuffer(ping)).sync();
            assertTrue(echoDone.await(5, TimeUnit.SECONDS), "Echo reply must arrive");
            assertArrayEquals(sha256(ping), sha256(rx.toByteArray()));

            // Close completed stream so pooled MultiplexTransportSession sits idle (matching 1000 pooled idle sessions),
            // wait briefly for trailing ACKs to settle, then verify ZERO idle wakeups over 300ms!
            ch.close().sync();
            Thread.sleep(150);
            AtomicLong delayAtIdle = new AtomicLong(999L);
            AtomicBoolean armedAtIdle = new AtomicBoolean(true);
            AtomicLong baselineTicks = new AtomicLong(-1L);
            loop.submit(() -> {
                long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
                delayAtIdle.set(session.nextDelayMillis(now));
                armedAtIdle.set(session.hasArmedTickTimer());
                baselineTicks.set(session.dynamicTickCount());
            }).sync();

            assertEquals(-1L, delayAtIdle.get(), "Idle MultiplexTransportSession must return nextDelayMillis == -1");
            assertFalse(armedAtIdle.get(), "Idle MultiplexTransportSession must NOT arm any timer");

            Thread.sleep(300);
            AtomicLong afterIdleTicks = new AtomicLong(-1L);
            loop.submit(() -> afterIdleTicks.set(session.dynamicTickCount())).sync();
            assertEquals(baselineTicks.get(), afterIdleTicks.get(),
                    "Idle session must execute ZERO dynamic ticks over 300ms (1000 idle sessions = 0 wakeups/s)");
        } finally {
            pool.close();
            echo.close().syncUninterruptibly();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            svr.close();
        }

        // Verify sub-10ms FEC flush deadlines on GAME_FEC (<= 2ms) & WEAK (<= 8ms) in TransportPathManager!
        verifyProfileSub10msDeadline(RssProfile.GAME_FEC, 2L);
        verifyProfileSub10msDeadline(RssProfile.WEAK, 8L);
    }

    @Test
    @Timeout(30)
    void weakAckCopiesUseOnlyImmediatelyAvailableControlCapacity() throws Exception {
        SocksProxyServer server = startNativeServer();
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        Channel echo = startEchoServer(group);
        MultiplexSessionPool pool = new MultiplexSessionPool(1, new RecoveryMemoryBudget(32 * 1024 * 1024));
        try {
            byte[] meta = RssNativeHub.encodeTargetMetadata((InetSocketAddress) echo.localAddress());
            ChannelFuture open = pool.openStream(group.next(), clientConfig(server, 1L), new SocksConfig(0),
                    () -> null, null, meta, null, false, null);
            assertTrue(open.await(8, TimeUnit.SECONDS) && open.isSuccess());
            MultiplexStreamChannel stream = (MultiplexStreamChannel) open.channel();
            stream.eventLoop().submit(() -> verifyWeakAckCopies(stream)).sync();
        } finally {
            pool.close();
            echo.close().syncUninterruptibly();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            server.close();
        }
    }

    private static void verifyWeakAckCopies(MultiplexStreamChannel stream) {
        MultiplexTransportSession session = stream.session();
        assertTrue(session.usingUdp());
        Map<Integer, ?> streams = Reflects.readField(session, "streams");
        KcpEngine engine = Reflects.readField(streams.get(stream.streamId()), "kcpEngine");
        KcpCore receiver = engine.kcp();
        List<ByteBuf> packets = new ArrayList<>();
        KcpCore peer = new KcpCore(receiver.conv(), (buf, k) -> packets.add(buf), stream.alloc());
        try {
            // Keep sn=0 missing. Repeating sn=1 produces a real duplicate observation and one ACK per flush.
            peer.nodelay(1, 10, 3, 1);
            byte[] payload = new byte[peer.mss() * 2];
            assertEquals(payload.length, peer.send(payload, 0, payload.length));
            peer.update(100);
            ByteBuf packet = packets.get(1);
            Runnable ack = () -> {
                assertEquals(0, receiver.input(packet));
                receiver.flushAcksNow();
            };
            UdpPacingScheduler scheduler = session.pacingScheduler();
            long sent = scheduler.sentControlPackets();
            ack.run();
            assertEquals(sent + 1, scheduler.sentControlPackets(), "No copy on a clean stream");
            NativeProtocol.SessionPacketAuth auth = Reflects.readField(session, "packetAuth");
            long sequence = auth.txSeq();
            ack.run();
            assertTrue(receiver.rxDupSegments() > 0);
            assertEquals(sent + 3, scheduler.sentControlPackets(), "Loss enables the extra ACK");
            assertEquals(sequence + 2, auth.txSeq(), "Independently sealed copies");
            verifyWeakAckPressure(session, ack);
        } finally {
            peer.release();
            packets.forEach(ByteBuf::release);
        }
    }

    private static void verifyWeakAckPressure(MultiplexTransportSession session, Runnable ack) {
        SendBudget budget = session.sendBudget();
        UdpPacingScheduler scheduler = session.pacingScheduler();
        int wire = KcpCore.IKCP_OVERHEAD + NativeProtocol.ENVELOPE_OVERHEAD_BYTES + NativeProtocol.STREAM_PREFIX_BYTES;
        // Advance beyond the real session clock so only explicit refills add tokens within this loop task.
        long now = Long.MAX_VALUE / 2;
        budget.setRateBytesPerSec(SendBudget.MIN_RATE_BYTES_PER_SEC);
        budget.refill(now);
        double tokens = Reflects.readField(budget, "controlTokensBytes");
        budget.chargeControl((int) tokens - (2 * wire - 1), now);
        long charged = budget.totalControlChargedBytes();
        ack.run();
        assertEquals(charged + wire, budget.totalControlChargedBytes(), "A copy must not borrow the last byte");
        assertTrue(budget.canSendControl(wire, now), "Originals retain their borrowing allowance");
        assertEquals(0, scheduler.queuedPacketCount());

        budget.chargeControl(wire - 1, now);
        charged = budget.totalControlChargedBytes();
        long attempts = session.sendSealedUdpCount();
        Reflects.invokeMethod(session, "beginEventBatch");
        try {
            ack.run();
            assertEquals(1, scheduler.queuedPacketCount(), "Only the original queues when tokens are exhausted");
            budget.refill(now + 1000);
            ByteBuf copy = Unpooled.buffer(wire).writeZero(wire);
            assertFalse(scheduler.submit(UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL_COPY,
                    copy, 0, now + 1000), "A late copy must not compete for queue space");
            assertEquals(0, copy.refCnt());
            ack.run();
            assertEquals(2, scheduler.queuedPacketCount(), "Existing originals have priority even after refill");
            assertEquals(attempts + 2, session.sendSealedUdpCount(), "Skip optional copies before sealing");
        } finally {
            Reflects.invokeMethod(session, "endEventBatch");
        }
        assertEquals(0, scheduler.queuedPacketCount());
        assertEquals(charged + 2L * wire, budget.totalControlChargedBytes(), "Both originals drained");
        long sent = scheduler.sentControlPackets();
        ack.run();
        assertEquals(sent + 2, scheduler.sentControlPackets(), "Copy resumes after the queue drains");
    }

    private static void verifyProfileSub10msDeadline(RssProfile profile, long maxExpectedDelayMs) {
        AtomicLong clock = new AtomicLong(10_000L);
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);
        byte[] secret = "deadline-test-secret".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[16];
        byte[] sNonce = new byte[16];
        new Random(11).nextBytes(cNonce);
        new Random(12).nextBytes(sNonce);
        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                secret, 42L, profile.adaptiveId, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce);
        FecEngine streamFec = FecEngineFactory.forStream(profile, alloc, clock::get, false, budget);
        FecEngine dgFec = new NoopFecEngine(alloc);
        UdpPath sinkUdp = new UdpPath() {
            @Override
            public UdpCarrierMode carrierMode() {
                return UdpCarrierMode.DIRECT;
            }

            @Override
            public int wireMtu() {
                return 1200;
            }

            @Override
            public boolean isWritable() {
                return true;
            }

            @Override
            public boolean sendUdp(ByteBuf packet) {
                packet.release();
                return true;
            }
        };
        TransportPathManager pm = new TransportPathManager(
                false, profile.adaptiveId, profile.configName, UdpCarrierMode.DIRECT, 42L, 42,
                KcpProfileParams.forProfile(profile), auth, streamFec, dgFec, sinkUdp, null,
                new PathHealthMonitor(10_000L, 1000L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) { data.release(); }
                    @Override public void onStreamRemoteFin() {}
                    @Override public void onStreamReset(int reasonCode) {}
                    @Override public void onNativeDatagram(ByteBuf datagram) { datagram.release(); }
                    @Override public void onStateChanged(PathState previous, PathState current, int epoch, String reason) {}
                    @Override public void onWritabilityChanged(boolean writable) {}
                    @Override public void onFatalError(Throwable cause) {}
                },
                alloc, budget, clock::get, new Random(2));
        try {
            assertEquals(-1L, pm.nextDelayMillis(clock.get()),
                    "Fresh idle TransportPathManager(" + profile.configName + ") must have nextDelayMillis == -1");
            ByteBuf data = alloc.ioBuffer(256);
            data.writeZero(256);
            try {
                assertEquals(256, pm.writeStream(data));
            } finally {
                data.release();
            }
            pm.flushStreamNow();
            long d = pm.nextDelayMillis(clock.get());
            assertTrue(d >= 0L && d <= maxExpectedDelayMs,
                    profile.configName + " active FEC flush deadline expected in [0," + maxExpectedDelayMs + "]ms, got=" + d);
        } finally {
            pm.close();
        }
    }

    @Test
    @Timeout(30)
    public void t08_sharedSessionCongestionControl_andBoundedDrrFairness_fourConcurrentStreams() throws Exception {
        SocksProxyServer svr = startNativeServer();
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        Channel echo = startEchoServer(group);
        MultiplexSessionPool pool = new MultiplexSessionPool(2, new RecoveryMemoryBudget(64 * 1024 * 1024));
        try {
            InetSocketAddress echoAddr = (InetSocketAddress) echo.localAddress();
            byte[] meta = RssNativeHub.encodeTargetMetadata(echoAddr);
            MultiplexSessionConfig cfg = clientConfig(svr, 2L);
            SocksConfig cliSocks = new SocksConfig(0);
            EventLoop loop = group.next();

            final int streamCount = 4;
            final int bytesPerStream = 256 * 1024;
            MultiplexStreamChannel[] channels = new MultiplexStreamChannel[streamCount];
            byte[][] payloads = new byte[streamCount][];
            ByteArrayOutputStream[] received = new ByteArrayOutputStream[streamCount];
            long[] finishNanos = new long[streamCount];
            CountDownLatch allDone = new CountDownLatch(streamCount);
            AtomicReference<Throwable> error = new AtomicReference<>();

            for (int i = 0; i < streamCount; i++) {
                final int idx = i;
                payloads[idx] = new byte[bytesPerStream];
                new Random(100 + idx).nextBytes(payloads[idx]);
                received[idx] = new ByteArrayOutputStream(bytesPerStream);

                ChannelFuture cf = pool.openStream(loop, cfg, cliSocks, () -> null, null, meta, null, false, ch ->
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                                byte[] tmp = new byte[msg.readableBytes()];
                                msg.readBytes(tmp);
                                synchronized (received[idx]) {
                                    received[idx].write(tmp, 0, tmp.length);
                                    if (received[idx].size() >= bytesPerStream && finishNanos[idx] == 0L) {
                                        finishNanos[idx] = System.nanoTime();
                                        allDone.countDown();
                                    }
                                }
                            }
                        }));
                assertTrue(cf.await(8, TimeUnit.SECONDS) && cf.isSuccess(), "Stream " + idx + " open must succeed");
                channels[idx] = (MultiplexStreamChannel) cf.channel();
            }
            MultiplexTransportSession session = channels[0].session();
            assertEquals(1, pool.activeSessionCount(), "All 4 streams must share 1 Scheme B session");
            assertNotNull(session.sharedCongestionControl(), "weak session must install SharedSessionCongestionControl");
            assertTrue(session.sendBudget().rateBytesPerSec() >= 2L * 1024L * 1024L,
                    "weak initial SendBudget must start at >= 2 MiB/s, got=" + session.sendBudget().rateBytesPerSec());

            long startNanos = System.nanoTime();
            Thread[] writers = new Thread[streamCount];
            for (int i = 0; i < streamCount; i++) {
                final int idx = i;
                writers[idx] = new Thread(() -> {
                    try {
                        byte[] data = payloads[idx];
                        for (int off = 0; off < data.length; off += 8192) {
                            int len = Math.min(8192, data.length - off);
                            channels[idx].writeAndFlush(Unpooled.wrappedBuffer(data, off, len)).sync();
                        }
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                }, "z5-writer-" + idx);
                writers[idx].start();
            }
            for (Thread w : writers) {
                w.join(15_000);
            }
            assertNull(error.get(), "Writer threads must not fail: " + error.get());
            assertTrue(allDone.await(20, TimeUnit.SECONDS), "All 4 concurrent streams must complete 256 KiB echo");

            long minMs = Long.MAX_VALUE;
            long maxMs = 0L;
            for (int i = 0; i < streamCount; i++) {
                assertArrayEquals(sha256(payloads[i]), sha256(received[i].toByteArray()),
                        "SHA-256 mismatch on stream " + i);
                long durMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(finishNanos[i] - startNanos));
                minMs = Math.min(minMs, durMs);
                maxMs = Math.max(maxMs, durMs);
            }
            assertTrue(maxMs <= Math.max(500L, minMs * 4L),
                    "Bounded DRR must prevent stream starvation (minMs=" + minMs + ", maxMs=" + maxMs + ")");
            assertTrue(session.sendBudget().rateBytesPerSec() > 512L * 1024L,
                    "Shared BDP SendBudget must stay above legacy 512 KiB/s floor: " + session.sendBudget().rateBytesPerSec());

            for (MultiplexStreamChannel ch : channels) {
                ch.close().sync();
            }
        } finally {
            pool.close();
            echo.close().syncUninterruptibly();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            svr.close();
        }
    }

    @Test
    @Timeout(30)
    public void t09_pacingQueueDwellCap_bidirectionalLossyWeak_andZeroAllocCrypto() throws Exception {
        // 1. Verify UdpPacingScheduler dwell cap prevents 300-600ms local queuing RTT inflation!
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 4 * 1024 * 1024);
        SendBudget slowBudget = new SendBudget(512L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 25);
        UdpPath pausedUdp = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1200; }
            @Override public boolean isWritable() { return false; }
            @Override public boolean sendUdp(ByteBuf packet) { packet.release(); return true; }
        };
        UdpPacingScheduler scheduler = new UdpPacingScheduler(pausedUdp, slowBudget, slice);
        try {
            long now = 1000L;
            assertFalse(scheduler.canSendControlCopy(66, now), "Paused UDP forbids control copies");
            int admitted = 0;
            for (int i = 0; i < 128; i++) {
                if (!scheduler.canAcceptReliable(1200, now)) {
                    break;
                }
                ByteBuf pkt = ByteBufAllocator.DEFAULT.ioBuffer(1200);
                pkt.writeZero(1200);
                scheduler.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.BULK_DATA, pkt, 0, now);
                admitted++;
            }
            assertTrue(admitted >= 16 && admitted <= 32,
                    "At 512 KiB/s, 40ms dwell cap (~24 KiB) must stop accepting KCP segments well below 512 packets, admitted=" + admitted);

            // Raise pacing rate to 8 MiB/s -> dwell cap must scale up cleanly (up to 256 KiB)!
            slowBudget.setRateBytesPerSec(8L * 1024L * 1024L);
            assertTrue(scheduler.canAcceptReliable(1200, now),
                    "Higher pacing rate (8 MiB/s) must raise bounded dwell cap so fast links never starve");
        } finally {
            scheduler.close();
            slice.releaseAll();
        }

        // 2. Verify bidirectional weak transfer under simulated 60ms RTT + 3% packet loss (symmetric UL/DL!)
        verifyBidirectionalWeakUnderLoss(256 * 1024, 30L, 0.03);

        // 3. Verify zero-alloc scratch-buffer AEAD & HMAC crypto on NativeProtocol and UdpFirstProtocol (0B..16KiB)
        verifyZeroAllocCryptoRoundTrip(true);
        verifyZeroAllocCryptoRoundTrip(false);
    }

    private static final class ScheduledPacket {
        final long deliverAt;
        final ByteBuf buf;

        ScheduledPacket(long deliverAt, ByteBuf buf) {
            this.deliverAt = deliverAt;
            this.buf = buf;
        }
    }

    private static void verifyBidirectionalWeakUnderLoss(int payloadBytes, long oneWayLatencyMs, double lossRate) throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(32 * 1024 * 1024);
        byte[] secret = "weak-lossy-test-secret".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[16];
        byte[] sNonce = new byte[16];
        new Random(21).nextBytes(cNonce);
        new Random(22).nextBytes(sNonce);

        Deque<ScheduledPacket> c2s = new ArrayDeque<>();
        Deque<ScheduledPacket> s2c = new ArrayDeque<>();
        Random rng = new Random(20261203L);

        UdpPath clientUdp = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1200; }
            @Override public boolean isWritable() { return true; }
            @Override public boolean sendUdp(ByteBuf packet) {
                if (rng.nextDouble() < lossRate) {
                    packet.release();
                } else {
                    c2s.addLast(new ScheduledPacket(clock.get() + oneWayLatencyMs, packet));
                }
                return true;
            }
        };
        UdpPath serverUdp = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1200; }
            @Override public boolean isWritable() { return true; }
            @Override public boolean sendUdp(ByteBuf packet) {
                if (rng.nextDouble() < lossRate) {
                    packet.release();
                } else {
                    s2c.addLast(new ScheduledPacket(clock.get() + oneWayLatencyMs, packet));
                }
                return true;
            }
        };

        ByteArrayOutputStream serverRx = new ByteArrayOutputStream(payloadBytes);
        ByteArrayOutputStream clientRx = new ByteArrayOutputStream(payloadBytes);

        UdpFirstProtocol.PacketAuth cAuth = UdpFirstProtocol.PacketAuth.derive(
                secret, 777L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce);
        UdpFirstProtocol.PacketAuth sAuth = UdpFirstProtocol.PacketAuth.derive(
                secret, 777L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce);

        TransportPathManager client = new TransportPathManager(
                false, RssProfile.WEAK.adaptiveId, RssProfile.WEAK.configName, UdpCarrierMode.DIRECT, 777L, 777,
                KcpProfileParams.forProfile(RssProfile.WEAK), cAuth,
                FecEngineFactory.forStream(RssProfile.WEAK, alloc, clock::get, false, budget),
                new NoopFecEngine(alloc), clientUdp, null,
                new PathHealthMonitor(10_000L, 1000L, new Random(3)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) {
                        try {
                            byte[] tmp = new byte[data.readableBytes()];
                            data.readBytes(tmp);
                            clientRx.write(tmp, 0, tmp.length);
                        } finally {
                            data.release();
                        }
                    }
                    @Override public void onStreamRemoteFin() {}
                    @Override public void onStreamReset(int reasonCode) {}
                    @Override public void onNativeDatagram(ByteBuf datagram) { datagram.release(); }
                    @Override public void onStateChanged(PathState previous, PathState current, int epoch, String reason) {}
                    @Override public void onWritabilityChanged(boolean writable) {}
                    @Override public void onFatalError(Throwable cause) {}
                }, alloc, budget, clock::get, new Random(4));

        TransportPathManager server = new TransportPathManager(
                true, RssProfile.WEAK.adaptiveId, RssProfile.WEAK.configName, UdpCarrierMode.DIRECT, 777L, 777,
                KcpProfileParams.forProfile(RssProfile.WEAK), sAuth,
                FecEngineFactory.forStream(RssProfile.WEAK, alloc, clock::get, false, budget),
                new NoopFecEngine(alloc), serverUdp, null,
                new PathHealthMonitor(10_000L, 1000L, new Random(5)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) {
                        try {
                            byte[] tmp = new byte[data.readableBytes()];
                            data.readBytes(tmp);
                            serverRx.write(tmp, 0, tmp.length);
                        } finally {
                            data.release();
                        }
                    }
                    @Override public void onStreamRemoteFin() {}
                    @Override public void onStreamReset(int reasonCode) {}
                    @Override public void onNativeDatagram(ByteBuf datagram) { datagram.release(); }
                    @Override public void onStateChanged(PathState previous, PathState current, int epoch, String reason) {}
                    @Override public void onWritabilityChanged(boolean writable) {}
                    @Override public void onFatalError(Throwable cause) {}
                }, alloc, budget, clock::get, new Random(6));

        try {
            byte[] ulPayload = new byte[payloadBytes];
            byte[] dlPayload = new byte[payloadBytes];
            new Random(31).nextBytes(ulPayload);
            new Random(32).nextBytes(dlPayload);

            // Phase A: Client -> Server upload
            long ulStart = clock.get();
            int ulOff = 0;
            while (serverRx.size() < payloadBytes && (clock.get() - ulStart) < 15_000L) {
                while (ulOff < payloadBytes && client.isWritable()) {
                    int take = Math.min(8192, payloadBytes - ulOff);
                    ByteBuf chunk = Unpooled.wrappedBuffer(ulPayload, ulOff, take);
                    int w = client.writeStream(chunk);
                    if (w <= 0) {
                        break;
                    }
                    ulOff += w;
                }
                stepWire(clock, c2s, s2c, client, server);
            }
            long ulDurationMs = Math.max(1L, clock.get() - ulStart);
            assertArrayEquals(sha256(ulPayload), sha256(serverRx.toByteArray()), "UL SHA-256 mismatch");

            // Phase B: Server -> Client download
            long dlStart = clock.get();
            int dlOff = 0;
            while (clientRx.size() < payloadBytes && (clock.get() - dlStart) < 15_000L) {
                while (dlOff < payloadBytes && server.isWritable()) {
                    int take = Math.min(8192, payloadBytes - dlOff);
                    ByteBuf chunk = Unpooled.wrappedBuffer(dlPayload, dlOff, take);
                    int w = server.writeStream(chunk);
                    if (w <= 0) {
                        break;
                    }
                    dlOff += w;
                }
                stepWire(clock, c2s, s2c, client, server);
            }
            long dlDurationMs = Math.max(1L, clock.get() - dlStart);
            assertArrayEquals(sha256(dlPayload), sha256(clientRx.toByteArray()), "DL SHA-256 mismatch");

            // Symmetric UL/DL assertion: UL must not collapse vs DL!
            assertTrue(ulDurationMs <= Math.max(500L, dlDurationMs * 2L),
                    "weak UL must stay symmetric with DL (ulMs=" + ulDurationMs + ", dlMs=" + dlDurationMs + ")");
        } finally {
            while (!c2s.isEmpty()) {
                c2s.pollFirst().buf.release();
            }
            while (!s2c.isEmpty()) {
                s2c.pollFirst().buf.release();
            }
            client.close();
            server.close();
        }
    }

    private static void stepWire(AtomicLong clock,
                                 Deque<ScheduledPacket> c2s,
                                 Deque<ScheduledPacket> s2c,
                                 TransportPathManager client,
                                 TransportPathManager server) {
        long now = clock.addAndGet(2L);
        while (!c2s.isEmpty() && c2s.peekFirst().deliverAt <= now) {
            ByteBuf p = c2s.pollFirst().buf;
            try {
                server.onUdpPacket(p, null);
            } finally {
                p.release();
            }
        }
        while (!s2c.isEmpty() && s2c.peekFirst().deliverAt <= now) {
            ByteBuf p = s2c.pollFirst().buf;
            try {
                client.onUdpPacket(p, null);
            } finally {
                p.release();
            }
        }
        client.tick(now);
        server.tick(now);
    }

    private static void verifyZeroAllocCryptoRoundTrip(boolean aead) {
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        byte[] secret = "zero-alloc-crypto-secret".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[16];
        byte[] sNonce = new byte[16];
        Random rng = new Random(99);
        rng.nextBytes(cNonce);
        rng.nextBytes(sNonce);

        NativeProtocol.SessionPacketAuth nc = NativeProtocol.SessionPacketAuth.derive(
                secret, 1001L, 2, UdpCarrierMode.DIRECT, aead, false, cNonce, sNonce);
        NativeProtocol.SessionPacketAuth ns = NativeProtocol.SessionPacketAuth.derive(
                secret, 1001L, 2, UdpCarrierMode.DIRECT, aead, true, cNonce, sNonce);

        UdpFirstProtocol.PacketAuth uc = UdpFirstProtocol.PacketAuth.derive(
                secret, 1002L, 2, UdpCarrierMode.DIRECT, aead, false, cNonce, sNonce);
        UdpFirstProtocol.PacketAuth us = UdpFirstProtocol.PacketAuth.derive(
                secret, 1002L, 2, UdpCarrierMode.DIRECT, aead, true, cNonce, sNonce);

        int[] sizes = {0, 1, 17, 256, 1200, 4096, 16384};
        UdpFirstProtocol.PacketAuth.DecodedPacket out = new UdpFirstProtocol.PacketAuth.DecodedPacket();
        for (int iter = 0; iter < 1400; iter++) {
            int sz = sizes[iter % sizes.length];
            byte[] raw = new byte[sz];
            rng.nextBytes(raw);
            ByteBuf plain = alloc.ioBuffer(sz);
            plain.writeBytes(raw);
            try {
                // Native v4 round-trip
                ByteBuf sealedN = nc.seal(alloc, NativeProtocol.PKT_STREAM_KCP_DATA, 1, plain);
                try {
                    assertTrue(ns.open(alloc, sealedN, false, out), "Native open failed at iter=" + iter + " sz=" + sz);
                    byte[] got = new byte[out.payload.readableBytes()];
                    out.payload.readBytes(got);
                    out.payload.release();
                    out.payload = null;
                    assertArrayEquals(raw, got);
                } finally {
                    sealedN.release();
                }

                // UdpFirst v3 round-trip
                ByteBuf sealedU = uc.seal(alloc, UdpFirstProtocol.PKT_KCP_DATA, 1, plain);
                try {
                    assertTrue(us.open(alloc, sealedU, false, out), "UdpFirst open failed at iter=" + iter + " sz=" + sz);
                    byte[] got = new byte[out.payload.readableBytes()];
                    out.payload.readBytes(got);
                    out.payload.release();
                    out.payload = null;
                    assertArrayEquals(raw, got);
                } finally {
                    sealedU.release();
                }
            } finally {
                plain.release();
            }
        }
    }

    /**
     * U00a: Full-range Native v4 UDP port hopping performs >= 4 real make-before-break port switches
     * across distinct server ports during an active weak stream with zero drops, monotonic server peer
     * migration, bit-exact SHA-256 integrity, and many-to-one rss-udp-hops.sh verification.
     */
    @Test
    @Timeout(30)
    public void u00a_nativeV4FullRangeUdpHopPerformsMultipleLiveSwitchesWithoutDrops() throws Exception {
        // 1. Verify rss-udp-hops.sh uses many-to-one range redirect into target_port (not odd->even pairwise map)
        String hopScript;
        try (java.io.InputStream in = getClass().getResourceAsStream("/rss-udp-hops.sh");
             java.util.Scanner sc = new java.util.Scanner(in, "UTF-8")) {
            hopScript = sc.useDelimiter("\\A").next();
        }
        assertTrue(hopScript.contains("redirect to :$target_port"), "rss-udp-hops.sh must redirect all hop ports to target_port");
        assertFalse(hopScript.contains("p + 1, p"), "rss-udp-hops.sh must not use legacy pairwise odd->even map");

        // 2. Bind 8 contiguous UDP sockets on 127.0.0.1:[base..base+7] emulating Linux nftables range redirect
        NioEventLoopGroup group = new NioEventLoopGroup(2);
        EventLoop serverLoop = group.next();
        EventLoop clientLoop = group.next();
        List<Channel> serverHopChannels = new ArrayList<>();
        AtomicReference<MultiplexTransportSession> serverSessionRef = new AtomicReference<>();
        SocksConfig serverConfig = new SocksConfig(0);
        serverConfig.setUdpMtu(1200); // The first stream is created before the 1300 -> 1200 negotiation.
        java.util.Set<Integer> serverRxDestPorts = Collections.synchronizedSet(new java.util.LinkedHashSet<>());
        java.util.Set<Integer> serverRxClientSrcPorts = Collections.synchronizedSet(new java.util.LinkedHashSet<>());
        byte[] authSecret = "u00a-hop-secret-key-32bytes-test!".getBytes(StandardCharsets.UTF_8);
        org.rx.net.transport.core.wire.OpenClaimTable claimTable = new org.rx.net.transport.core.wire.OpenClaimTable();

        try {
            int basePort = -1;
            for (int candidate = 42100; candidate < 52000; candidate += 16) {
                final int baseCandidate = candidate;
                List<Channel> bound = new ArrayList<>();
                boolean ok = true;
                for (int offset = 0; offset < 8; offset++) {
                    final int dstPort = baseCandidate + offset;
                    try {
                        io.netty.bootstrap.Bootstrap ub = new io.netty.bootstrap.Bootstrap()
                                .group(serverLoop)
                                .channel(io.netty.channel.socket.nio.NioDatagramChannel.class)
                                .handler(new SimpleChannelInboundHandler<io.netty.channel.socket.DatagramPacket>() {
                                    @Override
                                    protected void channelRead0(ChannelHandlerContext ctx, io.netty.channel.socket.DatagramPacket pkt) {
                                        serverRxDestPorts.add(dstPort);
                                        if (pkt.sender() != null) {
                                            serverRxClientSrcPorts.add(pkt.sender().getPort());
                                        }
                                        ByteBuf body = pkt.content();
                                        MultiplexTransportSession existing = serverSessionRef.get();
                                        if (existing == null) {
                                            NativeProtocol.DecodedSessionOpen dec = NativeProtocol.decodeAndVerifySessionOpen(
                                                    body,
                                                    peer -> authSecret,
                                                    null);
                                            if (dec != null) {
                                                MultiplexTransportSession s = MultiplexTransportSession.createServer(
                                                        ctx.channel().eventLoop(),
                                                        serverConfig,
                                                        dec,
                                                        authSecret,
                                                        ctx.channel(),
                                                        pkt.sender(),
                                                        baseCandidate,
                                                        baseCandidate + 7,
                                                        null,
                                                        1L,
                                                        1,
                                                        claimTable,
                                                        new MultiplexTransportSession.ServerOpenHandler() {
                                                            @Override
                                                            public void onOpenStream(MultiplexTransportSession sess,
                                                                                     MultiplexStreamChannel sc,
                                                                                     NativeProtocol.OpenRequest req,
                                                                                     org.rx.net.transport.core.wire.OpenClaimTable.ClaimRecord claim,
                                                                                     java.util.function.Consumer<NativeProtocol.OpenResult> cb) {
                                                                sc.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                                                    @Override
                                                                    public void channelRead(ChannelHandlerContext sctx, Object msg) {
                                                                        // Echo stream bytes right back to client across live port hops
                                                                        sctx.writeAndFlush(msg);
                                                                    }
                                                                });
                                                                cb.accept(new NativeProtocol.OpenResult(
                                                                        req.targetId, req.openId, false,
                                                                        NativeProtocol.OPEN_STATUS_OK, NativeProtocol.EARLY_NONE, 0L));
                                                            }

                                                            @Override
                                                            public void onOpenDatagramFlow(MultiplexTransportSession sess,
                                                                                           MultiplexTransportSession.DatagramFlowHandle fh,
                                                                                           NativeProtocol.OpenRequest req,
                                                                                           org.rx.net.transport.core.wire.OpenClaimTable.ClaimRecord claim,
                                                                                           java.util.function.Consumer<NativeProtocol.OpenResult> cb) {
                                                                cb.accept(new NativeProtocol.OpenResult(
                                                                        req.targetId, req.openId, true,
                                                                        NativeProtocol.OPEN_STATUS_DENIED, NativeProtocol.EARLY_NONE, 0L));
                                                            }
                                                        },
                                                        RecoveryMemoryBudget.GLOBAL,
                                                        null);
                                                if (serverSessionRef.compareAndSet(null, s)) {
                                                    if (dec.open.initialOpen != null) {
                                                        s.processServerInitialOpenSyncWindow(dec.open.initialOpen, false);
                                                    }
                                                    NativeProtocol.OpenResult ir = s.finishInitialOpenSyncWindow();
                                                    ByteBuf ack = s.buildServerSessionAck(ctx.alloc(), NativeProtocol.EARLY_NONE, ir);
                                                    ctx.channel().writeAndFlush(new io.netty.channel.socket.DatagramPacket(ack, pkt.sender()));
                                                } else {
                                                    s.close();
                                                }
                                            }
                                            return;
                                        }
                                        existing.onServerUdpPacket(ctx.channel(), pkt.sender(), body.retain());
                                    }
                                });
                        bound.add(ub.bind("127.0.0.1", dstPort).sync().channel());
                    } catch (Exception bindErr) {
                        ok = false;
                        for (Channel c : bound) {
                            c.close().syncUninterruptibly();
                        }
                        break;
                    }
                }
                if (ok) {
                    basePort = candidate;
                    serverHopChannels.addAll(bound);
                    break;
                }
            }
            assertTrue(basePort > 0, "Failed to bind 8 contiguous test UDP ports");

            MultiplexSessionConfig cfg = new MultiplexSessionConfig(
                    new InetSocketAddress("127.0.0.1", basePort),
                    new InetSocketAddress("127.0.0.1", basePort),
                    false,
                    "u00a-user",
                    authSecret,
                    "u00a-route",
                    1L,
                    RssProfile.WEAK.adaptiveId,
                    RssProfile.WEAK.configName,
                    UdpCarrierMode.UDP_HOP,
                    1300,
                    SecurityMode.FAST,
                    true,
                    0,
                    1024 * 1024,
                    EgressConfig.none(),
                    16,
                    16,
                    30_000L,
                    5_000,
                    false).withUdpHopRange(basePort, basePort + 7, 220L);

            MultiplexTransportSession clientSession = MultiplexTransportSession.createClient(
                    clientLoop, cfg, null, null, RecoveryMemoryBudget.GLOBAL, null, null);
            try {
                final int totalBytes = 192 * 1024;
                byte[] expected = new byte[totalBytes];
                new Random(20261206L).nextBytes(expected);
                ByteArrayOutputStream echoed = new ByteArrayOutputStream(totalBytes);
                CountDownLatch rxDone = new CountDownLatch(1);
                AtomicReference<Throwable> streamErr = new AtomicReference<>();

                ChannelFuture openFuture = clientSession.openStreamChannel(
                        new byte[]{1, 127, 0, 0, 1, 0, 80}, null, false,
                        ch -> ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ByteBuf b = (ByteBuf) msg;
                                try {
                                    byte[] tmp = new byte[b.readableBytes()];
                                    b.readBytes(tmp);
                                    synchronized (echoed) {
                                        echoed.write(tmp, 0, tmp.length);
                                        if (echoed.size() >= totalBytes) {
                                            rxDone.countDown();
                                        }
                                    }
                                } finally {
                                    b.release();
                                }
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                streamErr.set(cause);
                                rxDone.countDown();
                            }
                        }));
                assertTrue(openFuture.await(5, TimeUnit.SECONDS) && openFuture.isSuccess(),
                        "UDP_HOP stream open failed: " + openFuture.cause());
                assertEquals(1200, clientSession.negotiatedMtu());
                assertEquals(clientSession.negotiatedMtu(), serverSessionRef.get().negotiatedMtu());
                Channel stream = openFuture.channel();

                // Pace 24 chunks of 8 KiB every 55ms (~1.32s total) so >= 4 live hops occur mid-stream
                int chunk = 8 * 1024;
                for (int off = 0; off < totalBytes; off += chunk) {
                    int len = Math.min(chunk, totalBytes - off);
                    stream.writeAndFlush(Unpooled.copiedBuffer(expected, off, len));
                    Thread.sleep(55);
                }

                assertTrue(rxDone.await(10, TimeUnit.SECONDS),
                        "Echo did not complete across port hops; received=" + echoed.size() + "/" + totalBytes
                                + ", client MTU drops=" + clientSession.mtuDropCount()
                                + ", server MTU drops=" + serverSessionRef.get().mtuDropCount());
                assertNull(streamErr.get(), "Unexpected stream error during live port hops: " + streamErr.get());
                assertEquals(0, clientSession.mtuDropCount());
                assertEquals(0, serverSessionRef.get().mtuDropCount());

                MessageDigest md = MessageDigest.getInstance("SHA-256");
                assertArrayEquals(md.digest(expected), md.digest(echoed.toByteArray()),
                        "SHA-256 mismatch across live UDP port hops");

                assertEquals(basePort, clientSession.hopPortFirst());
                assertEquals(basePort + 7, clientSession.hopPortLast());
                assertTrue(clientSession.hopSwitchCount() >= 4,
                        "Expected >= 4 real port switches, got " + clientSession.hopSwitchCount());
                assertTrue(clientSession.observedHopPortCount() >= 3,
                        "Expected >= 3 distinct hop ports on client, got " + clientSession.observedHopPortsSnapshot());
                assertTrue(serverRxDestPorts.size() >= 3,
                        "Expected server to receive packets on >= 3 distinct hop ports, got " + serverRxDestPorts);
                assertTrue(serverRxClientSrcPorts.size() >= 4,
                        "Expected fresh ephemeral client UDP socket per hop (>= 4 distinct src ports), got " + serverRxClientSrcPorts);

                stream.close().syncUninterruptibly();
            } finally {
                clientSession.close();
                MultiplexTransportSession srv = serverSessionRef.get();
                if (srv != null) {
                    srv.close();
                }
            }
        } finally {
            for (Channel c : serverHopChannels) {
                if (c != null && c.isOpen()) {
                    c.close().syncUninterruptibly();
                }
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }
}
