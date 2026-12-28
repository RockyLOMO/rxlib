package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.rx.net.EgressCodec;
import org.rx.net.EgressConfig;
import org.rx.net.SecurityMode;
import org.rx.net.TransportFlags;
import org.rx.net.transport.core.internal.SessionPacketEnvelope;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.path.UdpPacingScheduler;
import org.rx.net.transport.core.path.UdpPath;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;
import org.rx.net.transport.core.wire.NativeProtocol;
import org.rx.net.transport.core.wire.OpenClaimTable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Z1 milestone verification covering T01, T02, T03, T04, T06, and Native v4 wire/security primitives.
 */
public class Z1HardeningAndNativeWireTest {
    private static final byte[] SECRET = "z1-test-shared-secret-2026".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SIGNING_KEY = "z1-server-ticket-signing-key-32b!".getBytes(StandardCharsets.UTF_8);

    private static byte[] filled(int len, int b) {
        byte[] out = new byte[len];
        Arrays.fill(out, (byte) b);
        return out;
    }

    @Test
    void t01_tcpBindRequiresChallengeAndServerNonceAndVerifiesAck() {
        byte[] clientNonce = filled(UdpFirstProtocol.CLIENT_NONCE_BYTES, 0x11);
        byte[] serverNonce = filled(UdpFirstProtocol.SERVER_NONCE_BYTES, 0x22);
        byte[] wrongServerNonce = filled(UdpFirstProtocol.SERVER_NONCE_BYTES, 0x23);
        byte[] challenge = filled(UdpFirstProtocol.BIND_CHALLENGE_BYTES, 0x33);

        UdpFirstProtocol.TcpBind bind = new UdpFirstProtocol.TcpBind(777L, 3, clientNonce, challenge, "alice");
        ByteBuf wire = UdpFirstProtocol.encodeTcpBind(Unpooled.buffer().alloc(), bind, serverNonce, SECRET);
        try {
            assertNotNull(UdpFirstProtocol.decodeAndVerifyTcpBind(wire, serverNonce, id -> SECRET));
            assertNull(UdpFirstProtocol.decodeAndVerifyTcpBind(wire, wrongServerNonce, id -> SECRET),
                    "TCP_BIND must fail verification under wrong serverNonce");
            assertNull(UdpFirstProtocol.decodeAndVerifyTcpBind(wire, serverNonce, id -> "wrong".getBytes(StandardCharsets.UTF_8)));

            // Verify TCP_BIND_ACK round-trip & tamper rejection
            ByteBuf ackWire = UdpFirstProtocol.encodeTcpBindAck(wire.alloc(),
                    new UdpFirstProtocol.TcpBindAck(777L, 3, challenge), clientNonce, serverNonce, SECRET);
            try {
                UdpFirstProtocol.TcpBindAck decodedAck = UdpFirstProtocol.decodeAndVerifyTcpBindAck(
                        ackWire, clientNonce, serverNonce, SECRET);
                assertNotNull(decodedAck);
                assertEquals(777L, decodedAck.sessionId);
                assertEquals(3, decodedAck.epoch);
                assertArrayEquals(challenge, decodedAck.bindChallenge);
                assertNull(UdpFirstProtocol.decodeAndVerifyTcpBindAck(ackWire, clientNonce, wrongServerNonce, SECRET));
            } finally {
                ackWire.release();
            }
        } finally {
            wire.release();
        }
    }

    @Test
    void t03_helloAndAckRejectReservedBitsInvalidMtuAndWrapSeqFailClosed() {
        byte[] clientNonce = filled(UdpFirstProtocol.CLIENT_NONCE_BYTES, 0x41);
        byte[] serverNonce = filled(UdpFirstProtocol.SERVER_NONCE_BYTES, 0x42);

        // Unknown securityFlags bit rejected
        assertThrows(IllegalArgumentException.class, () -> new UdpFirstProtocol.Hello(
                2, UdpCarrierMode.DIRECT, UdpFirstProtocol.FLAG_AEAD | 0x80, 0, 1200, 1L, 1, clientNonce, "u"));
        // Compression level out-of-range or FLAG_COMPRESS with level 0 rejected
        assertThrows(IllegalArgumentException.class, () -> new UdpFirstProtocol.Hello(
                2, UdpCarrierMode.DIRECT, UdpFirstProtocol.FLAG_AEAD | UdpFirstProtocol.FLAG_COMPRESS, 0, 1200, 1L, 1, clientNonce, "u"));
        assertThrows(IllegalArgumentException.class, () -> new UdpFirstProtocol.Hello(
                2, UdpCarrierMode.DIRECT, UdpFirstProtocol.FLAG_AEAD, 10, 1200, 1L, 1, clientNonce, "u"));
        // Out-of-range MTU rejected
        assertThrows(IllegalArgumentException.class, () -> new UdpFirstProtocol.Hello(
                2, UdpCarrierMode.DIRECT, UdpFirstProtocol.FLAG_AEAD, 0, 128, 1L, 1, clientNonce, "u"));

        // PacketAuth txSeq wrap-around guard fails closed
        UdpFirstProtocol.PacketAuth auth = UdpFirstProtocol.PacketAuth.derive(
                SECRET, 99L, 2, UdpCarrierMode.DIRECT, true, false, clientNonce, serverNonce);
        auth.setTxSeqForTest(UdpFirstProtocol.PacketAuth.MAX_SAFE_TX_SEQ);
        ByteBuf empty = Unpooled.EMPTY_BUFFER;
        assertThrows(IllegalStateException.class, () ->
                auth.seal(Unpooled.buffer().alloc(), UdpFirstProtocol.PKT_KCP_DATA, 1, empty));
    }

    private static SessionPacketEnvelope envelope(int version, boolean aead, boolean server) {
        byte[] clientNonce = filled(UdpFirstProtocol.CLIENT_NONCE_BYTES, 0x41);
        byte[] serverNonce = filled(UdpFirstProtocol.SERVER_NONCE_BYTES, 0x42);
        return version == 3
                ? UdpFirstProtocol.PacketAuth.derive(SECRET, 99L, 2, UdpCarrierMode.DIRECT, aead, server, clientNonce, serverNonce)
                : NativeProtocol.SessionPacketAuth.derive(SECRET, 99L, 2, UdpCarrierMode.DIRECT, aead, server, clientNonce, serverNonce);
    }

    @Test
    void sessionEnvelopesKeepWireVersionAndBorrowPayloadAcrossScratchGrowth() {
        for (int version = 3; version <= 4; version++) {
            for (boolean aead : new boolean[]{false, true}) {
                SessionPacketEnvelope sender = envelope(version, aead, false);
                SessionPacketEnvelope receiver = envelope(version, aead, true);
                SessionPacketEnvelope other = envelope(7 - version, aead, true);
                for (int size : new int[]{4097, 0, 3}) {
                    ByteBuf src = Unpooled.wrappedBuffer(filled(size + 1, 0xab)).skipBytes(1);
                    ByteBuf wire = sender.seal(src.alloc(), 17, 1, src);
                    UdpFirstProtocol.PacketAuth.DecodedPacket out = new UdpFirstProtocol.PacketAuth.DecodedPacket();
                    try {
                        assertEquals(1, src.readerIndex());
                        assertEquals(1, src.refCnt());
                        assertEquals(38 + size, wire.readableBytes());
                        assertEquals((version << 4) | (aead ? 1 : 0), wire.getUnsignedByte(0));
                        assertFalse(other.open(src.alloc(), wire, false, out));
                        assertTrue(receiver.open(src.alloc(), wire, false, out));
                        assertEquals(0, wire.readerIndex());
                        assertEquals(17, out.pktType);
                        assertEquals(sender.txSeq(), out.seq);
                        assertEquals(src, out.payload);
                        assertEquals(version == 3 ? Integer.MAX_VALUE : Math.max(1, size), out.payload.maxCapacity());
                    } finally {
                        if (out.payload != null) out.payload.release();
                        wire.release();
                        src.release();
                    }
                }
            }
        }
    }

    @Test
    void sessionEnvelopesCommitOnlyAuthenticatedEpochsAndKeepSeparateCarrierWindows() {
        for (int version = 3; version <= 4; version++) {
            for (boolean aead : new boolean[]{false, true}) {
                checkReplayWindow(version, aead, version == 3 ? 512 : 1024);
            }
        }
    }

    private static void checkReplayWindow(int version, boolean aead, int window) {
        SessionPacketEnvelope sender = envelope(version, aead, false);
        SessionPacketEnvelope receiver = envelope(version, aead, true);
        UnpooledByteBufAllocator alloc = UnpooledByteBufAllocator.DEFAULT;
        ByteBuf outside = sender.seal(alloc, 17, 1, null);
        ByteBuf inside = sender.seal(alloc, 17, 1, null);
        sender.setTxSeqForTest(window);
        ByteBuf newest = sender.seal(alloc, 17, 1, null);
        ByteBuf next = sender.seal(alloc, 17, 2, null);
        try {
            int last = next.writerIndex() - 1;
            next.setByte(last, next.getByte(last) ^ 1);
            assertOpen(receiver, next, false, false);
            assertOpen(receiver, newest, false, true);
            assertOpen(receiver, outside, false, false);
            assertOpen(receiver, inside, false, true);
            assertOpen(receiver, inside, false, false);
            next.setByte(last, next.getByte(last) ^ 1);
            assertOpen(receiver, next, false, true);
            assertOpen(receiver, next, false, false);
            assertOpen(receiver, outside, true, true);
            receiver.advanceRxEpoch(2);
            assertOpen(receiver, inside, true, false);
            assertOpen(receiver, next, true, true);
        } finally {
            outside.release();
            inside.release();
            newest.release();
            next.release();
        }
    }

    private static void assertOpen(SessionPacketEnvelope receiver, ByteBuf wire, boolean tcp, boolean expected) {
        UdpFirstProtocol.PacketAuth.DecodedPacket out = new UdpFirstProtocol.PacketAuth.DecodedPacket();
        try {
            assertEquals(expected, receiver.open(wire.alloc(), wire, tcp, out));
            assertEquals(expected, out.payload != null);
        } finally {
            if (out.payload != null) out.payload.release();
        }
    }

    @Test
    void t04_transportConfigRejectsLegacyCoreConflictsAndPipelinePreventsDuplicates() {
        TransportConfig compConflict = TransportConfig.pureTcpServer(0);
        compConflict.setEnableCompression(true);
        compConflict.getTcpServerConfig().setTransportFlags(TransportFlags.COMPRESS_BOTH.flags());
        assertThrows(IllegalArgumentException.class, () -> compConflict.validateSecurity(true, false));

        TransportConfig encConflict = TransportConfig.pureTcpServer(0);
        encConflict.setAuthSecret("valid-secret");
        encConflict.setEnableEncryption(true);
        encConflict.getTcpServerConfig().setTransportFlags(TransportFlags.CIPHER_BOTH.flags());
        assertThrows(IllegalArgumentException.class, () -> encConflict.validateSecurity(true, false));

        TransportConfig egressConflict = TransportConfig.pureTcpServer(0);
        egressConflict.setEgressConfig(EgressConfig.client(EgressCodec.HTTP));
        egressConflict.getTcpServerConfig().setEgressConfig(EgressConfig.client(EgressCodec.ZLIB_STORED));
        assertThrows(IllegalArgumentException.class, () -> egressConflict.validateSecurity(true, false));

        // TransportPipeline idempotency & duplicate rejection
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
            TransportPipeline.installPhysicalClientEgress(ch.pipeline(), EgressConfig.none());
            TransportPipeline.installPhysicalClientEgress(ch.pipeline(), EgressConfig.none());
            TransportPipeline.installStreamCompression(ch.pipeline(), null,
                    TransportPipeline.CORE_ZIP_DECODER, TransportPipeline.CORE_ZIP_ENCODER,
                    true, true, 3, 65536, false);
            // Second install with different names must fail closed
            assertThrows(IllegalStateException.class, () ->
                    TransportPipeline.installStreamCompression(ch.pipeline(), null,
                            "dupDec", "dupEnc", true, true, 3, 65536, false));
            TransportPipeline.PipelineSnapshot snap = TransportPipeline.snapshot(ch.pipeline());
            assertEquals(1, snap.zlibDecoderCount);
            assertEquals(1, snap.zlibEncoderCount);
            assertFalse(snap.hasDuplicateCompression());
            assertFalse(snap.hasDuplicateEncryption());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void t06_pacingSchedulerEnforcesBudgetProtectsCriticalControlAndGatesKcp() {
        RecoveryMemoryBudget budget = new RecoveryMemoryBudget(64 * 1024, 8 * 1024);
        RecoveryMemoryBudget.Slice slice = new RecoveryMemoryBudget.Slice(budget, 16 * 1024);
        AtomicBoolean udpWritable = new AtomicBoolean(false);
        AtomicInteger sentCount = new AtomicInteger();
        UdpPath mockPath = new UdpPath() {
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
                return udpWritable.get();
            }

            @Override
            public boolean sendUdp(ByteBuf packet) {
                sentCount.incrementAndGet();
                packet.release();
                return true;
            }
        };
        SendBudget sb = new SendBudget(100_000, 10_000, 1_000_000, 10);
        UdpPacingScheduler sched = new UdpPacingScheduler(mockPath, sb, slice);
        try {
            // Enqueue 1 critical switch control + flood non-critical controls -> critical control never evicted
            assertTrue(sched.submit(UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL,
                    Unpooled.wrappedBuffer(new byte[64]), 0, 100L, true));
            for (int i = 0; i < 300; i++) {
                sched.submit(UdpPacingScheduler.Lane.CONTROL, UdpPacingScheduler.WireKind.CONTROL,
                        Unpooled.wrappedBuffer(new byte[32]), 0, 100L, false);
            }
            assertTrue(budget.usedBytes() <= budget.limitBytes());

            // Exhaust data slice with bulk frames -> strictly bounded and never exceeds global budget
            int acceptedBulk = 0;
            for (int i = 0; i < 64; i++) {
                if (sched.submit(UdpPacingScheduler.Lane.BULK, UdpPacingScheduler.WireKind.BULK_DATA,
                        Unpooled.wrappedBuffer(new byte[1024]), 0, 100L, false)) {
                    acceptedBulk++;
                }
            }
            assertTrue(acceptedBulk > 0 && acceptedBulk < 32, "Bulk queue must stop at slice budget cap");
            assertTrue(budget.usedBytes() <= budget.limitBytes());
            assertFalse(sched.canAcceptReliable(2048, 100L));

            // KcpCore SendGate stops flush BEFORE advancing segment xmit
            AtomicInteger kcpEmits = new AtomicInteger();
            KcpCore kcp = new KcpCore(1, (buf, core) -> {
                kcpEmits.incrementAndGet();
                buf.release();
            }, Unpooled.buffer().alloc());
            try {
                kcp.nodelay(1, 10, 2, 0);
                kcp.setSendGate(bytes -> false);
                kcp.update(100);
                ByteBuf payload = Unpooled.wrappedBuffer(new byte[512]);
                try {
                    assertEquals(512, kcp.send(payload));
                } finally {
                    payload.release();
                }
                kcp.flush();
                assertEquals(0, kcpEmits.get(), "SendGate=false must block KCP data emit");
                assertEquals(0L, kcp.txDataSegments(), "SendGate=false must NOT advance segment xmit/txDataSegments");
                assertTrue(kcp.isPacedOut());
            } finally {
                kcp.release();
            }

            // Flip writable -> drain releases all reserved budget cleanly
            udpWritable.set(true);
            sched.drain(2000L);
            assertTrue(sentCount.get() > 0);
        } finally {
            sched.close();
            slice.releaseAll();
        }
        assertEquals(0L, budget.usedBytes(), "All pacing reservations must refund to 0 on close");
    }

    @Test
    void n1_n4_nativeV4EgressAutoGrantZeroRttAntiAmpAndOpenClaimTable() {
        // 1. EgressCodec.AUTO recognizes RXU4
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
            EgressCodec.installServer(ch.pipeline(), EgressConfig.serverAutoAll(), EgressCodec.InnerProtocol.RSS_SOCKS);
            byte[] clientNonce = filled(NativeProtocol.CLIENT_NONCE_BYTES, 0x51);
            byte[] meta = "example.com:443".getBytes(StandardCharsets.UTF_8);
            byte[] earlyData = "GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8);

            // Issue server-signed grant
            long nowSec = 1_760_000_000L;
            long instanceId = 0x1122334455667788L;
            int generation = 7;
            long ticketId = 9001L;
            byte[] earlySecret = NativeProtocol.deriveDeterministicEarlySecret(
                    SIGNING_KEY, instanceId, generation, ticketId, "bob");
            byte[] ticket = NativeProtocol.signGrantTicket(SIGNING_KEY, instanceId, generation, ticketId,
                    nowSec, nowSec + 300, 4096, 64, 64, 0x0F, 0x07,
                    NativeProtocol.FLAG_AEAD, "bob", earlySecret);

            // Cold SESSION_OPEN must reject non-empty earlyData
            NativeProtocol.OpenRequest earlyOpen = new NativeProtocol.OpenRequest(1, 555L, 0, meta, earlyData);
            NativeProtocol.SessionOpen coldBad = new NativeProtocol.SessionOpen(
                    2, UdpCarrierMode.DIRECT, NativeProtocol.FLAG_AEAD | NativeProtocol.FLAG_MULTIPLEX,
                    0, 1200, 64, 64, 1001L, 1, clientNonce, "bob", null, earlyOpen);
            assertThrows(IllegalArgumentException.class, () ->
                    NativeProtocol.encodeSessionOpen(ch.alloc(), coldBad, SECRET, null));

            // Warm 0-RTT SESSION_OPEN passes EgressCodec.AUTO and decrypts early payload cleanly
            NativeProtocol.SessionOpen warm = new NativeProtocol.SessionOpen(
                    2, UdpCarrierMode.DIRECT, NativeProtocol.FLAG_AEAD | NativeProtocol.FLAG_MULTIPLEX,
                    0, 1200, 64, 64, 1001L, 1, clientNonce, "bob", ticket, earlyOpen);
            ByteBuf encoded = NativeProtocol.encodeSessionOpen(ch.alloc(), warm, SECRET, earlySecret);
            ch.writeInbound(encoded);
            assertEquals(EgressCodec.NONE, ch.attr(EgressCodec.ATTR_SELECTED).get(),
                    "EgressCodec.AUTO must accept RXU4 as valid NONE inner protocol");
            ByteBuf out = ch.readInbound();
            assertNotNull(out);
            try {
                NativeProtocol.DecodedSessionOpen dec = NativeProtocol.decodeAndVerifySessionOpen(
                        out, id -> SECRET,
                        (tk, peer) -> NativeProtocol.verifyGrantTicket(tk, SIGNING_KEY, instanceId, generation, nowSec + 10));
                assertNotNull(dec);
                assertTrue(dec.earlyDecrypted);
                assertFalse(dec.warmGrantRejected);
                assertNotNull(dec.open.initialOpen);
                assertEquals(1, dec.open.initialOpen.targetId);
                assertEquals(555L, dec.open.initialOpen.openId);
                assertArrayEquals(earlyData, dec.open.initialOpen.earlyData);

                // Restarted server instance rejects warm grant cleanly (warmGrantRejected=true, early NOT decrypted)
                NativeProtocol.DecodedSessionOpen restarted = NativeProtocol.decodeAndVerifySessionOpen(
                        out, id -> SECRET,
                        (tk, peer) -> NativeProtocol.verifyGrantTicket(tk, SIGNING_KEY, instanceId + 1, generation, nowSec + 10));
                assertNotNull(restarted);
                assertTrue(restarted.warmGrantRejected);
                assertFalse(restarted.earlyDecrypted);
                assertNull(restarted.open.initialOpen);
            } finally {
                out.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }

        // 2. Anti-amplification 3x budget
        NativeProtocol.AntiAmplificationWindow amp = new NativeProtocol.AntiAmplificationWindow(3);
        amp.recordReceived(100);
        assertTrue(amp.tryConsumeSend(250));
        assertFalse(amp.tryConsumeSend(51), "Must enforce 3x cap before address validation");
        amp.markAddressValidated();
        assertTrue(amp.tryConsumeSend(10_000));

        // 3. OpenClaimTable fail-closed tombstone retention (never evicts live tombstones!)
        RecoveryMemoryBudget claimBudget = new RecoveryMemoryBudget(64 * 1024, 16 * 1024);
        OpenClaimTable claims = new OpenClaimTable(16, 60_000L, claimBudget);
        try {
            byte[] d1 = new NativeProtocol.OpenRequest(1, 100L, 0, "a:80".getBytes(StandardCharsets.UTF_8), null).computeRequestDigest();
            byte[] d2 = new NativeProtocol.OpenRequest(1, 100L, 0, "b:80".getBytes(StandardCharsets.UTF_8), null).computeRequestDigest();
            OpenClaimTable.ClaimKey k0 = new OpenClaimTable.ClaimKey(1L, 1, "bob", 10L, 100L);
            assertEquals(OpenClaimTable.Outcome.NEW_CLAIM,
                    claims.tryClaim(k0, 1, false, d1, 1000L, 61_000L).outcome);
            assertEquals(OpenClaimTable.Outcome.DUPLICATE_IDENTICAL,
                    claims.tryClaim(k0, 1, false, d1, 2000L, 61_000L).outcome);
            assertEquals(OpenClaimTable.Outcome.CONFLICT_DIGEST_MISMATCH,
                    claims.tryClaim(k0, 1, false, d2, 2000L, 61_000L).outcome);

            // Fill remaining 15 slots -> slot 17 must fail closed with CAPACITY_FULL without evicting k0!
            for (int i = 1; i < 16; i++) {
                OpenClaimTable.ClaimKey ki = new OpenClaimTable.ClaimKey(1L, 1, "bob", 10L, 100L + i);
                assertEquals(OpenClaimTable.Outcome.NEW_CLAIM,
                        claims.tryClaim(ki, i + 1, false, d1, 2000L, 61_000L).outcome);
            }
            OpenClaimTable.ClaimKey overflow = new OpenClaimTable.ClaimKey(1L, 1, "bob", 10L, 999L);
            assertEquals(OpenClaimTable.Outcome.CAPACITY_FULL,
                    claims.tryClaim(overflow, 99, false, d1, 3000L, 61_000L).outcome);
            assertNotNull(claims.find(k0, 3000L), "Active tombstone k0 must NEVER be evicted when full");

            // After tombstone expiry, pruning frees slots and accepts new claim
            assertEquals(OpenClaimTable.Outcome.NEW_CLAIM,
                    claims.tryClaim(overflow, 99, false, d1, 62_000L, 122_000L).outcome);
        } finally {
            claims.clear();
        }
        assertEquals(0L, claimBudget.usedBytes(), "OpenClaimTable must refund all budget on clear");
    }
}
