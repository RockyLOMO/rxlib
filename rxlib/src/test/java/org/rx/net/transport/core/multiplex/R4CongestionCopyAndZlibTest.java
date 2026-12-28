package org.rx.net.transport.core.multiplex;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.JdkZlibDecoder;
import io.netty.handler.codec.compression.ZlibWrapper;
import org.junit.jupiter.api.Test;
import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.AdaptiveZlibEncoder;
import org.rx.net.transport.core.TransportPipeline;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.stream.BdpPacingCongestionControl;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.stream.SharedSessionCongestionControl;
import org.rx.net.transport.core.wire.NativeProtocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R4 (P04/P05/P06) deterministic verification:
 * <ol>
 *   <li>{@link SharedSessionCongestionControl#onAppLimited} and idle-gap re-anchoring prevent delivery-rate
 *       collapse during idle/ping/slow-source intervals.</li>
 *   <li>{@link NativeProtocol.SessionPacketAuth#sealTagged} is bit-for-bit wire-identical to {@code seal}
 *       for both AEAD and HMAC modes without intermediate {@code ByteBuf} copy.</li>
 *   <li>{@link AdaptiveZlibEncoder} switches to RFC-1951 {@code NO_COMPRESSION} stored blocks on incompressible
 *       streams, retains full compression on compressible streams, re-engages when compressibility returns,
 *       interoperates transparently with unmodified Netty {@link JdkZlibDecoder}, and leaks zero resources.</li>
 *   <li>{@code udp2raw} outer MTU guard prevents IPv4/IPv6 fragmentation above 1360B while preserving 1300B default.</li>
 * </ol>
 */
public class R4CongestionCopyAndZlibTest {

    @Test
    void sharedColdDeliveryAcksCannotCollapsePacingDuringQueueSpike() {
        AtomicLong now = new AtomicLong(1000);
        SendBudget budget = new SendBudget(4L << 20, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15);
        SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                budget, 2, 8, 512, false, now::get, () -> 4);
        assertColdDeliveryAcks(shared.newStreamAdapter(512), shared::deliveryRateBytesPerSec, budget, now);
    }

    @Test
    void standaloneColdDeliveryAcksCannotCollapsePacingDuringQueueSpike() {
        AtomicLong now = new AtomicLong(1000);
        SendBudget budget = new SendBudget(4L << 20, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15);
        BdpPacingCongestionControl cc = new BdpPacingCongestionControl(budget, 2, 8, 512, false, now::get);
        assertColdDeliveryAcks(cc, cc::deliveryRateBytesPerSec, budget, now);
    }

    private static void assertColdDeliveryAcks(KcpCongestionControl cc, DoubleSupplier peak,
                                               SendBudget budget, AtomicLong now) {
        KcpCore kcp = new KcpCore(31, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            int mss = kcp.mss();
            kcp.setCurrent(now.intValue());
            cc.init(kcp);
            cc.onRtt(kcp, 160);
            cc.onAck(kcp, 1, 10, 1);
            kcp.setCurrent((int) now.addAndGet(400));
            cc.onRtt(kcp, 300);
            cc.onAck(kcp, 1, 10, 1);
            int cwnd = kcp.cwnd();
            cc.onTimeout(kcp, cwnd);
            assertEquals(4L << 20, budget.rateBytesPerSec(), "No pacing estimate from two DELIVERY_ACKs");
            assertEquals(0.0, peak.getAsDouble());
            assertTrue(kcp.cwnd() < cwnd, "Timeout still reduces the congestion window");

            kcp.setCurrent((int) now.addAndGet(160));
            cc.onRtt(kcp, 160);
            cc.onAck(kcp, 4, 4 * mss - 1, 32);
            assertEquals(0.0, peak.getAsDouble(), "Even a full flight below 4 MSS cannot seed the model");
            kcp.setCurrent((int) now.addAndGet(320));
            cc.onAck(kcp, 4, 4 * mss, 32);
            double initial = 4 * mss * 1000.0 / 320;
            assertEquals(initial, peak.getAsDouble(), "A normal bulk round seeds the model immediately");

            kcp.setCurrent((int) now.addAndGet(160));
            cc.onAppLimited(kcp, 3);
            cc.onAck(kcp, 3, 3 * mss, 3);
            double higher = 3 * mss * 1000.0 / 160;
            assertEquals(higher, peak.getAsDouble(), "Faster limited samples can raise an established peak");
            for (int i = 1; i <= 8; i++) {
                kcp.setCurrent((int) now.addAndGet(320));
                cc.onAck(kcp, 4, 4 * mss, 32);
                assertEquals(i == 8 ? initial : higher, peak.getAsDouble(), "Accepted round " + i);
            }
        } finally {
            kcp.release();
        }
    }

    @Test
    void sharedTimeoutUsesCongestedAckRateOncePerRttAcrossStreams() {
        for (boolean lowLatency : new boolean[]{false, true}) {
            AtomicLong now = new AtomicLong(1000);
            SendBudget budget = new SendBudget();
            SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                    budget, 2, 8, 512, lowLatency, now::get, () -> 2);
            KcpCongestionControl first = shared.newStreamAdapter(512);
            KcpCongestionControl sibling = shared.newStreamAdapter(512);
            KcpCore kcp = new KcpCore(28, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
            KcpCore peer = new KcpCore(29, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
            try {
                sibling.init(peer);
                establishStandingQueue(first, kcp, now, budget);
                long ackRate = Math.round(600_000 * 1.50 * (lowLatency ? 0.72 : 0.82));
                assertEquals(ackRate, budget.rateBytesPerSec());
                first.onTimeout(kcp, kcp.cwnd());
                assertEquals(ackRate, budget.rateBytesPerSec(), "RTO cannot undo congested ACK pacing");

                budget.setRateBytesPerSec(2_000_000);
                now.addAndGet(299);
                sibling.onTimeout(peer, peer.cwnd());
                assertEquals(2_000_000, budget.rateBytesPerSec(), "Sibling must share the 300 ms cooldown");
                now.incrementAndGet();
                sibling.onTimeout(peer, peer.cwnd());
                assertEquals(ackRate, budget.rateBytesPerSec(), "Apply the same ACK target after cooldown");
                assertLowerRateSurvivesTimeout(first, kcp, now, budget);
            } finally {
                kcp.release();
                peer.release();
            }
        }
    }

    @Test
    void singleStreamTimeoutCannotRaiseAnAlreadyReducedRate() {
        for (boolean lowLatency : new boolean[]{false, true}) {
            AtomicLong now = new AtomicLong(1000);
            SendBudget budget = new SendBudget();
            BdpPacingCongestionControl cc = new BdpPacingCongestionControl(budget, 2, 8, 512, lowLatency, now::get);
            KcpCore kcp = new KcpCore(30, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
            try {
                establishStandingQueue(cc, kcp, now, budget);
                cc.onTimeout(kcp, kcp.cwnd());
                assertEquals(1_260_000, budget.rateBytesPerSec(), "Preserve the existing single-stream 0.70 backoff");
                assertLowerRateSurvivesTimeout(cc, kcp, now, budget);
            } finally {
                kcp.release();
            }
        }
    }

    private static void establishStandingQueue(KcpCongestionControl cc, KcpCore kcp, AtomicLong now, SendBudget budget) {
        kcp.setCurrent(now.intValue());
        kcp.wndSize(512, 512);
        cc.init(kcp);
        cc.onRtt(kcp, 300);
        cc.onAck(kcp, 5, 6000, 128);
        long initialRate = budget.rateBytesPerSec();
        cc.onTimeout(kcp, kcp.cwnd());
        assertEquals(initialRate, budget.rateBytesPerSec(), "No rate cut on random loss");
        // Advance two min-RTT windows. 360 KB delivered in 600 ms with 3x wire overhead.
        kcp.setCurrent((int) now.addAndGet(600));
        cc.onRtt(kcp, 540);
        budget.chargeBulk(360_000, now.get());
        budget.chargeParityOrCopy(720_000, now.get());
        cc.onAck(kcp, 295, 354_000, 320);
        assertEquals(3.0, budget.wireOverheadMultiplier());
    }

    private static void assertLowerRateSurvivesTimeout(KcpCongestionControl cc, KcpCore kcp, AtomicLong now,
                                                       SendBudget budget) {
        budget.setMaxRateCapBytesPerSec(128 * 1024);
        budget.setRateBytesPerSec(96 * 1024);
        kcp.setCurrent((int) now.addAndGet(300));
        cc.onTimeout(kcp, kcp.cwnd());
        assertEquals(96 * 1024, budget.rateBytesPerSec(), "Timeout must not raise the rate even below the shared floor");
    }

    @Test
    public void p04_sharedCcAppLimitedAndIdleGapDoNotCollapseDeliveryRate() {
        AtomicLong now = new AtomicLong(10_000L);
        SendBudget budget = new SendBudget(2L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 25);
        SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                budget, 2.0, 8, 2048, false, now::get, () -> 1);
        KcpCongestionControl adapter = shared.newStreamAdapter(1024);
        KcpCore kcp = new KcpCore(7, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            kcp.setMtu(1246);
            kcp.wndSize(512, 512);
            adapter.init(kcp);
            adapter.onRtt(kcp, 180);

            // 1. Establish a strong ~4 MiB/s delivery rate over 3 non-app-limited RTT windows
            adapter.onAck(kcp, 1, 1200, 120);
            for (int r = 0; r < 3; r++) {
                now.addAndGet(200L);
                adapter.onAck(kcp, 600, 800 * 1024, 200);
            }
            double peakRate = shared.deliveryRateBytesPerSec();
            assertTrue(peakRate >= 3_500_000.0, "Expected >=3.5 MiB/s established rate, got=" + peakRate);

            // 2. Feed 12 app-limited tiny ping windows -> MUST NOT overwrite rateSamples or collapse rate!
            for (int r = 0; r < 12; r++) {
                adapter.onAppLimited(kcp, 1);
                now.addAndGet(200L);
                adapter.onAck(kcp, 1, 120, 1);
            }
            assertEquals(peakRate, shared.deliveryRateBytesPerSec(), 1.0,
                    "App-limited ping/idle samples must NEVER collapse established delivery rate");

            // 3. Simulate a 5-second idle gap followed by a single ACK -> MUST re-anchor instead of dividing by 5000ms!
            now.addAndGet(5_000L);
            adapter.onAck(kcp, 1, 1200, 1);
            assertEquals(peakRate, shared.deliveryRateBytesPerSec(), 1.0,
                    "Idle gap between bursts must re-anchor window without collapsing delivery rate");

            // 4. R4.8 regression: Simulate 30 consecutive 10-byte reverse-direction DELIVERY_ACK segments
            //    sent every 300ms during a long download WITHOUT calling onAppLimited() between ACKs!
            //    MUST NOT overwrite rateSamples[] or collapse sendBudget down to 256 KiB/s!
            long pacingBeforeTrickle = shared.pacingRateBytesPerSec();
            for (int r = 0; r < 30; r++) {
                now.addAndGet(300L);
                adapter.onAck(kcp, 1, 10, 1);
            }
            assertEquals(peakRate, shared.deliveryRateBytesPerSec(), 1.0,
                    "Reverse-direction 10B DELIVERY_ACK trickle must NEVER poison rateSamples");
            assertTrue(shared.pacingRateBytesPerSec() >= pacingBeforeTrickle / 2L,
                    "Reverse-direction DELIVERY_ACK trickle must NEVER collapse pacingRate to floor, got="
                            + shared.pacingRateBytesPerSec());
        } finally {
            kcp.release();
        }
    }

    @Test
    public void p05a_sealTaggedIsBitExactWithSealForAeadAndHmac() {
        byte[] secret = "r4-seal-tagged-secret-key-012345".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[NativeProtocol.CLIENT_NONCE_BYTES];
        byte[] sNonce = new byte[NativeProtocol.SERVER_NONCE_BYTES];
        new Random(42L).nextBytes(cNonce);
        new Random(43L).nextBytes(sNonce);
        byte[] bodyBytes = new byte[1183];
        new Random(44L).nextBytes(bodyBytes);

        for (boolean aead : new boolean[]{true, false}) {
            NativeProtocol.SessionPacketAuth tx1 = NativeProtocol.SessionPacketAuth.derive(
                    secret, 9999L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.UDP2RAW, aead, false, cNonce, sNonce);
            NativeProtocol.SessionPacketAuth tx2 = NativeProtocol.SessionPacketAuth.derive(
                    secret, 9999L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.UDP2RAW, aead, false, cNonce, sNonce);
            NativeProtocol.SessionPacketAuth rx = NativeProtocol.SessionPacketAuth.derive(
                    secret, 9999L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.UDP2RAW, aead, true, cNonce, sNonce);

            int streamId = 0x01020305;
            ByteBuf body = Unpooled.wrappedBuffer(bodyBytes);
            ByteBuf legacyTagged = ByteBufAllocator.DEFAULT.ioBuffer(4 + bodyBytes.length);
            legacyTagged.writeInt(streamId);
            legacyTagged.writeBytes(bodyBytes);

            ByteBuf wireLegacy = tx1.seal(ByteBufAllocator.DEFAULT, NativeProtocol.PKT_STREAM_KCP_DATA, 1, legacyTagged);
            ByteBuf wireFast = tx2.sealTagged(ByteBufAllocator.DEFAULT, NativeProtocol.PKT_STREAM_KCP_DATA, 1, streamId, body);
            UdpFirstProtocol.PacketAuth.DecodedPacket decoded = new UdpFirstProtocol.PacketAuth.DecodedPacket();
            try {
                assertEquals(wireLegacy, wireFast,
                        "sealTagged must produce bit-identical wire bytes to seal (aead=" + aead + ")");
                assertTrue(rx.open(ByteBufAllocator.DEFAULT, wireFast, false, decoded));
                assertEquals(streamId, decoded.payload.readInt());
                byte[] actualBody = new byte[decoded.payload.readableBytes()];
                decoded.payload.readBytes(actualBody);
                assertArrayEquals(bodyBytes, actualBody);
            } finally {
                if (decoded.payload != null) {
                    decoded.payload.release();
                }
                wireLegacy.release();
                wireFast.release();
                legacyTagged.release();
                body.release();
            }
        }
    }

    @Test
    public void p05b_adaptiveZlibEncoderBypassesIncompressiblePreservesCompressibleAndInteropsWithJdkZlibDecoder() {
        // 1. Incompressible random stream (128 KiB): must switch to NO_COMPRESSION and round-trip cleanly!
        byte[] randomData = new byte[128 * 1024];
        new Random(20261203L).nextBytes(randomData);
        AdaptiveZlibEncoder encRandom = (AdaptiveZlibEncoder) TransportPipeline.newStreamZlibEncoder(3);
        EmbeddedChannel encCh = new EmbeddedChannel(encRandom);
        EmbeddedChannel decCh = new EmbeddedChannel(new JdkZlibDecoder(ZlibWrapper.ZLIB, 16 * 1024 * 1024));
        try {
            assertEquals(1, TransportPipeline.countZlibEncoders(encCh.pipeline()));
            byte[] decoded = roundTripChunks(encCh, decCh, randomData, 4096);
            assertTrue(encRandom.isStoredMode(),
                    "Incompressible random stream must switch live Deflater to NO_COMPRESSION stored blocks");
            assertArrayEquals(randomData, decoded, "Decoded bytes must match random input bit-for-bit");
        } finally {
            encCh.finishAndReleaseAll();
            decCh.finishAndReleaseAll();
        }

        // 2. Compressible JSON/text stream (64 KiB): must stay at level 3 and achieve high compression!
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1024; i++) {
            sb.append("{\"id\":").append(i).append(",\"status\":\"ok\",\"host\":\"example.internal\",\"msg\":\"hello-world-compressible\"}\n");
        }
        byte[] textData = sb.toString().getBytes(StandardCharsets.UTF_8);
        AdaptiveZlibEncoder encText = new AdaptiveZlibEncoder(3);
        EmbeddedChannel encTextCh = new EmbeddedChannel(encText);
        EmbeddedChannel decTextCh = new EmbeddedChannel(new JdkZlibDecoder(ZlibWrapper.ZLIB, 16 * 1024 * 1024));
        try {
            long[] wireBytes = new long[1];
            byte[] decoded = roundTripChunks(encTextCh, decTextCh, textData, 4096, wireBytes);
            assertFalse(encText.isStoredMode(), "Compressible stream must remain in compressed mode");
            assertEquals(3, encText.currentLevel());
            assertTrue(wireBytes[0] < textData.length / 3,
                    "Compressible text should compress >3x, wire=" + wireBytes[0] + " vs raw=" + textData.length);
            assertArrayEquals(textData, decoded);
        } finally {
            encTextCh.finishAndReleaseAll();
            decTextCh.finishAndReleaseAll();
        }

        // 3. Mixed stream: 520 KiB incompressible random -> triggers stored mode at 16 KiB -> re-probes at 528 KiB inside compressible tail!
        byte[] mixed = new byte[520 * 1024 + 64 * 1024];
        new Random(99L).nextBytes(mixed);
        Arrays.fill(mixed, 520 * 1024, mixed.length, (byte) 'A');
        AdaptiveZlibEncoder encMixed = new AdaptiveZlibEncoder(3);
        EmbeddedChannel encMixedCh = new EmbeddedChannel(encMixed);
        EmbeddedChannel decMixedCh = new EmbeddedChannel(new JdkZlibDecoder(ZlibWrapper.ZLIB, 16 * 1024 * 1024));
        try {
            byte[] decoded = roundTripChunks(encMixedCh, decMixedCh, mixed, 8192);
            assertEquals(3, encMixed.currentLevel(), "Mixed stream must re-engage level 3 after re-probe sees compressible tail");
            assertArrayEquals(mixed, decoded, "Mixed level-switch stream must decode identically via JdkZlibDecoder");
        } finally {
            encMixedCh.finishAndReleaseAll();
            decMixedCh.finishAndReleaseAll();
        }

        // 4. Abrupt removal without graceful close() cleanly ends Deflater with zero leaks
        AdaptiveZlibEncoder abrupt = new AdaptiveZlibEncoder(Deflater.DEFAULT_COMPRESSION);
        EmbeddedChannel abruptCh = new EmbeddedChannel(abrupt);
        abruptCh.writeOutbound(Unpooled.wrappedBuffer(new byte[1024]));
        abruptCh.pipeline().remove(abrupt);
        assertTrue(abrupt.isClosed());
        abruptCh.finishAndReleaseAll();
    }

    @Test
    public void p06a_effectiveWireMtuCapsOversizedUdp2rawWithoutAlteringDefault() {
        assertEquals(1300, MultiplexTransportSession.computeEffectiveWireMtu(1300, UdpCarrierMode.DIRECT));
        assertEquals(1300, MultiplexTransportSession.computeEffectiveWireMtu(1300, UdpCarrierMode.UDP2RAW));
        assertEquals(1450, MultiplexTransportSession.computeEffectiveWireMtu(1450, UdpCarrierMode.DIRECT));
        assertEquals(MultiplexTransportSession.UDP2RAW_SAFE_WIRE_MTU_CAP,
                MultiplexTransportSession.computeEffectiveWireMtu(1450, UdpCarrierMode.UDP2RAW));
    }

    private static byte[] roundTripChunks(EmbeddedChannel encCh, EmbeddedChannel decCh, byte[] input, int chunkSize) {
        return roundTripChunks(encCh, decCh, input, chunkSize, null);
    }

    private static byte[] roundTripChunks(EmbeddedChannel encCh, EmbeddedChannel decCh,
                                          byte[] input, int chunkSize, long[] wireBytesOut) {
        ByteBuf acc = Unpooled.buffer(input.length);
        try {
            for (int off = 0; off < input.length; off += chunkSize) {
                int take = Math.min(chunkSize, input.length - off);
                ByteBuf chunk = encCh.alloc().directBuffer(take);
                chunk.writeBytes(input, off, take);
                assertTrue(encCh.writeOutbound(chunk));
                ByteBuf wire;
                while ((wire = encCh.readOutbound()) != null) {
                    if (wireBytesOut != null) {
                        wireBytesOut[0] += wire.readableBytes();
                    }
                    decCh.writeInbound(wire);
                    ByteBuf dec;
                    while ((dec = decCh.readInbound()) != null) {
                        try {
                            acc.writeBytes(dec);
                        } finally {
                            dec.release();
                        }
                    }
                }
            }
            encCh.close();
            ByteBuf trailer;
            while ((trailer = encCh.readOutbound()) != null) {
                if (wireBytesOut != null) {
                    wireBytesOut[0] += trailer.readableBytes();
                }
                decCh.writeInbound(trailer);
                ByteBuf dec;
                while ((dec = decCh.readInbound()) != null) {
                    try {
                        acc.writeBytes(dec);
                    } finally {
                        dec.release();
                    }
                }
            }
            byte[] out = new byte[acc.readableBytes()];
            acc.readBytes(out);
            return out;
        } finally {
            acc.release();
        }
    }

    @Test
    public void r4_12_recentMinRttIgnoresRsRecoveryTailSpikesAndDetectsStandingQueue() {
        AtomicLong now = new AtomicLong(50_000L);
        SendBudget budget = new SendBudget(2L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 12);
        SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                budget, 2.0, 8, 2048, false, now::get, () -> 1);
        KcpCongestionControl adapter = shared.newStreamAdapter(1024);
        KcpCore kcp = new KcpCore(11, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            kcp.setMtu(1180);
            kcp.wndSize(512, 512);
            adapter.init(kcp);
            adapter.onRtt(kcp, 180);
            adapter.onAck(kcp, 1, 1100, 120);

            // 1. Establish ~2 MiB/s delivery rate under 30% RS-recovery tail spikes (70% direct 182ms, 30% RS-recovered 340ms)
            for (int w = 0; w < 8; w++) {
                for (int p = 0; p < 10; p++) {
                    now.addAndGet(20L);
                    int sample = (p % 3 == 0) ? 340 : 182;
                    adapter.onRtt(kcp, sample);
                }
                adapter.onAck(kcp, 350, 400 * 1024, 200);
            }
            assertTrue(shared.queueDelayMillis() <= 10,
                    "Random-loss RS tail spikes must NOT inflate recent-min queueDelay, got=" + shared.queueDelayMillis());
            assertTrue(shared.pacingRateBytesPerSec() >= 1_500_000L,
                    "Random-loss RS tail spikes must NOT spiral pacing rate down to 256 KiB/s floor, got="
                            + shared.pacingRateBytesPerSec());

            // 2. Now simulate genuine standing bufferbloat (+120ms on ALL packets for >2 windows)
            for (int w = 0; w < 4; w++) {
                for (int p = 0; p < 5; p++) {
                    now.addAndGet(50L);
                    adapter.onRtt(kcp, 300);
                }
            }
            assertTrue(shared.queueDelayMillis() >= 100,
                    "True standing queue (+120ms on all packets) must be detected promptly, got=" + shared.queueDelayMillis());
        } finally {
            kcp.release();
        }
    }

    @Test
    public void r4_12_duplicateKcpAckPacketDoesNotDoubleIncrementFastack() {
        java.util.List<ByteBuf> txA = new java.util.ArrayList<>();
        java.util.List<ByteBuf> txB = new java.util.ArrayList<>();
        KcpCore sender = new KcpCore(19, (buf, core) -> txA.add(buf), ByteBufAllocator.DEFAULT);
        KcpCore receiver = new KcpCore(19, (buf, core) -> txB.add(buf), ByteBufAllocator.DEFAULT);
        try {
            sender.nodelay(1, 10, 2, 1);
            receiver.nodelay(1, 10, 2, 1);
            sender.wndSize(64, 64);
            receiver.wndSize(64, 64);
            sender.setMtu(1200);
            receiver.setMtu(1200);

            byte[] block = new byte[1000];
            // Send 2 segments: drop sn=0, deliver sn=1 -> receiver emits ACK(sn=1)
            sender.send(block, 0, block.length);
            sender.send(block, 0, block.length);
            sender.update(100);
            assertEquals(2, txA.size());
            // Drop segment 0, deliver segment 1
            txA.get(0).release();
            receiver.input(txA.get(1));
            txA.get(1).release();
            txA.clear();

            receiver.update(110);
            assertEquals(1, txB.size(), "Receiver must emit 1 ACK packet for sn=1");
            ByteBuf ackPkt = txB.remove(0);
            ByteBuf dupAck = ackPkt.copy();
            try {
                // Feed original ACK(sn=1) AND its exact duplicate (as weak 2x KCP CTRL sends)
                sender.update(200);
                sender.input(ackPkt);
                sender.input(dupAck);
                sender.update(210);
                // With fastResend=2, a single out-of-order segment (sn=1) must ONLY increment sn=0.fastack to 1,
                // NEVER 2 (no premature fast-retransmit from the duplicate ACK copy!).
                assertEquals(0L, sender.txFastRetransmitSegments(),
                        "Duplicate KCP ACK copy must be idempotent and never trigger false fast-retransmit");
            } finally {
                ackPkt.release();
                dupAck.release();
            }
        } finally {
            for (ByteBuf b : txA) {
                b.release();
            }
            for (ByteBuf b : txB) {
                b.release();
            }
            sender.release();
            receiver.release();
        }
    }

    @Test
    public void r4_13_seedInitialRttAndInitialRtoPreventSpurious200msTimeout() {
        java.util.List<ByteBuf> tx = new java.util.ArrayList<>();
        KcpCore seeded = new KcpCore(23, (buf, core) -> tx.add(buf), ByteBufAllocator.DEFAULT);
        KcpCore cold = new KcpCore(24, (buf, core) -> tx.add(buf), ByteBufAllocator.DEFAULT);
        try {
            seeded.nodelay(1, 10, 2, 1);
            seeded.setRtoHeadroom(32, 0);
            seeded.seedInitialRtt(185);
            assertEquals(185, seeded.srtt());
            assertTrue(seeded.rto() >= 380, "Seeded 185ms RTT must yield RTO >= 380ms, got=" + seeded.rto());

            cold.nodelay(1, 10, 2, 1);
            cold.setInitialRto(400);
            assertEquals(0, cold.srtt(), "setInitialRto must keep rxSrtt=0 for immediate first-ACK bootstrap");
            assertEquals(400, cold.rto());

            byte[] block = new byte[1000];
            seeded.send(block, 0, block.length);
            seeded.update(100);
            assertEquals(1, tx.size());
            // Advance 250ms (> old 200ms IKCP_RTO_DEF, < seeded 401ms RTO): must NOT spuriously retransmit!
            seeded.update(350);
            assertEquals(0L, seeded.txRetransmitSegments(), "Seeded stream must NOT fire spurious 200ms initial RTO");
        } finally {
            for (ByteBuf b : tx) {
                b.release();
            }
            seeded.release();
            cold.release();
        }
    }

    @Test
    public void factor3_wireOverheadMultiplierAccountsForHeadersRetransmitsAndParityWithoutStarvation() {
        AtomicLong now = new AtomicLong(10_000L);
        SendBudget budget = new SendBudget(4L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15, 64L * 1024L);
        SharedSessionCongestionControl shared = new SharedSessionCongestionControl(
                budget, 2.0, 8, 2048, false, now::get, () -> 1);
        KcpCongestionControl adapter = shared.newStreamAdapter(2048);
        KcpCore kcp = new KcpCore(77, (buf, core) -> buf.release(), ByteBufAllocator.DEFAULT);
        try {
            kcp.setMtu(1146);
            kcp.wndSize(2048, 2048);
            adapter.init(kcp);
            adapter.onRtt(kcp, 180);

            // Simulate 10% loss + 20% RS parity + 76B outer framing (~1.55x wire/delivered):
            // 100 unique delivered segments (112,200B inner), 115 bulk wire pkts (138,000B), 25 parity pkts (30,000B), 6 KiB ctrl.
            adapter.onAck(kcp, 1, 1122, 128);
            for (int r = 0; r < 6; r++) {
                long t = now.addAndGet(180L);
                for (int i = 0; i < 115; i++) {
                    budget.chargeBulk(1200, t);
                }
                for (int p = 0; p < 25; p++) {
                    budget.chargeParityOrCopy(1200, t);
                }
                budget.chargeControl(6000, t);
                adapter.onAck(kcp, 100, 112_200, 200);
            }
            double mult = budget.wireOverheadMultiplier();
            assertTrue(mult >= 1.45 && mult <= 1.75,
                    "wireOverheadMultiplier must reflect true wire/delivered (~1.55x), not under-report wire/bulk (~1.25x); got=" + mult);
            double deliv = shared.deliveryRateBytesPerSec();
            assertTrue(shared.pacingRateBytesPerSec() >= Math.round(deliv * 1.40),
                    "Pacing rate (" + shared.pacingRateBytesPerSec() + ") must sustain wire overhead over delivery rate (" + deliv + ")");
        } finally {
            kcp.release();
        }
    }

    @Test
    public void r5_wireOverheadMultiplierBoundsRetransmitInflationAndSealTaggedWithHeadroomIsBitExact() {
        SendBudget budget = new SendBudget(4L * 1024L * 1024L, SendBudget.MIN_RATE_BYTES_PER_SEC,
                SendBudget.DEFAULT_MAX_RATE_BYTES_PER_SEC, 15, 64L * 1024L);
        long t = 20_000L;
        // Heavy self-congestion overflow: 185k bulk (67% retx), 34k parity, 5k ctrl, only 100k uniquely delivered.
        // wire/delivered = 2.24x, structural wire/bulk = 1.21x -> multiplier must NOT amplify to 2.24x!
        budget.chargeBulk(185_000, t);
        budget.chargeParityOrCopy(34_000, t);
        budget.chargeControl(5_000, t);
        budget.recordDeliveredBytes(100_000, t);
        double mult = budget.wireOverheadMultiplier();
        assertTrue(mult <= 1.60 && mult >= 1.20,
                "Retransmit inflation must be bounded near structural*1.30 (<=1.60x), not 2.24x; got=" + mult);

        // Verify sealTaggedWithHeadroom produces bit-identical wire bytes to seal & sealTagged (AEAD & HMAC)
        byte[] secret = "r5-headroom-seal-secret-01234567".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[NativeProtocol.CLIENT_NONCE_BYTES];
        byte[] sNonce = new byte[NativeProtocol.SERVER_NONCE_BYTES];
        new Random(51L).nextBytes(cNonce);
        new Random(52L).nextBytes(sNonce);
        byte[] bodyBytes = new byte[1180];
        new Random(53L).nextBytes(bodyBytes);
        int streamId = 0x11223344;
        for (boolean aead : new boolean[]{true, false}) {
            NativeProtocol.SessionPacketAuth txRef = NativeProtocol.SessionPacketAuth.derive(
                    secret, 8888L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, aead, false, cNonce, sNonce);
            NativeProtocol.SessionPacketAuth txFast = NativeProtocol.SessionPacketAuth.derive(
                    secret, 8888L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, aead, false, cNonce, sNonce);
            NativeProtocol.SessionPacketAuth rx = NativeProtocol.SessionPacketAuth.derive(
                    secret, 8888L, RssProfile.WEAK.adaptiveId, UdpCarrierMode.DIRECT, aead, true, cNonce, sNonce);

            ByteBuf refBody = ByteBufAllocator.DEFAULT.heapBuffer(bodyBytes.length).writeBytes(bodyBytes);
            ByteBuf headroomBody = ByteBufAllocator.DEFAULT.heapBuffer(4 + bodyBytes.length);
            headroomBody.writeZero(4).writeBytes(bodyBytes).readerIndex(4);
            ByteBuf wRef = txRef.sealTagged(ByteBufAllocator.DEFAULT, NativeProtocol.PKT_STREAM_KCP_DATA, 1, streamId, refBody);
            ByteBuf wFast = txFast.sealTaggedWithHeadroom(ByteBufAllocator.DEFAULT, NativeProtocol.PKT_STREAM_KCP_DATA, 1, streamId, headroomBody);
            UdpFirstProtocol.PacketAuth.DecodedPacket dec = new UdpFirstProtocol.PacketAuth.DecodedPacket();
            try {
                assertEquals(wRef, wFast, "sealTaggedWithHeadroom must be bit-identical to sealTagged (aead=" + aead + ")");
                assertEquals(4, headroomBody.readerIndex(), "headroom readerIndex must stay unchanged");
                assertTrue(rx.open(ByteBufAllocator.DEFAULT, wFast, false, dec));
                assertEquals(streamId, dec.payload.readInt());
                byte[] actual = new byte[dec.payload.readableBytes()];
                dec.payload.readBytes(actual);
                assertArrayEquals(bodyBytes, actual);
            } finally {
                if (dec.payload != null) {
                    dec.payload.release();
                }
                wRef.release();
                wFast.release();
                refBody.release();
                headroomBody.release();
            }
        }
    }
}
