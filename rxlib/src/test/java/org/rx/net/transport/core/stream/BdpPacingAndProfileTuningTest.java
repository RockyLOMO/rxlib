package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.fec.FecEngine;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.fec.ReedSolomonFecEngine;
import org.rx.net.transport.core.fec.ReplicationFecEngine;
import org.rx.net.transport.core.fec.RsFecProfile;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPath;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

public class BdpPacingAndProfileTuningTest {

    private static final byte[] SECRET = "abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8);

    private static final class NetPacket {
        final long deliverAt;
        final boolean toServer;
        final ByteBuf data;

        NetPacket(long deliverAt, boolean toServer, ByteBuf data) {
            this.deliverAt = deliverAt;
            this.toServer = toServer;
            this.data = data;
        }
    }

    /**
     * Simulated bottleneck link with configurable propagation delay, random loss, bottleneck rate, and queue depth.
     */
    private static final class BottleneckLink {
        final long oneWayMs;
        final double lossRate;
        final long bottleneckBytesPerSec;
        final long maxQueueMs;
        final Random rng;
        final PriorityQueue<NetPacket> queue = new PriorityQueue<>(Comparator.comparingLong(p -> p.deliverAt));
        long c2sBusyUntil;
        long s2cBusyUntil;
        long totalWireBytes;
        long queueDrops;

        BottleneckLink(long oneWayMs, double lossRate, long bottleneckBytesPerSec, long maxQueueMs, long seed) {
            this.oneWayMs = oneWayMs;
            this.lossRate = lossRate;
            this.bottleneckBytesPerSec = bottleneckBytesPerSec;
            this.maxQueueMs = maxQueueMs;
            this.rng = new Random(seed);
        }

        void enqueue(long now, boolean toServer, ByteBuf pkt) {
            int bytes = pkt.readableBytes() + 28; // IPv4 + UDP header accounting
            totalWireBytes += bytes;
            if (lossRate > 0.0 && rng.nextDouble() < lossRate) {
                pkt.release();
                return;
            }
            long busy = toServer ? c2sBusyUntil : s2cBusyUntil;
            long startSerialize = Math.max(now, busy);
            long queueDelay = startSerialize - now;
            if (maxQueueMs > 0 && queueDelay > maxQueueMs) {
                queueDrops++;
                pkt.release();
                return;
            }
            long serMs = bottleneckBytesPerSec <= 0 ? 0L : Math.max(1L, (bytes * 1000L) / bottleneckBytesPerSec);
            long finishSerialize = startSerialize + serMs;
            if (toServer) {
                c2sBusyUntil = finishSerialize;
            } else {
                s2cBusyUntil = finishSerialize;
            }
            queue.add(new NetPacket(finishSerialize + oneWayMs, toServer, pkt));
        }

        void releaseAll() {
            while (!queue.isEmpty()) {
                queue.poll().data.release();
            }
        }
    }

    private static final class BenchResult {
        final double goodputKiBPerSec;
        final double ipOverheadRatio;
        final long elapsedMs;
        final long maxObservedSrttMs;
        final long p95DatagramMs;
        final long p99DatagramMs;
        final int datagramsDelivered;

        BenchResult(double goodputKiBPerSec, double ipOverheadRatio, long elapsedMs, long maxObservedSrttMs,
                    long p95DatagramMs, long p99DatagramMs, int datagramsDelivered) {
            this.goodputKiBPerSec = goodputKiBPerSec;
            this.ipOverheadRatio = ipOverheadRatio;
            this.elapsedMs = elapsedMs;
            this.maxObservedSrttMs = maxObservedSrttMs;
            this.p95DatagramMs = p95DatagramMs;
            this.p99DatagramMs = p99DatagramMs;
            this.datagramsDelivered = datagramsDelivered;
        }
    }

    @Test
    public void sendBudgetPrioritizesControlOverBulkWithoutStarvation() {
        SendBudget budget = new SendBudget(100_000L, 64_000L, 1_000_000L, 20);
        // Initial burst = max(8192, 100_000 * 20 / 1000) = 8192
        assertTrue(budget.availableBulkBytes(1000L) >= 8192);
        budget.chargeBulk(8192, 1000L);
        assertEquals(0, budget.availableBulkBytes(1000L));
        // Control/ACK ALWAYS permitted even at zero bulk tokens, pushing tokens negative so bulk yields!
        budget.chargeControl(200, 1000L);
        assertEquals(0, budget.availableBulkBytes(1000L));
        assertEquals(200L, budget.totalControlChargedBytes());
        // After 50ms refill (5000B), bulk tokens recover minus control debt!
        int avail = budget.availableBulkBytes(1050L);
        assertEquals(4800, avail);
    }

    @Test
    public void bdpPacingOutperformsClassicKcpUnderHighRandomLossAndControlsQueueDelay() throws Exception {
        // 1. High random loss (15% bidirectional, 120ms RTT, 2 MiB/s link): BDP pacing beats classic Reno KCP
        int transferBytes = 512 * 1024;
        double[] pacingGoodputs = new double[3];
        double[] renoGoodputs = new double[3];
        for (int seedIdx = 0; seedIdx < 3; seedIdx++) {
            long seed = 20261201L + seedIdx * 101L;
            BenchResult reno = runStreamBenchmark(2, "weak-reno",
                    KcpProfileParams.weak().withUsePacingCc(false),
                    null, transferBytes, 60L, 0.15, 2L * 1024 * 1024, 300L, seed, 0);
            BenchResult pacing = runStreamBenchmark(2, "weak-bdp",
                    KcpProfileParams.weak().withUsePacingCc(true),
                    null, transferBytes, 60L, 0.15, 2L * 1024 * 1024, 300L, seed, 0);
            renoGoodputs[seedIdx] = reno.goodputKiBPerSec;
            pacingGoodputs[seedIdx] = pacing.goodputKiBPerSec;
        }
        Arrays.sort(renoGoodputs);
        Arrays.sort(pacingGoodputs);
        // Compare median across 3 fixed seeds (§11)
        assertTrue(pacingGoodputs[1] > renoGoodputs[1] * 1.5,
                "BDP pacing median goodput (" + pacingGoodputs[1] + " KiB/s) should significantly outperform "
                        + "classic KCP Reno (" + renoGoodputs[1] + " KiB/s) under 15% random loss");

        // 2. Real bottleneck congestion (0% random loss, 512 KiB/s tight link, 200ms queue):
        // BDP pacing detects standing queue and bounds SRTT without flooding.
        BenchResult congested = runStreamBenchmark(2, "weak-congested",
                KcpProfileParams.weak().withUsePacingCc(true),
                null, 512 * 1024, 40L, 0.0, 512L * 1024, 200L, 999L, 0);
        assertTrue(congested.goodputKiBPerSec > 200.0 && congested.goodputKiBPerSec <= 560.0,
                "Goodput should track bottleneck (~512 KiB/s), got " + congested.goodputKiBPerSec);
        assertTrue(congested.maxObservedSrttMs < 400L,
                "Queue-delay aware CC must bound max SRTT under bottleneck congestion, got " + congested.maxObservedSrttMs + "ms");
    }

    @Test
    public void weakAdaptiveRsThrottlesOnCleanLinkAndScalesUpOnLoss() {
        AtomicLong now = new AtomicLong(1000L);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(4 * 1024 * 1024);
        RsFecProfile profile = RsFecProfile.weakAdaptive();
        ReedSolomonFecEngine engine = new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, profile, now::get, budget);
        try {
            // Feed 4 consecutive clean feedback windows -> scales down to bypass (targetM == 0)
            for (int seq = 1; seq <= 4; seq++) {
                ByteBuf fb = makeFeedback(seq, 320, 320, 0, 0);
                try {
                    engine.onControl(fb, ByteBuf::release);
                } finally {
                    fb.release();
                }
            }
            assertEquals(0, profile.targetM(), "sustained clean link must bypass parity (m=0)");

            // Feed 1.2% light isolated loss (burst=1) -> scales to 20:1 light parity tier
            ByteBuf fb1 = makeFeedback(5, 316, 320, 4, 1);
            try {
                engine.onControl(fb1, ByteBuf::release);
            } finally {
                fb1.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(1, profile.targetM());

            // Rare outlier burst (burst=4) at low 1.5% loss on stream lane caps at 20:2 (never jumps to 20:4/20:6)
            ByteBuf fb1Outlier = makeFeedback(6, 315, 320, 5, 4);
            try {
                engine.onControl(fb1Outlier, ByteBuf::release);
            } finally {
                fb1Outlier.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(2, profile.targetM());

            // Feed 3.1% loss with rare burst=5 -> caps at 20:3 (never jumps to 20:6/20:10)
            ByteBuf fb3Outlier = makeFeedback(7, 310, 320, 8, 5);
            try {
                engine.onControl(fb3Outlier, ByteBuf::release);
            } finally {
                fb3Outlier.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(3, profile.targetM());

            // Feed 5% loss window -> P03 scales to light-overhead 20:3
            ByteBuf fb5 = makeFeedback(8, 304, 320, 16, 2);
            try {
                engine.onControl(fb5, ByteBuf::release);
            } finally {
                fb5.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(3, profile.targetM());

            // Feed 19% loss window -> P03 scales to 20:6
            ByteBuf fb19 = makeFeedback(9, 259, 320, 50, 4);
            try {
                engine.onControl(fb19, ByteBuf::release);
            } finally {
                fb19.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(6, profile.targetM());

            // Feed 32% severe burst loss window -> scales up to max 20:10
            ByteBuf fb32 = makeFeedback(10, 218, 320, 90, 7);
            try {
                engine.onControl(fb32, ByteBuf::release);
            } finally {
                fb32.release();
            }
            assertEquals(20, profile.targetK());
            assertEquals(10, profile.targetM());
        } finally {
            engine.close();
        }
        assertEquals(0L, budget.usedBytes());
    }

    private static ByteBuf makeFeedback(int seq, int rx, int expected, int recovered, int burst) {
        ByteBuf fb = Unpooled.buffer(12);
        fb.writeByte(0x14);
        fb.writeInt(seq);
        fb.writeShort(rx);
        fb.writeShort(expected);
        fb.writeShort(recovered);
        fb.writeByte(burst);
        return fb;
    }

    @Test
    public void pairedGameFecVsGameReplicationLatencyAndDeliveryComparison() throws Exception {
        // Paired A/B under identical 15% loss, 80ms RTT, 2 MiB/s bottleneck, identical KCP params:
        BenchResult gameFec = runStreamBenchmark(3, "game-fec",
                KcpProfileParams.game(), "game-fec",
                128 * 1024, 40L, 0.15, 2L * 1024 * 1024, 250L, 7777L, 80);
        BenchResult gameRep = runStreamBenchmark(4, "game-replication",
                KcpProfileParams.game(), "game-replication",
                128 * 1024, 40L, 0.15, 2L * 1024 * 1024, 250L, 7777L, 80);

        assertTrue(gameFec.datagramsDelivered >= 75,
                "game-fec 2:4 should deliver >=75/80 native game datagrams at 15% loss, got " + gameFec.datagramsDelivered);
        assertTrue(gameRep.datagramsDelivered >= 72,
                "game-replication should deliver >=72/80 native game datagrams at 15% loss, got " + gameRep.datagramsDelivered);
        assertTrue(gameFec.p99DatagramMs < 200L, "game-fec P99 must stay low: " + gameFec.p99DatagramMs + "ms");
        assertTrue(gameRep.p99DatagramMs < 200L, "game-replication P99 must stay low: " + gameRep.p99DatagramMs + "ms");
    }

    private BenchResult runStreamBenchmark(int profileId, String tag, KcpProfileParams kcpParams,
                                           String fecKind, int totalBytes,
                                           long oneWayMs, double lossRate, long bottleneckBps, long maxQueueMs,
                                           long seed, int datagramCount) throws Exception {
        byte[] source = new byte[totalBytes];
        new Random(seed ^ 0x55AA55AAL).nextBytes(source);
        MessageDigest expectedSha = MessageDigest.getInstance("SHA-256");
        expectedSha.update(source);
        MessageDigest actualSha = MessageDigest.getInstance("SHA-256");

        AtomicLong now = new AtomicLong(1000L);
        AtomicLong rxBytes = new AtomicLong();
        AtomicBoolean sawFin = new AtomicBoolean();
        List<Long> datagramLatencies = new ArrayList<>();
        long[] datagramSentAt = new long[Math.max(1, datagramCount)];
        BottleneckLink link = new BottleneckLink(oneWayMs, lossRate, bottleneckBps, maxQueueMs, seed);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8 * 1024 * 1024);

        byte[] cNonce = new byte[20];
        byte[] sNonce = new byte[16];
        new Random(seed + 1).nextBytes(cNonce);
        new Random(seed + 2).nextBytes(sNonce);

        FecEngine cStreamFec = createFec(fecKind, now, budget);
        FecEngine cDgFec = createFec(fecKind, now, budget);
        FecEngine sStreamFec = createFec(fecKind, now, budget);
        FecEngine sDgFec = createFec(fecKind, now, budget);

        UdpPath cUdp = new UdpPath() {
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
                link.enqueue(now.get(), true, packet);
                return true;
            }
        };
        UdpPath sUdp = new UdpPath() {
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
                link.enqueue(now.get(), false, packet);
                return true;
            }
        };

        TransportPathManager client = new TransportPathManager(
                false, profileId, tag, UdpCarrierMode.DIRECT, 5000L + profileId, 300 + profileId,
                kcpParams,
                UdpFirstProtocol.PacketAuth.derive(SECRET, 5000L + profileId, profileId, UdpCarrierMode.DIRECT, false, false, cNonce, sNonce),
                cStreamFec, cDgFec, cUdp, null, new PathHealthMonitor(20_000L, 1500L, new Random(1)),
                new TransportPathManager.Listener() {
                    @Override
                    public void onStreamData(ByteBuf data) {
                        data.release();
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(2));

        TransportPathManager server = new TransportPathManager(
                true, profileId, tag, UdpCarrierMode.DIRECT, 5000L + profileId, 300 + profileId,
                kcpParams,
                UdpFirstProtocol.PacketAuth.derive(SECRET, 5000L + profileId, profileId, UdpCarrierMode.DIRECT, false, true, cNonce, sNonce),
                sStreamFec, sDgFec, sUdp, null, new PathHealthMonitor(20_000L, 1500L, new Random(3)),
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
                        sawFin.set(true);
                    }

                    @Override
                    public void onNativeDatagram(ByteBuf datagram) {
                        try {
                            if (datagram.readableBytes() >= 4) {
                                int id = datagram.getInt(datagram.readerIndex());
                                if (id >= 0 && id < datagramSentAt.length && datagramSentAt[id] > 0) {
                                    datagramLatencies.add(Math.max(0L, now.get() - datagramSentAt[id]));
                                }
                            }
                        } finally {
                            datagram.release();
                        }
                    }
                },
                ByteBufAllocator.DEFAULT, budget, now::get, new Random(4));

        InetSocketAddress peer = InetSocketAddress.createUnresolved("127.0.0.1", 22000);
        long startMs = now.get();
        long maxSrtt = 0L;
        try {
            int sent = 0;
            boolean finSent = false;
            int dgSent = 0;
            for (int step = 0; step < 40_000; step++) {
                long t = now.addAndGet(2L);
                while (!link.queue.isEmpty() && link.queue.peek().deliverAt <= t) {
                    NetPacket p = link.queue.poll();
                    try {
                        if (p.toServer) {
                            server.onUdpPacket(p.data, peer);
                        } else {
                            client.onUdpPacket(p.data, peer);
                        }
                    } finally {
                        p.data.release();
                    }
                }
                if (sent < totalBytes && client.isWritable()) {
                    int n = Math.min(8192, totalBytes - sent);
                    ByteBuf chunk = Unpooled.wrappedBuffer(source, sent, n);
                    try {
                        sent += client.writeStream(chunk);
                    } finally {
                        chunk.release();
                    }
                } else if (sent == totalBytes && !finSent) {
                    client.shutdownStreamOutput();
                    finSent = true;
                }
                if (dgSent < datagramCount && step % 10 == 0) {
                    int id = dgSent++;
                    datagramSentAt[id] = t;
                    ByteBuf dg = Unpooled.buffer(64);
                    try {
                        dg.writeInt(id);
                        dg.writeZero(60);
                        client.sendNativeDatagram(dg);
                    } finally {
                        dg.release();
                    }
                }
                client.tick(t);
                server.tick(t);
                maxSrtt = Math.max(maxSrtt, client.kcpEngine().kcp().srtt());
                if (sawFin.get() && client.resumeBuffer().isLocalFinConfirmed() && dgSent >= datagramCount) {
                    break;
                }
            }

            long elapsed = Math.max(1L, now.get() - startMs);
            assertEquals(totalBytes, rxBytes.get(), tag + " must deliver 100% of stream");
            assertTrue(sawFin.get(), tag + " must deliver FIN");
            assertArrayEquals(expectedSha.digest(), actualSha.digest(), tag + " SHA-256 mismatch");
            assertEquals(0L, client.tcpBusinessBytes());
            assertEquals(0L, client.overlapSendViolations());

            double goodputKiBPerSec = (totalBytes / 1024.0) / (elapsed / 1000.0);
            double overhead = (double) link.totalWireBytes / Math.max(1, totalBytes);
            long p95 = 0L, p99 = 0L;
            if (!datagramLatencies.isEmpty()) {
                datagramLatencies.sort(Long::compareTo);
                p95 = datagramLatencies.get((int) Math.min(datagramLatencies.size() - 1, datagramLatencies.size() * 0.95));
                p99 = datagramLatencies.get((int) Math.min(datagramLatencies.size() - 1, datagramLatencies.size() * 0.99));
            }
            return new BenchResult(goodputKiBPerSec, overhead, elapsed, maxSrtt, p95, p99, datagramLatencies.size());
        } finally {
            link.releaseAll();
            client.close();
            server.close();
            assertEquals(0L, budget.usedBytes());
        }
    }

    private static FecEngine createFec(String kind, AtomicLong now, RecoveryMemoryBudget budget) {
        if ("game-fec".equals(kind)) {
            return new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.gameFec2x4(), now::get, budget);
        }
        if ("game-replication".equals(kind)) {
            ReplicationFecEngine rep = new ReplicationFecEngine(ByteBufAllocator.DEFAULT, now::get, 38, 1, null);
            rep.setInitialCopiesForTest(2);
            return rep;
        }
        if ("weak".equals(kind)) {
            return new ReedSolomonFecEngine(ByteBufAllocator.DEFAULT, RsFecProfile.weak20x10(), now::get, budget);
        }
        return new NoopFecEngine(ByteBufAllocator.DEFAULT);
    }
}
