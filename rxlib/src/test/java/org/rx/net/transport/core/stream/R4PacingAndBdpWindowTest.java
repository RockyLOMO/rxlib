package org.rx.net.transport.core.stream;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.fec.FecEngineFactory;
import org.rx.net.transport.core.fec.NoopFecEngine;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.path.PathHealthMonitor;
import org.rx.net.transport.core.path.PathState;
import org.rx.net.transport.core.path.TransportPathManager;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPacingScheduler;
import org.rx.net.transport.core.path.UdpPacingScheduler.Lane;
import org.rx.net.transport.core.path.UdpPacingScheduler.WireKind;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R4 verification (Items 07 &amp; 08):
 * <ul>
 *   <li>Item 07: Matched dual-bucket {@link SendBudget#wireOverheadMultiplier()}, unified final-exit
 *       {@link UdpPacingScheduler} with Control &gt; Interactive &gt; Bulk priority, accurate wire rate policing,
 *       zero double-charging, zero {@code 0ms} KCP busy-spin when paced, and {@code daily} carrier pacing.</li>
 *   <li>Item 08: KCP SACK {@code ackedlen} progress when {@code sndUna} is blocked, Karn's algorithm RTT sampling,
 *       same-millisecond {@code fastAckConserve}, {@code segment.rto} clamp, and dynamic BDP-driven
 *       {@code sndWnd}/{@code rcvWnd} coordination across 50/150/250/400ms RTT with zero TCP fallback.</li>
 *   <li>Separate A/B report comparing {@code game-fec} vs {@code game-replication}.</li>
 * </ul>
 */
public class R4PacingAndBdpWindowTest {
    private static final byte[] SECRET = "r4-pacing-bdp-test-secret-32byte".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] C_NONCE = "r4-client-nonce-20by".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] S_NONCE = "r4-server-nonce!".getBytes(StandardCharsets.US_ASCII);

    @AfterEach
    void verifyGlobalBudgetClean() {
        assertEquals(0L, RecoveryMemoryBudget.GLOBAL.usedBytes(),
                "RecoveryMemoryBudget.GLOBAL must return to 0 after every test");
    }

    private static final class WireFlight {
        final long deliverAt;
        final boolean toServer;
        final ByteBuf data;

        WireFlight(long deliverAt, boolean toServer, ByteBuf data) {
            this.deliverAt = deliverAt;
            this.toServer = toServer;
            this.data = data;
        }
    }

    private static final class SimLink {
        final long oneWayMs;
        final double lossRate;
        final boolean bursty;
        final long bottleneckBps;
        final long maxQueueMs;
        final Random rng;
        final PriorityQueue<WireFlight> pq = new PriorityQueue<>(Comparator.comparingLong(p -> p.deliverAt));
        long c2sBusyUntilMicros;
        long s2cBusyUntilMicros;
        long totalOuterWireBytes;
        int burstRemaining;

        SimLink(long oneWayMs, double lossRate, boolean bursty, long bottleneckBps, long maxQueueMs, long seed) {
            this.oneWayMs = oneWayMs;
            this.lossRate = lossRate;
            this.bursty = bursty;
            this.bottleneckBps = bottleneckBps;
            this.maxQueueMs = maxQueueMs;
            this.rng = new Random(seed);
        }

        boolean shouldDrop() {
            if (lossRate <= 0.0) {
                return false;
            }
            if (!bursty) {
                return rng.nextDouble() < lossRate;
            }
            if (burstRemaining > 0) {
                burstRemaining--;
                return true;
            }
            // Start a 3-packet burst at ~lossRate/3 probability so average loss ~= lossRate
            if (rng.nextDouble() < (lossRate / 3.0)) {
                burstRemaining = 2;
                return true;
            }
            return false;
        }

        void send(long now, boolean toServer, ByteBuf pkt) {
            int bytes = pkt.readableBytes();
            totalOuterWireBytes += bytes;
            if (shouldDrop()) {
                pkt.release();
                return;
            }
            long nowMicros = now * 1000L;
            long busy = toServer ? c2sBusyUntilMicros : s2cBusyUntilMicros;
            long startMicros = Math.max(nowMicros, busy);
            if (maxQueueMs > 0 && (startMicros - nowMicros) > maxQueueMs * 1000L) {
                pkt.release();
                return;
            }
            long serMicros = bottleneckBps <= 0 ? 0L : Math.max(1L, (bytes * 1_000_000L) / bottleneckBps);
            long finishMicros = startMicros + serMicros;
            if (toServer) {
                c2sBusyUntilMicros = finishMicros;
            } else {
                s2cBusyUntilMicros = finishMicros;
            }
            pq.add(new WireFlight((finishMicros + 999L) / 1000L + oneWayMs, toServer, pkt));
        }

        void releaseAll() {
            while (!pq.isEmpty()) {
                pq.poll().data.release();
            }
        }
    }

    /**
     * Item 07: Matched dual-bucket {@link SendBudget#wireOverheadMultiplier()} does NOT collapse under RS FEC
     * or replication, and {@link SendBudget#millisUntilBytesAvailable(int, long)} returns exact refill delay.
     */
    @Test
    void sendBudgetWireOverheadMultiplierAccurateUnderRsFecAndReplication() {
        SendBudget rsWeak = new SendBudget(200_000L, 64_000L, 5_000_000L, 25);
        long now = 1_000L;
        // Simulate RS 20:10 (20 bulk packets of 1280B + 10 parity packets of 1280B per group = 1.50x wire/bulk)
        for (int g = 0; g < 15; g++) {
            for (int i = 0; i < 20; i++) {
                rsWeak.chargeBulk(1280, now);
                now += 5L;
            }
            for (int p = 0; p < 10; p++) {
                rsWeak.chargeParityOrCopy(1280, now);
            }
            now += 5L;
        }
        double weakMult = rsWeak.wireOverheadMultiplier();
        assertTrue(weakMult >= 1.42 && weakMult <= 1.58,
                "RS 20:10 wireOverheadMultiplier must stay near 1.50x (no EMA collapse), got=" + weakMult);

        SendBudget rsGame = new SendBudget(200_000L, 64_000L, 5_000_000L, 25);
        now = 2_000L;
        // Simulate RS 2:4 (2 bulk + 4 parity = 3.00x wire/bulk)
        for (int g = 0; g < 60; g++) {
            rsGame.chargeBulk(500, now);
            rsGame.chargeBulk(500, now);
            for (int p = 0; p < 4; p++) {
                rsGame.chargeParityOrCopy(500, now);
            }
            now += 10L;
        }
        double gameMult = rsGame.wireOverheadMultiplier();
        assertTrue(gameMult >= 2.85 && gameMult <= 3.15,
                "RS 2:4 wireOverheadMultiplier must stay near 3.00x, got=" + gameMult);

        // Verify exact refill wait calculation (zero busy-spin)
        SendBudget cap = new SendBudget(100_000L, 64_000L, 100_000L, 20);
        cap.chargeBulk(8192, 5_000L);
        assertEquals(0, cap.availableBulkBytes(5_000L));
        long waitMs = cap.millisUntilBytesAvailable(1000, 5_000L);
        assertEquals(10L, waitMs, "At 100,000 B/s, 1000B deficit must wait exactly 10ms");
    }

    @Test
    void interactiveFirstCopiesBorrowAtMostOneMtuWithoutSpendingControl() {
        UdpPath path = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1300; }
            @Override public boolean sendUdp(ByteBuf packet) { packet.release(); return true; }
        };
        SendBudget budget = new SendBudget(100_000L, 64_000L, 100_000L, 20);
        RecoveryMemoryBudget memory = new RecoveryMemoryBudget(8192);
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(path, budget,
                new RecoveryMemoryBudget.Slice(memory, 8192))) {
            long now = 10_000L;
            budget.chargeBulk((int) budget.maxBurstBytes(), now);
            assertTrue(scheduler.submit(Lane.INTERACTIVE, WireKind.INTERACTIVE,
                    Unpooled.buffer(200).writeZero(200), 50, now));
            assertEquals(200L, budget.totalInteractiveChargedBytes(), "no bulk backlog needed");
            ByteBuf copy = Unpooled.buffer(300).writeZero(300);
            assertFalse(scheduler.submit(Lane.INTERACTIVE, WireKind.PARITY_OR_COPY, copy, 50, now));
            assertEquals(0, copy.refCnt());
            assertEquals(1L, scheduler.shedParityDrops());
            assertTrue(scheduler.submit(Lane.INTERACTIVE, WireKind.INTERACTIVE,
                    Unpooled.buffer(1100).writeZero(1100), 50, now));
            assertEquals(path.wireMtu(), budget.totalInteractiveChargedBytes());
            assertEquals(0L, budget.totalParityChargedBytes());
            assertTrue(budget.hasControlTokens(8192, now));
            assertTrue(scheduler.submit(Lane.BULK, WireKind.BULK_DATA,
                    Unpooled.buffer(1000).writeZero(1000), 0, now));
            assertTrue(scheduler.submit(Lane.INTERACTIVE, WireKind.INTERACTIVE,
                    Unpooled.buffer(200).writeZero(200), 50, now));
            assertEquals(2L, scheduler.nextDelayMillis(now));
            scheduler.drain(now + 1);
            assertEquals(1300L, budget.totalInteractiveChargedBytes());
            assertEquals(1L, scheduler.nextDelayMillis(now + 1));
            scheduler.drain(now + 2);
            assertEquals(1500L, budget.totalInteractiveChargedBytes());
            assertEquals(0L, budget.totalControlChargedBytes());
            ByteBuf stale = Unpooled.buffer(200).writeZero(200);
            assertTrue(scheduler.submit(Lane.INTERACTIVE, WireKind.INTERACTIVE, stale, 20, now + 2));
            scheduler.drain(now + 30);
            assertEquals(1L, scheduler.sentBulkPackets());
            assertEquals(1L, scheduler.expiredInteractiveDrops());
            assertEquals(0, stale.refCnt());
            assertTrue(scheduler.submit(Lane.INTERACTIVE, WireKind.PARITY_OR_COPY,
                    Unpooled.buffer(300).writeZero(300), 50, now + 30));
            assertEquals(300L, budget.totalParityChargedBytes());
            assertEquals(0L, memory.usedBytes());
            assertEquals(-1L, scheduler.nextDelayMillis(now + 30));
        }
    }

    /**
     * Item 07: Unified {@link UdpPacingScheduler} at UDP carrier exit accurately polices outer wire rate,
     * never double-charges, prioritizes CONTROL &gt; INTERACTIVE &gt; BULK, expires stale unreliable datagrams
     * without dropping reliable KCP data, eliminates KCP 0ms busy-spin, and runs cleanly on {@code daily}.
     */
    @Test
    void carrierPacingSchedulerEnforcesWireCapPrioritiesAndEliminatesBusySpin() {
        List<String> sentOrder = new ArrayList<>();
        AtomicLong sentBytes = new AtomicLong();
        UdpPath capturePath = new UdpPath() {
            @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
            @Override public int wireMtu() { return 1300; }
            @Override public boolean sendUdp(ByteBuf packet) {
                try {
                    sentBytes.addAndGet(packet.readableBytes());
                    sentOrder.add(packet.toString(StandardCharsets.US_ASCII).substring(0, 4));
                    return true;
                } finally {
                    packet.release();
                }
            }
            @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
            @Override public void close() {}
        };

        SendBudget budget = new SendBudget(100_000L, 64_000L, 100_000L, 20);
        try (UdpPacingScheduler scheduler = new UdpPacingScheduler(capturePath, budget)) {
            long now = 10_000L;
            // Drain initial burst (8192B) with 10 bulk packets of 1200B -> 6 send immediately, 4 queue!
            for (int i = 0; i < 10; i++) {
                ByteBuf p = Unpooled.copiedBuffer(padded("BULK", 1200), StandardCharsets.US_ASCII);
                scheduler.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.BULK_DATA, p, 0, now);
            }
            assertTrue(scheduler.queuedPacketCount() > 0, "Excess bulk packets must queue smoothly under cap");
            long delay = scheduler.nextDelayMillis(now);
            assertTrue(delay >= 1L, "Paced bulk queue must report positive refill delay, got=" + delay);

            // Submit CONTROL and INTERACTIVE packets while BULK is queued -> MUST jump ahead of BULK!
            ByteBuf ctrl = Unpooled.copiedBuffer(padded("CTRL", 64), StandardCharsets.US_ASCII);
            ByteBuf inter = Unpooled.copiedBuffer(padded("INTR", 200), StandardCharsets.US_ASCII);
            ByteBuf staleInter = Unpooled.copiedBuffer(padded("STAL", 200), StandardCharsets.US_ASCII);
            scheduler.submit(UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL, ctrl, 0, now);
            scheduler.submit(UdpPacingScheduler.Lane.INTERACTIVE, UdpPacingScheduler.WireKind.INTERACTIVE, inter, 150, now);
            // Enqueue another interactive packet whose TTL will expire before drain if tokens are held back
            scheduler.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.PARITY_OR_COPY, staleInter, 30, now);

            // Control and interactive must have been sent before the queued bulk packets finish!
            int ctrlIdx = sentOrder.indexOf("CTRL");
            int interIdx = sentOrder.indexOf("INTR");
            assertTrue(ctrlIdx >= 0, "CONTROL packet must be sent immediately without bulk starvation");
            assertTrue(interIdx >= 0, "INTERACTIVE packet must jump ahead of queued bulk");

            // Advance 50ms -> stale parity (TTL=30ms) expires cleanly; all reliable BULK_DATA still deliver!
            for (int step = 0; step < 30; step++) {
                now += 10L;
                scheduler.drain(now);
            }
            assertEquals(0, scheduler.queuedPacketCount(), "All remaining bulk packets must drain");
            assertTrue(scheduler.expiredInteractiveDrops() >= 1, "Expired TTL=30ms unreliable packet must drop");
            long bulkCount = sentOrder.stream().filter("BULK"::equals).count();
            assertEquals(10L, bulkCount, "Reliable KCP BULK_DATA packets must NEVER be silently dropped");
            assertEquals(sentBytes.get(), budget.totalWireChargedBytes(),
                    "Single-source outer wire accounting: zero double-charging");
            assertEquals(-1L, scheduler.nextDelayMillis(now), "Idle scheduler must return -1 (zero wakeups)");
        }

        // Verify KcpCore.check(now) NEVER busy-spins at 0ms when paced!
        AtomicLong kcpClock = new AtomicLong(50_000L);
        SendBudget kcpBudget = new SendBudget(64_000L, 64_000L, 64_000L, 10);
        BdpPacingCongestionControl cc = new BdpPacingCongestionControl(kcpBudget, 1.5, 8, 256, false, kcpClock::get);
        KcpCore kcp = new KcpCore(1, (buf, c) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            kcp.nodelay(1, 10, 2, 0);
            kcp.wndSize(128, 128);
            kcp.setCongestionControl(cc);
            kcp.update((int) kcpClock.get());
            byte[] payload = new byte[40_000];
            kcp.send(payload, 0, payload.length);
            kcp.flushNow((int) kcpClock.get());
            assertTrue(kcp.isPacedOut(), "Large burst under 64 KiB/s cap must engage pacing");
            int nextTs = kcp.check((int) kcpClock.get());
            int wait = KcpCore.itimediff(nextTs, (int) kcpClock.get());
            assertTrue(wait >= 1, "Paced KcpCore.check() must NOT return 0ms busy-spin, got=" + wait);
        } finally {
            kcp.release();
        }

        // Verify daily profile also uses unified UdpPacingScheduler at carrier exit
        RecoveryMemoryBudget mem = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 100L, RssProfile.DAILY.adaptiveId, UdpCarrierMode.DIRECT, true, false, C_NONCE, S_NONCE);
        try (TransportPathManager dailyMgr = new TransportPathManager(
                false, RssProfile.DAILY.adaptiveId, RssProfile.DAILY.configName, UdpCarrierMode.DIRECT,
                100L, 100, KcpProfileParams.daily(), auth,
                FecEngineFactory.forStream(RssProfile.DAILY, ByteBufAllocator.DEFAULT, kcpClock::get, true, mem),
                FecEngineFactory.forDatagram(RssProfile.DAILY, ByteBufAllocator.DEFAULT, kcpClock::get, true, mem),
                new UdpPath() {
                    @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                    @Override public int wireMtu() { return 1300; }
                    @Override public boolean sendUdp(ByteBuf packet) { packet.release(); return true; }
                    @Override public void updateVerifiedPeer(InetSocketAddress newPeer) {}
                    @Override public void close() {}
                },
                null, new PathHealthMonitor(),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) { data.release(); }
                }, ByteBufAllocator.DEFAULT, mem, kcpClock::get, new Random(1))) {
            assertNotNull(dailyMgr.sendBudget(), "daily profile must have carrier SendBudget");
            assertNotNull(dailyMgr.pacingScheduler(), "daily profile must have unified UdpPacingScheduler");
        }
        assertEquals(0L, mem.usedBytes());
    }

    /**
     * Item 08: Verify KCP core fixes — SACK {@code ackedlen} delivery while {@code sndUna} is blocked by 1 lost
     * packet, Karn's algorithm on {@code strictRttSampling}, same-millisecond {@code fastAckConserve}, and
     * {@code segment.rto} clamp to {@code IKCP_RTO_MAX}.
     */
    @Test
    void kcpCoreSackProgressKarnsRttSameMsFastAckAndRtoClamp() {
        AtomicInteger onAckCallsWhileUnaBlocked = new AtomicInteger();
        AtomicInteger onAckBytesWhileUnaBlocked = new AtomicInteger();
        AtomicInteger rttSamples = new AtomicInteger();
        List<ByteBuf> c2s = new ArrayList<>();
        List<ByteBuf> s2c = new ArrayList<>();

        KcpCore sender = new KcpCore(42, (buf, k) -> c2s.add(buf), ByteBufAllocator.DEFAULT);
        KcpCore receiver = new KcpCore(42, (buf, k) -> s2c.add(buf), ByteBufAllocator.DEFAULT);
        try {
            sender.nodelay(1, 10, 2, 0);
            receiver.nodelay(1, 10, 2, 0);
            sender.setStream(true);
            receiver.setStream(true);
            sender.setStrictRttSampling(true);
            sender.setFastAckConserve(true);
            sender.wndSize(64, 64);
            receiver.wndSize(64, 64);

            sender.setCongestionControl(new KcpCongestionControl() {
                @Override public String name() { return "test-probe"; }
                @Override public boolean init(KcpCore kcp) { kcp.setCwnd(64); return true; }
                @Override public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
                    if (kcp.sndUna() == 0 && ackedBytes > 0) {
                        onAckCallsWhileUnaBlocked.incrementAndGet();
                        onAckBytesWhileUnaBlocked.addAndGet(ackedBytes);
                    }
                }
                @Override public void onRtt(KcpCore kcp, int rtt) {
                    rttSamples.incrementAndGet();
                }
            });

            int now = 1_000;
            sender.update(now);
            receiver.update(now);

            // Send 6 full segments in the SAME millisecond (ts == 1000)
            byte[] data = new byte[sender.mss() * 6];
            Arrays.fill(data, (byte) 0x33);
            sender.send(data, 0, data.length);
            sender.flushNow(now);
            assertEquals(6, c2s.size());

            // Drop segment #0 (blocks sndUna == 0!) and deliver segments #1..#2 first, then #3..#5
            // (all 6 segments share the exact same ts=1000, testing fastAckConserve >= across 2 ACK packets)
            now = 1_050;
            receiver.update(now);
            c2s.get(0).release();
            for (int i = 1; i <= 2; i++) {
                ByteBuf p = c2s.get(i);
                try { receiver.input(p); } finally { p.release(); }
            }
            receiver.flushNow(now);
            List<ByteBuf> ackWave1 = new ArrayList<>(s2c);
            s2c.clear();

            for (int i = 3; i < c2s.size(); i++) {
                ByteBuf p = c2s.get(i);
                try { receiver.input(p); } finally { p.release(); }
            }
            c2s.clear();
            receiver.flushNow(now);
            List<ByteBuf> ackWave2 = new ArrayList<>(s2c);
            s2c.clear();

            // Deliver both ACK waves back to sender at t=1100
            now = 1_100;
            sender.setCurrent(now);
            for (ByteBuf ackPkt : ackWave1) {
                try { sender.input(ackPkt); } finally { ackPkt.release(); }
            }
            for (ByteBuf ackPkt : ackWave2) {
                try { sender.input(ackPkt); } finally { ackPkt.release(); }
            }

            assertEquals(0, sender.sndUna(), "Segment #0 is still lost so sndUna stays 0");
            assertTrue(onAckCallsWhileUnaBlocked.get() >= 1,
                    "cc.onAck() MUST receive SACK progress even when sndUna is blocked by 1 lost segment");
            assertTrue(onAckBytesWhileUnaBlocked.get() >= sender.mss() * 5,
                    "SACKed bytes must be reported accurately, got=" + onAckBytesWhileUnaBlocked.get());
            assertTrue(rttSamples.get() >= 1, "First-transmission ACKs must sample RTT");

            // Fast retransmit for segment #0 must fire despite all 6 segments sharing same ts=1000!
            sender.flushNow(now);
            assertTrue(sender.txFastRetransmitSegments() >= 1,
                    "fastAckConserve must use >= so same-millisecond bursts still trigger fast retransmit");

            // Deliver the retransmitted segment #0 (xmit == 2) -> Karn's algorithm MUST NOT sample its RTT!
            int rttSamplesBeforeRetxAck = rttSamples.get();
            now = 1_500;
            receiver.update(now);
            for (ByteBuf p : c2s) {
                try { receiver.input(p); } finally { p.release(); }
            }
            c2s.clear();
            receiver.flushNow(now);
            now = 1_550;
            sender.setCurrent(now);
            for (ByteBuf ackPkt : s2c) {
                try { sender.input(ackPkt); } finally { ackPkt.release(); }
            }
            s2c.clear();
            assertEquals(rttSamplesBeforeRetxAck, rttSamples.get(),
                    "Karn's algorithm: retransmitted segment (xmit>=2) ACK MUST NOT update RTT");

            // Verify RTO backoff clamps to IKCP_RTO_MAX (60000ms) under repeated blackhole timeouts
            byte[] probe = new byte[100];
            sender.send(probe, 0, probe.length);
            sender.flushNow(now);
            c2s.forEach(ByteBuf::release);
            c2s.clear();
            for (int i = 0; i < 15; i++) {
                now += 65_000;
                sender.update(now);
                c2s.forEach(ByteBuf::release);
                c2s.clear();
            }
            assertTrue(sender.rto() <= KcpCore.IKCP_RTO_MAX, "RTO must never exceed IKCP_RTO_MAX");
        } finally {
            c2s.forEach(ByteBuf::release);
            s2c.forEach(ByteBuf::release);
            sender.release();
            receiver.release();
        }
    }

    /**
     * Item 08: Dynamic BDP window grows {@code weak} above static 512 on high-RTT high-loss links (50/150/250/400ms),
     * beats static 512 on 250–400ms RTT with ZERO TCP fallback, and shrinks cleanly under global memory pressure.
     */
    @Test
    void bdpDynamicWindowScalesAcrossHighRttLossAndRespectsGlobalMemoryPressure() throws Exception {
        // 1. Compare static 512 vs 1024 vs dynamic 512->2048 on sustained 6 MiB transfer at 400ms RTT (200ms one-way),
        // 10% random loss, 8 MiB/s link (BDP = 3.2 MiB > 512 segs = 632 KiB, so static 512 is genuinely window-bound!)
        int bytes = 6 * 1024 * 1024;
        TransferResult w512 = runWeakTransfer(
                KcpProfileParams.weak().withWindowBounds(512, 512, 1024, 1024),
                bytes, 200L, 0.10, 8L * 1024 * 1024, 500L, 40401L);
        TransferResult w1024 = runWeakTransfer(
                KcpProfileParams.weak().withWindowBounds(1024, 1024, 1024, 1024),
                bytes, 200L, 0.10, 8L * 1024 * 1024, 500L, 40401L);
        TransferResult wDyn = runWeakTransfer(
                KcpProfileParams.weak(), // 512 initial -> dynamic up to 2048!
                bytes, 200L, 0.10, 8L * 1024 * 1024, 500L, 40401L);

        System.out.printf("R4 BDP Window 400ms/10%% loss (6 MiB): static512=%.1f KiB/s (peakWnd=%d), "
                        + "static1024=%.1f KiB/s (peakWnd=%d), dynamic512->2048=%.1f KiB/s (peakWnd=%d, grows=%d)%n",
                w512.goodputKiBps, w512.peakSndWnd,
                w1024.goodputKiBps, w1024.peakSndWnd,
                wDyn.goodputKiBps, wDyn.peakSndWnd, wDyn.windowGrowCount);

        assertEquals(0L, wDyn.fallbackCount, "High RTT + 10% loss MUST NOT trigger TCP fallback");
        assertEquals(0L, wDyn.tcpBusinessBytes, "Zero TCP business bytes during sustained UDP transfer");
        assertTrue(wDyn.peakSndWnd > 1024, "Dynamic BDP window must grow above 1024 on 400ms RTT high-BDP link, got=" + wDyn.peakSndWnd);
        assertTrue(wDyn.goodputKiBps > w512.goodputKiBps * 1.25,
                "Dynamic BDP window (" + wDyn.goodputKiBps + " KiB/s) must significantly outperform static 512 ("
                        + w512.goodputKiBps + " KiB/s) on 400ms RTT");

        // 2. Verify across 50ms / 150ms / 250ms / 400ms RTT + 5%..25% bidirectional loss with zero fallback and exact SHA-256
        long[] oneWays = {25L, 75L, 125L, 200L};
        double[] losses = {0.05, 0.10, 0.20, 0.25};
        double[] minGoodputs = {500.0, 300.0, 150.0, 100.0};
        for (int i = 0; i < oneWays.length; i++) {
            TransferResult r = runWeakTransfer(KcpProfileParams.weak(), 512 * 1024,
                    oneWays[i], losses[i], 3L * 1024 * 1024, 500L, 50501L + i);
            assertEquals(0L, r.fallbackCount, "Zero TCP fallback at RTT=" + (oneWays[i] * 2) + "ms loss=" + losses[i]);
            assertEquals(0L, r.tcpBusinessBytes);
            assertTrue(r.goodputKiBps > minGoodputs[i],
                    "Sustained goodput too low at RTT=" + (oneWays[i] * 2) + "ms loss=" + losses[i] + ": " + r.goodputKiBps);
        }

        // 3. Verify global RecoveryMemoryBudget pressure triggers hysteretic window shrink!
        RecoveryMemoryBudget tightGlobal = new RecoveryMemoryBudget(4L * 1024L * 1024L);
        AtomicLong clk = new AtomicLong(1_000L);
        try (KcpEngine engine = new KcpEngine(99, 1256, KcpProfileParams.weak(),
                (buf, k) -> buf.release(),
                new KcpEngine.Listener() {
                    @Override public void onData(ByteBuf data) { data.release(); }
                }, ByteBufAllocator.DEFAULT, tightGlobal, clk::get)) {
            // First grow window under high BDP with plenty of memory
            for (int step = 0; step < 6; step++) {
                clk.addAndGet(300L);
                engine.coordinateBdpWindow(4.0 * 1024 * 1024, 300, clk.get());
            }
            int grown = engine.kcp().sndWnd();
            assertTrue(grown > 512, "Window must grow under high BDP, got=" + grown);

            // Now saturate 85% of global memory budget -> window MUST shrink gracefully!
            long hogBytes = (long) (tightGlobal.dataLimitBytes() * 0.85);
            assertTrue(tightGlobal.tryReserve(hogBytes));
            try {
                for (int step = 0; step < 8; step++) {
                    clk.addAndGet(300L);
                    engine.coordinateBdpWindow(4.0 * 1024 * 1024, 300, clk.get());
                }
                assertTrue(engine.kcp().sndWnd() < grown,
                        "Window must shrink under global memory pressure (>75%), grown=" + grown + ", now=" + engine.kcp().sndWnd());
                assertTrue(engine.windowShrinkCount() >= 1);
            } finally {
                tightGlobal.release(hogBytes);
            }
        }
        assertEquals(0L, tightGlobal.usedBytes());
    }

    /**
     * Separate A/B comparison of {@code game-fec} (RS 2:4) vs {@code game-replication} (adaptive 1–3x copies):
     * deadline delivery rate, P50/P95/P99/Max latency, and outer wire bytes.
     */
    @Test
    void gameFecVsGameReplicationSeparateAbComparisonReport() {
        GameAbResult fecRandom = runGameAb(RssProfile.GAME_FEC, 0.10, false, 70701L);
        GameAbResult repRandom = runGameAb(RssProfile.GAME_REPLICATION, 0.10, false, 70701L);
        GameAbResult fecBurst = runGameAb(RssProfile.GAME_FEC, 0.15, true, 70702L);
        GameAbResult repBurst = runGameAb(RssProfile.GAME_REPLICATION, 0.15, true, 70702L);

        System.out.printf("R4 A/B [10%% random, 100ms RTT] game-fec: deliv=%.1f%%, deadline150ms=%.1f%%, "
                        + "P50=%dms P95=%dms P99=%dms Max=%dms, wire=%dB%n",
                fecRandom.deliveryPct, fecRandom.deadline150Pct,
                fecRandom.p50Ms, fecRandom.p95Ms, fecRandom.p99Ms, fecRandom.maxMs, fecRandom.wireBytes);
        System.out.printf("R4 A/B [10%% random, 100ms RTT] game-replication: deliv=%.1f%%, deadline150ms=%.1f%%, "
                        + "P50=%dms P95=%dms P99=%dms Max=%dms, wire=%dB%n",
                repRandom.deliveryPct, repRandom.deadline150Pct,
                repRandom.p50Ms, repRandom.p95Ms, repRandom.p99Ms, repRandom.maxMs, repRandom.wireBytes);
        System.out.printf("R4 A/B [15%% burst,  100ms RTT] game-fec: deliv=%.1f%%, deadline150ms=%.1f%%, "
                        + "P50=%dms P95=%dms P99=%dms Max=%dms, wire=%dB%n",
                fecBurst.deliveryPct, fecBurst.deadline150Pct,
                fecBurst.p50Ms, fecBurst.p95Ms, fecBurst.p99Ms, fecBurst.maxMs, fecBurst.wireBytes);
        System.out.printf("R4 A/B [15%% burst,  100ms RTT] game-replication: deliv=%.1f%%, deadline150ms=%.1f%%, "
                        + "P50=%dms P95=%dms P99=%dms Max=%dms, wire=%dB%n",
                repBurst.deliveryPct, repBurst.deadline150Pct,
                repBurst.p50Ms, repBurst.p95Ms, repBurst.p99Ms, repBurst.maxMs, repBurst.wireBytes);

        assertTrue(fecRandom.deliveryPct >= 95.0, "game-fec 10% random delivery must be >=95%");
        assertTrue(repRandom.deliveryPct >= 95.0, "game-replication 10% random delivery must be >=95%");
        assertTrue(fecBurst.deliveryPct >= 90.0, "game-fec 15% burst delivery must be >=90%");
        assertTrue(repBurst.deliveryPct >= 88.0, "game-replication 15% burst delivery must be >=88%");
        assertTrue(fecRandom.p95Ms <= 120L && repRandom.p95Ms <= 120L, "P95 latency must stay low on 50ms one-way");
    }

    /**
     * R5: Deterministic regression reproducing receiver-limited upload overflow (170ms RTT, 4.5 MB/s RX cap,
     * 400ms deep SO_RCVBUF &amp; 60ms shallow buffer) through {@link SharedSessionCongestionControl} +
     * {@link SendBudget} + {@link KcpEngine} + {@link ReedSolomonFecEngine}. Verifies bounded wire amplification,
     * bounded retransmit rate, and zero runaway SendBudget lock.
     */
    @Test
    void sharedCcPreventsReceiverOverflowRetransmitAmplificationStorm() throws Exception {
        for (long maxQueueMs : new long[]{400L, 60L}) {
            ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
            RecoveryMemoryBudget mem = new RecoveryMemoryBudget(32L * 1024 * 1024);
            AtomicLong now = new AtomicLong(10_000L);
            Random rng = new Random(20261228L);
            PriorityQueue<WireFlight> pq = new PriorityQueue<>(Comparator.comparingLong(f -> f.deliverAt));
            long[] busyUs = {0L};
            long[] totalWireTx = {0L};
            long[] rxDrops = {0L};
            long rxWireCapBps = 4_500_000L;
            long oneWayMs = 85L;

            SendBudget cBudget = new SendBudget(4L * 1024 * 1024, SendBudget.MIN_RATE_BYTES_PER_SEC,
                    SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15, 64L * 1024);
            SharedSessionCongestionControl sharedCc = new SharedSessionCongestionControl(
                    cBudget, 2.0, 8, 2048, false, now::get, () -> 1);
            UdpPacingScheduler cSched = new UdpPacingScheduler(new UdpPath() {
                @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                @Override public int wireMtu() { return 1300; }
                @Override public boolean sendUdp(ByteBuf packet) {
                    int len = packet.readableBytes();
                    totalWireTx[0] += len + 28;
                    long nowUs = now.get() * 1000L;
                    long startUs = Math.max(nowUs, busyUs[0]);
                    if ((startUs - nowUs) > maxQueueMs * 1000L) {
                        rxDrops[0]++;
                        packet.release();
                        return true;
                    }
                    long serUs = Math.max(1L, (len * 1_000_000L) / rxWireCapBps);
                    busyUs[0] = startUs + serUs;
                    pq.add(new WireFlight((busyUs[0] + 999L) / 1000L + oneWayMs, true, packet));
                    return true;
                }
            }, cBudget);

            org.rx.net.transport.core.fec.FecEngine cFec = FecEngineFactory.forStream(RssProfile.WEAK, alloc, now::get, true, mem);
            org.rx.net.transport.core.fec.FecEngine sFec = FecEngineFactory.forStream(RssProfile.WEAK, alloc, now::get, true, mem);
            cFec.setWireHeadroom(4);
            sFec.setWireHeadroom(4);
            org.rx.net.transport.core.wire.NativeProtocol.SessionPacketAuth cAuth =
                    org.rx.net.transport.core.wire.NativeProtocol.SessionPacketAuth.derive(
                            SECRET, 3001L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, false, C_NONCE, S_NONCE);
            org.rx.net.transport.core.wire.NativeProtocol.SessionPacketAuth sAuth =
                    org.rx.net.transport.core.wire.NativeProtocol.SessionPacketAuth.derive(
                            SECRET, 3001L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, true, C_NONCE, S_NONCE);

            int kcpMtu = 1300 - org.rx.net.transport.core.wire.NativeProtocol.ENVELOPE_OVERHEAD_BYTES - 4 - 10;
            KcpProfileParams weakMux = KcpProfileParams.weak().withWindowBounds(1024, 2048, 1024, 2048);
            AtomicLong rxDeliv = new AtomicLong();
            KcpEngine client = new KcpEngine(1, kcpMtu, weakMux, (pkt, core) -> {
                try {
                    if (core.isLastOutputControlOnly()) {
                        ByteBuf s = cAuth.sealTaggedWithHeadroom(alloc,
                                org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_KCP_CTRL, 1, 1, pkt);
                        cSched.submit(Lane.CONTROL, WireKind.CONTROL, s, 0, now.get());
                    } else {
                        cFec.encodeKcp(pkt, core.isLastOutputRetransmitOnly(), fOut -> {
                            try {
                                boolean parity = cFec.isParityOrExtraCopy(fOut);
                                ByteBuf s = cAuth.sealTaggedWithHeadroom(alloc,
                                        org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_KCP_DATA, 1, 1, fOut);
                                cSched.submit(Lane.BULK, parity ? WireKind.PARITY_OR_COPY : WireKind.BULK_DATA, s, 0, now.get());
                            } finally {
                                fOut.release();
                            }
                        });
                    }
                } finally {
                    pkt.release();
                }
            }, ByteBuf::release, alloc, mem, now::get);
            client.setWireHeadroom(cFec.kcpHeadroomBytes());
            client.setCongestionControl(sharedCc.newStreamAdapter(2048));
            client.setSendGate(new KcpCore.SendGate() {
                @Override public boolean canEmit(int bytes) {
                    return cSched.tryReserveReliable(bytes + 52, now.get());
                }
                @Override public void onFlushComplete() {
                    cSched.releaseUnspentReliableReservations();
                }
            });
            KcpEngine server = new KcpEngine(1, kcpMtu, weakMux, (pkt, core) -> {
                try {
                    ByteBuf s = sAuth.sealTaggedWithHeadroom(alloc,
                            org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_KCP_CTRL, 1, 1, pkt);
                    pq.add(new WireFlight(now.get() + oneWayMs, false, s));
                } finally {
                    pkt.release();
                }
            }, d -> { rxDeliv.addAndGet(d.readableBytes()); d.release(); }, alloc, mem, now::get);
            server.setWireHeadroom(sFec.kcpHeadroomBytes());

            UdpFirstProtocol.PacketAuth.DecodedPacket dec = new UdpFirstProtocol.PacketAuth.DecodedPacket();
            ByteBuf src = alloc.directBuffer(16384).writeZero(16384);
            long startMs = now.get(), nextBdp = startMs + 250L, nextSample = startMs + 200L;
            long budgetSum = 0L, budgetSamples = 0L;
            try {
                while ((now.get() - startMs) < 12_000L) {
                    while (client.isWritable()) {
                        src.setIndex(0, 16384);
                        if (client.write(src) <= 0) break;
                    }
                    client.tick(now.get());
                    cFec.tick(now.get(), fOut -> {
                        try {
                            ByteBuf s = cAuth.sealTaggedWithHeadroom(alloc,
                                    org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_KCP_DATA, 1, 1, fOut);
                            cSched.submit(Lane.BULK, WireKind.PARITY_OR_COPY, s, 0, now.get());
                        } finally { fOut.release(); }
                    }, null);
                    cSched.drain(now.get());
                    server.tick(now.get());
                    sFec.tick(now.get(), null, ctrl -> {
                        try {
                            ByteBuf s = sAuth.sealTaggedWithHeadroom(alloc,
                                    org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_FEC_CTRL, 1, 1, ctrl);
                            pq.add(new WireFlight(now.get() + oneWayMs, false, s));
                        } finally { ctrl.release(); }
                    });
                    if (now.get() >= nextBdp) {
                        nextBdp += 250L;
                        client.coordinateBdpWindow(sharedCc.deliveryRateBytesPerSec(), sharedCc.effectiveSrttMillis(), now.get());
                        server.coordinateBdpWindow(sharedCc.deliveryRateBytesPerSec(), sharedCc.effectiveSrttMillis(), now.get());
                    }
                    while (!pq.isEmpty() && pq.peek().deliverAt <= now.get()) {
                        WireFlight f = pq.poll();
                        try {
                            if (f.toServer) {
                                if (sAuth.open(alloc, f.data, false, dec)) {
                                    try {
                                        dec.payload.skipBytes(4);
                                        if (dec.pktType == org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_KCP_DATA) {
                                            sFec.decode(dec.payload, kIn -> {
                                                try { server.inputWire(kIn); } finally { kIn.release(); }
                                            }, ctrl -> {
                                                try {
                                                    ByteBuf s = sAuth.sealTaggedWithHeadroom(alloc,
                                                            org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_FEC_CTRL, 1, 1, ctrl);
                                                    pq.add(new WireFlight(now.get() + oneWayMs, false, s));
                                                } finally { ctrl.release(); }
                                            });
                                        } else {
                                            server.inputWire(dec.payload);
                                        }
                                    } finally { dec.payload.release(); }
                                }
                            } else if (cAuth.open(alloc, f.data, false, dec)) {
                                try {
                                    dec.payload.skipBytes(4);
                                    if (dec.pktType == org.rx.net.transport.core.wire.NativeProtocol.PKT_STREAM_FEC_CTRL) {
                                        cFec.onControl(dec.payload, null);
                                    } else {
                                        client.inputWire(dec.payload);
                                    }
                                } finally { dec.payload.release(); }
                            }
                        } finally { f.data.release(); }
                    }
                    if (now.get() >= nextSample) {
                        nextSample += 200L;
                        budgetSum += cBudget.rateBytesPerSec();
                        budgetSamples++;
                    }
                    now.addAndGet(2L);
                }
                double ipMult = (double) totalWireTx[0] / Math.max(1L, rxDeliv.get());
                double goodputKiBps = (rxDeliv.get() / 1024.0) / 12.0;
                double avgBudgetKiBps = (budgetSum / Math.max(1L, budgetSamples)) / 1024.0;
                long txData = client.kcp().txDataBytes();
                long txRetx = client.kcp().txRetransmitBytes() + client.kcp().txFastRetransmitBytes();
                double retxPct = txRetx * 100.0 / Math.max(1L, txData - txRetx);
                assertTrue(goodputKiBps >= 2_800.0,
                        "buf=" + maxQueueMs + "ms goodput must utilize receiver cap cleanly, got=" + goodputKiBps);
                assertTrue(ipMult <= 1.55,
                        "buf=" + maxQueueMs + "ms IP amplification must stay bounded (was 1.72-2.25x), got=" + ipMult);
                assertTrue(avgBudgetKiBps <= 5_600.0,
                        "buf=" + maxQueueMs + "ms SendBudget must track 4.4MiB/s receiver cap, got=" + avgBudgetKiBps);
                assertTrue(retxPct <= 35.0,
                        "buf=" + maxQueueMs + "ms retransmit ratio must stay bounded (was 40-88%), got=" + retxPct);
                if (maxQueueMs >= 400L) {
                    assertTrue(rxDrops[0] <= 200L,
                            "400ms buffer must avoid socket overflow storm (was 11,200 drops), got=" + rxDrops[0]);
                }
            } finally {
                src.release();
                while (!pq.isEmpty()) pq.poll().data.release();
                cSched.close();
                client.close();
                server.close();
                cFec.close();
                sFec.close();
            }
            assertEquals(0L, mem.usedBytes(), "RecoveryMemoryBudget must return to 0");
        }
    }

    private static final class TransferResult {
        final double goodputKiBps;
        final int peakSndWnd;
        final long windowGrowCount;
        final long fallbackCount;
        final long tcpBusinessBytes;

        TransferResult(double goodputKiBps, int peakSndWnd, long windowGrowCount, long fallbackCount, long tcpBusinessBytes) {
            this.goodputKiBps = goodputKiBps;
            this.peakSndWnd = peakSndWnd;
            this.windowGrowCount = windowGrowCount;
            this.fallbackCount = fallbackCount;
            this.tcpBusinessBytes = tcpBusinessBytes;
        }
    }

    private TransferResult runWeakTransfer(KcpProfileParams params, int totalBytes, long oneWayMs,
                                           double lossRate, long bottleneckBps, long maxQueueMs, long seed) throws Exception {
        AtomicLong nowMs = new AtomicLong(1_000L);
        SimLink link = new SimLink(oneWayMs, lossRate, false, bottleneckBps, maxQueueMs, seed);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(16L * 1024L * 1024L);

        byte[] source = new byte[totalBytes];
        new Random(seed ^ 0x55AA55L).nextBytes(source);
        MessageDigest rxDigest = MessageDigest.getInstance("SHA-256");
        AtomicInteger rxBytes = new AtomicInteger();

        UdpFirstProtocol.PacketAuth cAuth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 888L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, false, C_NONCE, S_NONCE);
        UdpFirstProtocol.PacketAuth sAuth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 888L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, true, true, C_NONCE, S_NONCE);

        try (TransportPathManager client = new TransportPathManager(
                false, RssProfile.WEAK.adaptiveId, RssProfile.WEAK.configName, UdpCarrierMode.DIRECT,
                888L, 888, params, cAuth,
                FecEngineFactory.forStream(RssProfile.WEAK, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                new NoopFecEngine(ByteBufAllocator.DEFAULT),
                new UdpPath() {
                    @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                    @Override public int wireMtu() { return 1300; }
                    @Override public boolean sendUdp(ByteBuf pkt) { link.send(nowMs.get(), true, pkt); return true; }
                    @Override public void updateVerifiedPeer(InetSocketAddress p) {}
                    @Override public void close() {}
                },
                null, new PathHealthMonitor(20_000L, 1_000L, new Random(seed)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) { data.release(); }
                }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(seed));
             TransportPathManager server = new TransportPathManager(
                     true, RssProfile.WEAK.adaptiveId, RssProfile.WEAK.configName, UdpCarrierMode.DIRECT,
                     888L, 888, params, sAuth,
                     FecEngineFactory.forStream(RssProfile.WEAK, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                     new NoopFecEngine(ByteBufAllocator.DEFAULT),
                     new UdpPath() {
                         @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                         @Override public int wireMtu() { return 1300; }
                         @Override public boolean sendUdp(ByteBuf pkt) { link.send(nowMs.get(), false, pkt); return true; }
                         @Override public void updateVerifiedPeer(InetSocketAddress p) {}
                         @Override public void close() {}
                     },
                     null, new PathHealthMonitor(20_000L, 1_000L, new Random(seed + 1)),
                     new TransportPathManager.Listener() {
                         @Override public void onStreamData(ByteBuf data) {
                             try {
                                 byte[] tmp = new byte[data.readableBytes()];
                                 data.readBytes(tmp);
                                 rxDigest.update(tmp);
                                 rxBytes.addAndGet(tmp.length);
                             } finally {
                                 data.release();
                             }
                         }
                     }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(seed + 1))) {

            int offset = 0;
            long startMs = nowMs.get();
            long maxEndMs = startMs + 60_000L;
            while (rxBytes.get() < totalBytes && nowMs.get() < maxEndMs) {
                while (offset < totalBytes && client.isWritable()) {
                    int chunk = Math.min(16384, totalBytes - offset);
                    ByteBuf slice = Unpooled.wrappedBuffer(source, offset, chunk);
                    int accepted = client.writeStream(slice);
                    slice.release();
                    if (accepted <= 0) {
                        break;
                    }
                    offset += accepted;
                }
                client.tick(nowMs.get());
                server.tick(nowMs.get());
                while (!link.pq.isEmpty() && link.pq.peek().deliverAt <= nowMs.get()) {
                    WireFlight wf = link.pq.poll();
                    try {
                        if (wf.toServer) {
                            server.onUdpPacket(wf.data, null);
                        } else {
                            client.onUdpPacket(wf.data, null);
                        }
                    } finally {
                        wf.data.release();
                    }
                }
                nowMs.addAndGet(5L);
            }
            assertEquals(totalBytes, rxBytes.get(), "Full payload must arrive intact");
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(source), rxDigest.digest(), "SHA-256 mismatch");
            assertEquals(PathState.UDP_ACTIVE, client.state());
            long elapsedMs = Math.max(1L, nowMs.get() - startMs);
            double goodputKiBps = (totalBytes / 1024.0) / (elapsedMs / 1000.0);
            System.out.printf("  [weak diag wnd=%d->%d oneWay=%dms loss=%.0f%%] goodput=%.1f KiB/s, delivRate=%.1f KiB/s, "
                            + "paceRate=%.1f KiB/s, mult=%.2f, cwnd=%d, rmtWnd=%d, minRtt=%d, srtt=%d, qDelay=%d, "
                            + "retx=%d, fastRetx=%d, rsPar=%d, rsRec=%d, wireBytes=%d%n",
                    params.sndWnd, client.kcpEngine().peakSndWnd(), oneWayMs, lossRate * 100, goodputKiBps,
                    client.pacingCc().deliveryRateBytesPerSec() / 1024.0,
                    client.pacingCc().pacingRateBytesPerSec() / 1024.0,
                    client.sendBudget().wireOverheadMultiplier(),
                    client.kcpEngine().kcp().cwnd(), client.kcpEngine().kcp().rmtWnd(),
                    client.pacingCc().minRttMillis(), client.pacingCc().effectiveSrttMillis(),
                    client.pacingCc().queueDelayMillis(),
                    client.kcpEngine().kcp().txRetransmitSegments(), client.kcpEngine().kcp().txFastRetransmitSegments(),
                    client.streamFec().stats().parityPackets, server.streamFec().stats().recoveredPackets,
                    link.totalOuterWireBytes);
            return new TransferResult(goodputKiBps, client.kcpEngine().peakSndWnd(),
                    client.kcpEngine().windowGrowCount(), client.fallbackCount(), client.tcpBusinessBytes());
        } finally {
            link.releaseAll();
            assertEquals(0L, budget.usedBytes());
        }
    }

    private static final class GameAbResult {
        final double deliveryPct;
        final double deadline150Pct;
        final long p50Ms;
        final long p95Ms;
        final long p99Ms;
        final long maxMs;
        final long wireBytes;

        GameAbResult(double deliveryPct, double deadline150Pct, long p50Ms, long p95Ms, long p99Ms, long maxMs, long wireBytes) {
            this.deliveryPct = deliveryPct;
            this.deadline150Pct = deadline150Pct;
            this.p50Ms = p50Ms;
            this.p95Ms = p95Ms;
            this.p99Ms = p99Ms;
            this.maxMs = maxMs;
            this.wireBytes = wireBytes;
        }
    }

    private GameAbResult runGameAb(RssProfile profile, double lossRate, boolean bursty, long seed) {
        AtomicLong nowMs = new AtomicLong(1_000L);
        SimLink link = new SimLink(50L, lossRate, bursty, 2L * 1024 * 1024, 150L, seed);
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(8L * 1024L * 1024L);

        int totalPackets = 300;
        long[] sentAt = new long[totalPackets];
        long[] recvLatency = new long[totalPackets];
        Arrays.fill(recvLatency, -1L);

        UdpFirstProtocol.PacketAuth cAuth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 999L, profile.adaptiveId, UdpCarrierMode.DIRECT, true, false, C_NONCE, S_NONCE);
        UdpFirstProtocol.PacketAuth sAuth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 999L, profile.adaptiveId, UdpCarrierMode.DIRECT, true, true, C_NONCE, S_NONCE);

        try (TransportPathManager client = new TransportPathManager(
                false, profile.adaptiveId, profile.configName, UdpCarrierMode.DIRECT,
                999L, 999, KcpProfileParams.forProfile(profile), cAuth,
                new NoopFecEngine(ByteBufAllocator.DEFAULT),
                FecEngineFactory.forDatagram(profile, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                new UdpPath() {
                    @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                    @Override public int wireMtu() { return 1300; }
                    @Override public boolean sendUdp(ByteBuf pkt) { link.send(nowMs.get(), true, pkt); return true; }
                    @Override public void updateVerifiedPeer(InetSocketAddress p) {}
                    @Override public void close() {}
                },
                null, new PathHealthMonitor(20_000L, 1_000L, new Random(seed)),
                new TransportPathManager.Listener() {
                    @Override public void onStreamData(ByteBuf data) { data.release(); }
                }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(seed));
             TransportPathManager server = new TransportPathManager(
                     true, profile.adaptiveId, profile.configName, UdpCarrierMode.DIRECT,
                     999L, 999, KcpProfileParams.forProfile(profile), sAuth,
                     new NoopFecEngine(ByteBufAllocator.DEFAULT),
                     FecEngineFactory.forDatagram(profile, ByteBufAllocator.DEFAULT, nowMs::get, true, budget),
                     new UdpPath() {
                         @Override public UdpCarrierMode carrierMode() { return UdpCarrierMode.DIRECT; }
                         @Override public int wireMtu() { return 1300; }
                         @Override public boolean sendUdp(ByteBuf pkt) { link.send(nowMs.get(), false, pkt); return true; }
                         @Override public void updateVerifiedPeer(InetSocketAddress p) {}
                         @Override public void close() {}
                     },
                     null, new PathHealthMonitor(20_000L, 1_000L, new Random(seed + 1)),
                     new TransportPathManager.Listener() {
                         @Override public void onStreamData(ByteBuf data) { data.release(); }
                         @Override public void onNativeDatagram(ByteBuf datagram) {
                             try {
                                 int id = datagram.readInt();
                                 if (id >= 0 && id < totalPackets && recvLatency[id] < 0L) {
                                     recvLatency[id] = nowMs.get() - sentAt[id];
                                 }
                             } finally {
                                 datagram.release();
                             }
                         }
                     }, ByteBufAllocator.DEFAULT, budget, nowMs::get, new Random(seed + 1))) {

            if (client.datagramFec() instanceof org.rx.net.transport.core.fec.ReplicationFecEngine) {
                ((org.rx.net.transport.core.fec.ReplicationFecEngine) client.datagramFec()).setInitialCopiesForTest(3);
            }

            // Send 300 96B game state packets at 50 PPS (20ms interval), ticking at 1ms granularity
            int nextSend = 0;
            long nextSendMs = nowMs.get();
            long endMs = nowMs.get() + totalPackets * 20L + 300L;
            while (nowMs.get() <= endMs) {
                if (nextSend < totalPackets && nowMs.get() >= nextSendMs) {
                    sentAt[nextSend] = nowMs.get();
                    ByteBuf dg = Unpooled.buffer(96);
                    dg.writeInt(nextSend);
                    dg.writeZero(92);
                    try {
                        client.sendNativeDatagram(dg, 150);
                    } finally {
                        dg.release();
                    }
                    nextSend++;
                    nextSendMs += 20L;
                }
                client.tick(nowMs.get());
                server.tick(nowMs.get());
                while (!link.pq.isEmpty() && link.pq.peek().deliverAt <= nowMs.get()) {
                    WireFlight wf = link.pq.poll();
                    try {
                        if (wf.toServer) {
                            server.onUdpPacket(wf.data, null);
                        } else {
                            client.onUdpPacket(wf.data, null);
                        }
                    } finally {
                        wf.data.release();
                    }
                }
                nowMs.addAndGet(1L);
            }

            List<Long> lats = new ArrayList<>();
            int deadline150 = 0;
            for (long l : recvLatency) {
                if (l >= 0L) {
                    lats.add(l);
                    if (l <= 150L) {
                        deadline150++;
                    }
                }
            }
            lats.sort(Long::compareTo);
            double delivPct = (lats.size() * 100.0) / totalPackets;
            double dl150Pct = (deadline150 * 100.0) / totalPackets;
            long p50 = lats.isEmpty() ? -1L : lats.get((int) (lats.size() * 0.50));
            long p95 = lats.isEmpty() ? -1L : lats.get(Math.min(lats.size() - 1, (int) (lats.size() * 0.95)));
            long p99 = lats.isEmpty() ? -1L : lats.get(Math.min(lats.size() - 1, (int) (lats.size() * 0.99)));
            long max = lats.isEmpty() ? -1L : lats.get(lats.size() - 1);
            return new GameAbResult(delivPct, dl150Pct, p50, p95, p99, max, link.totalOuterWireBytes);
        } finally {
            link.releaseAll();
            assertEquals(0L, budget.usedBytes());
        }
    }

    @Test
    void sharedCcQueueJitterWithoutOverflowPreservesDeliveryPeakAndRefreshesMinRtt() {
        AtomicLong now = new AtomicLong(1_000L);
        SendBudget budget = new SendBudget(4L * 1024L * 1024L, 15L, 64L * 1024L, 25);
        SharedSessionCongestionControl cc = new SharedSessionCongestionControl(
                budget, 2.0, 16, 4096, false, now::get, () -> 4);
        KcpCore kcp = new KcpCore(101, (buf, k) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            kcp.nodelay(1, 10, 2, 1);
            kcp.wndSize(1024, 1024);
            KcpCongestionControl adapter = cc.newStreamAdapter(1024);
            adapter.init(kcp);
            int mss = kcp.mss();

            // Establish a 6 MiB/s delivery peak at 315ms RTT.
            adapter.onRtt(kcp, 315);
            adapter.onAck(kcp, 40, 40 * mss, 200);
            now.addAndGet(320L);
            adapter.onRtt(kcp, 315);
            adapter.onAck(kcp, 1800, 1800 * mss, 200);
            double peakBefore = cc.deliveryRateBytesPerSec();
            assertTrue(peakBefore >= 5.0 * 1024 * 1024, "Expected >=5 MiB/s initial peak, got " + peakBefore);

            // Simulate 1-vCPU WAN queue jitter (srtt ~850ms vs 315ms minRtt) with low retx (~5%) and 0 drops.
            for (int r = 0; r < 4; r++) {
                now.addAndGet(350L);
                for (int i = 0; i < 20; i++) {
                    adapter.onPacketSent(kcp, r * 30 + i, (int) now.get(), mss, 200, i == 0 ? 2 : 1);
                }
                adapter.onRtt(kcp, 850);
                adapter.onAck(kcp, 600, 600 * mss, 200);
            }
            assertEquals(peakBefore, cc.deliveryRateBytesPerSec(), 1.0,
                    "Queue jitter without loss congestion must NOT cap deliveryRate peak");

            // After the 10s normal minRtt window elapses under standing bloat (srtt > 1.5x minRtt),
            // minRtt steps up smoothly (+25% max per window) instead of jumping straight to 650ms.
            now.addAndGet(10_500L);
            adapter.onRtt(kcp, 650);
            assertEquals(393, cc.minRttMillis(),
                    "Expired minRtt under standing bloat must step up smoothly (+25%) instead of jumping to 650ms");

            // Once deliveryRate >= 2 MiB/s in cruise, a +30% ACK burst must NOT re-enter 2.0x Startup.
            for (int r = 0; r < 6; r++) {
                now.addAndGet(400L);
                adapter.onRtt(kcp, 393);
                adapter.onAck(kcp, 1800, 1800 * mss, 200);
            }
            now.addAndGet(400L);
            adapter.onRtt(kcp, 393);
            adapter.onAck(kcp, 2500, 2500 * mss, 200);
            assertTrue(cc.pacingRateBytesPerSec() <= Math.round(cc.deliveryRateBytesPerSec() * 1.65),
                    "High-rate cruise must probe smoothly (<=1.65x) rather than re-entering 2.0x Startup; rate="
                            + cc.pacingRateBytesPerSec() + " peak=" + cc.deliveryRateBytesPerSec());
        } finally {
            kcp.release();
        }
    }

    private static String padded(String prefix, int len) {
        StringBuilder sb = new StringBuilder(len);
        sb.append(prefix);
        while (sb.length() < len) {
            sb.append('x');
        }
        return sb.toString();
    }
}
