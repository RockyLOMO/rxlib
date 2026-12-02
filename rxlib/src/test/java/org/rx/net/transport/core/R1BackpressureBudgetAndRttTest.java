package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.rx.net.rss.tcp.AdaptiveTcpHandler;
import org.rx.net.transport.core.fec.ReedSolomonFecEngine;
import org.rx.net.transport.core.fec.RsFecProfile;
import org.rx.net.transport.core.fec.XorFecEngine;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TcpPath;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.KcpEngine;
import org.rx.net.transport.core.stream.KcpProfileParams;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R1 regression tests covering Review Items 12 (probe RTT), 05 (strictly atomic RecoveryMemoryBudget),
 * and 03 (end-to-end receive backpressure via KCP zero-window + bounded pausedInbound).
 */
public class R1BackpressureBudgetAndRttTest {
    private static final byte[] TEST_SECRET = "r1-test-secret-0123456789abcdef!".getBytes(StandardCharsets.UTF_8);

    @Test
    public void probeRttExactMatchingOutOfOrderReplayAndInterleavedData() {
        PathHealthMonitor monitor = new PathHealthMonitor(20_000L, 1_500L, new Random(17L));
        monitor.initAt(1_000L);

        // 1. Normal active probe in UDP_ACTIVE -> exact RTT computed BEFORE clearing state
        long c1 = monitor.recordActiveProbeSent(2_500L);
        assertEquals(-1L, monitor.lastProbeRttMillis());
        assertTrue(monitor.onAuthenticatedProbeAck(2_563L, c1, PathState.UDP_ACTIVE));
        assertEquals(63L, monitor.lastProbeRttMillis());

        // 2. Duplicate / replayed challenge MUST return false and NOT pollute RTT
        assertFalse(monitor.onAuthenticatedProbeAck(3_999L, c1, PathState.UDP_ACTIVE));
        assertEquals(63L, monitor.lastProbeRttMillis());

        // 3. Unmatched / forged challenge MUST return false and NOT pollute RTT
        assertFalse(monitor.onAuthenticatedProbeAck(4_500L, c1 ^ 0x55AA55AAL, PathState.UDP_ACTIVE));
        assertEquals(63L, monitor.lastProbeRttMillis());

        // 4. Real data packet arriving BEFORE PROBE_ACK must NOT destroy outstanding RTT sample
        long c2 = monitor.recordActiveProbeSent(5_000L);
        monitor.onAuthenticatedUdpRx(5_020L);
        assertTrue(monitor.onAuthenticatedProbeAck(5_088L, c2, PathState.UDP_ACTIVE));
        assertEquals(88L, monitor.lastProbeRttMillis());

        // 5. Out-of-order delayed PROBE_ACK from earlier probe arriving after newer probe was sent
        long c3 = monitor.recordActiveProbeSent(6_000L);
        long c4 = monitor.recordActiveProbeSent(7_500L);
        assertTrue(monitor.onAuthenticatedProbeAck(7_540L, c4, PathState.UDP_SUSPECT));
        assertEquals(40L, monitor.lastProbeRttMillis());
        assertTrue(monitor.onAuthenticatedProbeAck(7_620L, c3, PathState.UDP_ACTIVE));
        assertEquals(1_620L, monitor.lastProbeRttMillis());

        // 6. Expired probe (> maxSampleAge) must NOT pollute RTT
        long cExpired = monitor.recordActiveProbeSent(10_000L);
        assertFalse(monitor.onAuthenticatedProbeAck(50_000L, cExpired, PathState.UDP_ACTIVE));
        assertEquals(1_620L, monitor.lastProbeRttMillis());

        // 7. TCP_ACTIVE recovery probe RTT & strict current-challenge matching
        monitor.enterTcpActive(60_000L);
        long rc1 = monitor.recordTcpRecoveryProbeSent(65_000L);
        assertFalse(monitor.onAuthenticatedProbeAck(65_050L, rc1 ^ 1L, PathState.TCP_ACTIVE));
        assertEquals(0, monitor.consecutiveRecoveryAcks());
        assertEquals(1_620L, monitor.lastProbeRttMillis());
        assertTrue(monitor.onAuthenticatedProbeAck(65_042L, rc1, PathState.TCP_ACTIVE));
        assertEquals(42L, monitor.lastProbeRttMillis());
        assertEquals(1, monitor.consecutiveRecoveryAcks());
        // Replay of rc1 must fail and not advance consecutive count
        assertFalse(monitor.onAuthenticatedProbeAck(65_100L, rc1, PathState.TCP_ACTIVE));
        assertEquals(1, monitor.consecutiveRecoveryAcks());
        assertEquals(42L, monitor.lastProbeRttMillis());
    }

    @Test
    public void atomicBudgetNeverExceedsHardLimitUnderMultiThreadContentionAndSupportsControlReserveAndWakeup() throws Exception {
        final long hardLimit = 128L * 1024L;
        final long controlReserve = 16L * 1024L;
        final RecoveryMemoryBudget budget = new RecoveryMemoryBudget(hardLimit, controlReserve);

        // 1. Hierarchical slice rollback + control reserve when bulk data is 100% full
        RecoveryMemoryBudget.Slice peerSlice = new RecoveryMemoryBudget.Slice(budget, hardLimit);
        RecoveryMemoryBudget.Slice sessionA = new RecoveryMemoryBudget.Slice(peerSlice, hardLimit);
        RecoveryMemoryBudget.Slice sessionB = new RecoveryMemoryBudget.Slice(peerSlice, hardLimit);
        AtomicInteger wakeups = new AtomicInteger();
        sessionB.setWakeupCallback(wakeups::incrementAndGet);

        assertTrue(sessionA.tryReserve(budget.dataLimitBytes()));
        assertEquals(budget.dataLimitBytes(), budget.usedBytes());
        assertFalse(sessionB.tryReserve(1), "Data reserve must fail when dataLimitBytes is exhausted");
        assertEquals(0L, sessionB.usedBytes(), "Failed reservation must roll back slice counter");
        assertTrue(budget.rejections() >= 1);

        // Control plane still succeeds inside dedicated control reserve without breaching hardLimit!
        assertTrue(sessionB.tryReserveControl(4096));
        assertTrue(budget.usedBytes() <= hardLimit);
        assertFalse(sessionB.tryReserveControl(controlReserve), "Control reserve must still respect hardLimit");
        assertTrue(budget.usedBytes() <= hardLimit);

        // Releasing bytes triggers wakeup callback so sessionB never starves
        sessionA.release(4096);
        assertTrue(wakeups.get() >= 1, "Releasing budget must wake registered waiters");
        assertTrue(sessionB.tryReserve(4096));
        sessionA.releaseAll();
        sessionB.releaseAll();
        assertEquals(0L, budget.usedBytes());

        // 2. Multi-thread CAS contention across 12 threads: hard limit NEVER breached, final usage == 0
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int seed = t + 1;
                futures.add(pool.submit(() -> {
                    Random rng = new Random(seed * 997L);
                    RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 48 * 1024);
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        for (int i = 0; i < 4000; i++) {
                            int req = 256 + rng.nextInt(4096);
                            boolean ctrl = (i & 15) == 0;
                            boolean ok = ctrl ? slice.tryReserveControl(req) : slice.tryReserve(req);
                            long used = budget.usedBytes();
                            assertTrue(used <= hardLimit, "Hard limit breached: " + used + " > " + hardLimit);
                            if (ok) {
                                if ((i & 3) == 0) {
                                    slice.release(req);
                                }
                            } else {
                                slice.releaseAll();
                            }
                        }
                    } finally {
                        slice.releaseAll();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(budget.peakBytes() <= hardLimit, "Peak bytes breached hard limit: " + budget.peakBytes());
        assertEquals(0L, budget.usedBytes(), "Budget must drain back to exact 0 after all slices release");
    }

    @Test
    public void slowConsumerZeroWindowBackpressureBoundsMemoryPreservesControlsAndRecoversLosslessly() throws Exception {
        final byte[] payload = new byte[512 * 1024];
        new Random(20261202L).nextBytes(payload);
        final byte[] expectedSha = MessageDigest.getInstance("SHA-256").digest(payload);
        final MessageDigest actualSha = MessageDigest.getInstance("SHA-256");

        final AtomicLong now = new AtomicLong(1_000L);
        final Queue<ByteBuf> udpC2S = new ArrayDeque<>();
        final Queue<ByteBuf> udpS2C = new ArrayDeque<>();
        final AtomicLong rxBytes = new AtomicLong();
        final AtomicBoolean serverSawFin = new AtomicBoolean();
        final AtomicBoolean senderSawZeroWindow = new AtomicBoolean();
        final AtomicBoolean senderBackpressured = new AtomicBoolean();

        byte[] cNonce = new byte[20];
        byte[] sNonce = new byte[16];
        new Random(71).nextBytes(cNonce);
        new Random(72).nextBytes(sNonce);

        // Tight 256 KiB global budget shared by BOTH client and server (with 16 KiB control reserve)
        final long hardLimit = 256L * 1024L;
        final RecoveryMemoryBudget budget = new RecoveryMemoryBudget(hardLimit, 16L * 1024L);

        KcpProfileParams params = KcpProfileParams.daily().withBudgets(32 * 1024, 64 * 1024, 64 * 1024);
        TcpPath noTcp = new TcpPath() {
            @Override
            public boolean isConnected() {
                return false;
            }

            @Override
            public void connect(ConnectCallback callback) {
                callback.onFailed(new IllegalStateException("TCP disabled"));
            }

            @Override
            public boolean sendTcpFrame(ByteBuf frame) {
                frame.release();
                return false;
            }

            @Override
            public void disconnect() {
            }
        };

        TransportPathManager client = new TransportPathManager(
                false, 1, "daily", UdpCarrierMode.DIRECT, 9101L, 303,
                params,
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 9101L, 1, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new UdpPath() {
                    @Override
                    public UdpCarrierMode carrierMode() {
                        return UdpCarrierMode.DIRECT;
                    }

                    @Override
                    public int wireMtu() {
                        return 1280;
                    }

                    @Override
                    public boolean sendUdp(ByteBuf packet) {
                        udpC2S.add(packet);
                        return true;
                    }

                    @Override
                    public void updateVerifiedPeer(InetSocketAddress newPeer) {
                    }
                },
                noTcp,
                new PathHealthMonitor(20_000L, 1_500L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        data.release();
                    }

                    @Override
                    public void onWritabilityChanged(boolean writable) {
                        if (!writable) {
                            senderBackpressured.set(true);
                        }
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(2)
        );

        TransportPathManager server = new TransportPathManager(
                true, 1, "daily", UdpCarrierMode.DIRECT, 9101L, 303,
                params,
                UdpFirstProtocol.PacketAuth.derive(TEST_SECRET, 9101L, 1, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new XorFecEngine(ByteBufAllocator.DEFAULT, now::get, UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES),
                new UdpPath() {
                    @Override
                    public UdpCarrierMode carrierMode() {
                        return UdpCarrierMode.DIRECT;
                    }

                    @Override
                    public int wireMtu() {
                        return 1280;
                    }

                    @Override
                    public boolean sendUdp(ByteBuf packet) {
                        udpS2C.add(packet);
                        return true;
                    }

                    @Override
                    public void updateVerifiedPeer(InetSocketAddress newPeer) {
                    }
                },
                noTcp,
                new PathHealthMonitor(20_000L, 1_500L, new Random(3)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        try {
                            byte[] b = new byte[data.readableBytes()];
                            data.readBytes(b);
                            actualSha.update(b);
                            rxBytes.addAndGet(b.length);
                        } finally {
                            data.release();
                        }
                    }

                    @Override
                    public void onStreamRemoteFin() {
                        serverSawFin.set(true);
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(4)
        );

        InetSocketAddress peer = InetSocketAddress.createUnresolved("127.0.0.1", 20001);
        try {
            // Phase 1: Deliver initial 32 KiB
            int sent = 0;
            for (int step = 0; step < 200 && rxBytes.get() < 32 * 1024; step++) {
                long t = now.addAndGet(10L);
                if (sent < 64 * 1024 && client.isWritable()) {
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, Math.min(4096, 64 * 1024 - sent));
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                }
                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        server.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                assertTrue(budget.usedBytes() <= hardLimit);
            }
            assertTrue(rxBytes.get() >= 32 * 1024);

            // Phase 2: Consumer pauses reading for 60 full simulated seconds!
            long rxAtPause = rxBytes.get();
            server.setInboundPaused(true);
            assertEquals(0, server.kcpEngine().kcp().advertisedWnd(), "Paused receiver must immediately advertise zero window");

            for (int step = 0; step < 3000; step++) {
                long t = now.addAndGet(20L); // 3000 * 20ms = 60,000ms (60s pause!)
                if (sent < payload.length && client.isWritable()) {
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, Math.min(8192, payload.length - sent));
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                }
                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        server.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                if (client.kcpEngine().kcp().rmtWnd() == 0) {
                    senderSawZeroWindow.set(true);
                }
                assertTrue(budget.usedBytes() <= hardLimit, "Memory budget breached during 60s pause: " + budget.usedBytes());
            }

            assertEquals(rxAtPause, rxBytes.get(), "Zero bytes delivered to paused consumer during 60s stall");
            assertTrue(senderSawZeroWindow.get(), "Remote sender must observe zero receive window");
            assertTrue(senderBackpressured.get(), "Remote sender must engage write backpressure");
            assertEquals(PathState.UDP_ACTIVE, client.state(), "Slow consumer pause must NEVER trigger TCP fallback");
            assertEquals(0L, client.fallbackCount());
            assertTrue(client.health().lastProbeRttMillis() >= 0L || client.health().lastAuthUdpRxAgeMillis(now.get()) < 10_000L,
                    "Control probes/ACKs must keep UDP liveness alive during 60s pause");

            // Phase 3: Consumer resumes reading -> immediate WINS opens window and all 512 KiB finish losslessly!
            server.setInboundPaused(false);
            assertTrue(server.kcpEngine().kcp().advertisedWnd() > 0, "Resumed receiver must reopen window");

            boolean finSent = false;
            for (int step = 0; step < 6000; step++) {
                long t = now.addAndGet(10L);
                if (sent < payload.length && client.isWritable()) {
                    ByteBuf chunk = Unpooled.wrappedBuffer(payload, sent, Math.min(8192, payload.length - sent));
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                } else if (sent == payload.length && !finSent) {
                    client.shutdownStreamOutput();
                    finSent = true;
                }
                client.tick(t);
                while (!udpC2S.isEmpty()) {
                    ByteBuf p = udpC2S.poll();
                    try {
                        server.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                server.tick(t);
                while (!udpS2C.isEmpty()) {
                    ByteBuf p = udpS2C.poll();
                    try {
                        client.onUdpPacket(p, peer);
                    } finally {
                        p.release();
                    }
                }
                assertTrue(budget.usedBytes() <= hardLimit);
                if (serverSawFin.get() && client.resumeBuffer().isLocalFinConfirmed()) {
                    break;
                }
            }

            assertEquals(payload.length, rxBytes.get());
            assertTrue(serverSawFin.get());
            assertArrayEquals(expectedSha, actualSha.digest());
            assertTrue(budget.peakBytes() <= hardLimit);
        } finally {
            while (!udpC2S.isEmpty()) udpC2S.poll().release();
            while (!udpS2C.isEmpty()) udpS2C.poll().release();
            client.close();
            server.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    @Test
    public void reedSolomonFecRespectsStrictAtomicBudgetAndDeliversSystematicDataUnderExhaustion() {
        long hardLimit = 8 * 1024; // tiny 8 KiB budget
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(hardLimit, 0L);
        AtomicLong now = new AtomicLong(1_000L);
        ReedSolomonFecEngine enc = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak20x10(), now::get, budget, hardLimit);
        ReedSolomonFecEngine dec = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak20x10(), now::get, budget, hardLimit);
        AtomicInteger delivered = new AtomicInteger();
        try {
            byte[] data = new byte[1000];
            for (int i = 0; i < 40; i++) {
                data[0] = (byte) i;
                ByteBuf payload = Unpooled.wrappedBuffer(data);
                try {
                    enc.encode(payload, false, wire -> {
                        try {
                            assertTrue(budget.usedBytes() <= hardLimit, "RS encode breached budget: " + budget.usedBytes());
                            dec.decode(wire, app -> {
                                delivered.incrementAndGet();
                                app.release();
                            }, ByteBuf::release);
                            assertTrue(budget.usedBytes() <= hardLimit, "RS decode breached budget: " + budget.usedBytes());
                        } finally {
                            wire.release();
                        }
                    });
                } finally {
                    payload.release();
                }
            }
            assertEquals(40, delivered.get(), "Systematic data shards must still deliver even when recovery memory is full");
            assertTrue(budget.peakBytes() <= hardLimit);
        } finally {
            enc.close();
            dec.close();
        }
        assertEquals(0L, budget.usedBytes(), "RS FEC encoder+decoder must release exact reserved bytes on close");
    }

    @Test
    public void adaptiveTcpHandlerBoundsPausedInboundAndRejectsOversizedSingleWriteWithoutLeak() {
        long beforeUsed = RecoveryMemoryBudget.GLOBAL.usedBytes();
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (0x41 + i);
        }
        EmbeddedChannel client = new EmbeddedChannel();
        EmbeddedChannel server = new EmbeddedChannel();
        try {
            AdaptiveTcpHandler.installDeferred(client, 77701L, key, false, 1280);
            AdaptiveTcpHandler.installDeferred(server, 77701L, key, true, 1280);
            AdaptiveTcpHandler clientHandler = client.pipeline().get(AdaptiveTcpHandler.class);
            AdaptiveTcpHandler serverHandler = server.pipeline().get(AdaptiveTcpHandler.class);
            assertNotNull(clientHandler);
            assertNotNull(serverHandler);

            // 1. Oversized single write (> MAX_PENDING_WRITE_BYTES = 2 MiB) fails cleanly without leak or partial send
            ByteBuf huge = Unpooled.buffer(3 * 1024 * 1024);
            huge.writeZero(3 * 1024 * 1024);
            ChannelFuture hugeFuture = client.writeAndFlush(huge);
            assertFalse(hugeFuture.isSuccess(), "Single write exceeding session cap must fail cleanly");
            assertEquals(0, huge.refCnt(), "Rejected ByteBuf must be released");
            assertEquals(1L, clientHandler.budgetRejectedWrites());
            assertEquals(0, clientHandler.pendingWriteBytes());

            // 2. Slow consumer on server (autoRead=false) bounds pausedInbound & preserves data on resume
            server.config().setAutoRead(false);
            byte[] msg = new byte[16 * 1024];
            new Random(99L).nextBytes(msg);
            assertTrue(client.writeAndFlush(Unpooled.wrappedBuffer(msg)).isSuccess());
            ByteBuf out;
            while ((out = client.readOutbound()) != null) {
                server.writeInbound(out);
            }
            assertNull(server.readInbound(), "Paused server channel must not fire inbound data while autoRead=false");
            assertTrue(serverHandler.pausedInboundBytes() <= 256 * 1024, "pausedInbound must stay bounded");

            // Resume autoRead -> server drains pausedInbound cleanly and sends DELIVERY_ACK back to client
            server.config().setAutoRead(true);
            server.read();
            int received = 0;
            ByteBuf in;
            while ((in = server.readInbound()) != null) {
                received += in.readableBytes();
                in.release();
            }
            assertEquals(msg.length, received);
            assertEquals(0, serverHandler.pausedInboundBytes());
            assertEquals(msg.length, serverHandler.appDeliveredOffset());

            // Pump server DELIVERY_ACK back to client so client releases its resume buffer and drains cleanly on close
            while ((out = server.readOutbound()) != null) {
                client.writeInbound(out);
            }
            assertEquals(msg.length, clientHandler.pathManager().resumeBuffer().txConfirmedOffset());
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
        assertEquals(beforeUsed, RecoveryMemoryBudget.GLOBAL.usedBytes(), "Global budget must drain back to baseline after close");
    }
}
