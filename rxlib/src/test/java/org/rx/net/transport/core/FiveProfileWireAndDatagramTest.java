package org.rx.net.transport.core;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.rx.net.EgressCodec;
import org.rx.net.rss.profile.RssProfile;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies P1-3 v3 five-profile wire encoding/decoding (no 2-bit collisions, no silent v2 downgrade)
 * across TransportProtocol full RXTC and TransportCoreCarrier lightweight v3 framing.
 */
class FiveProfileWireAndDatagramTest {

    @Test
    void transportProtocolV3RoundTripsAllFiveProfilesAndCarriersAndRejectsLegacyV2Adaptive() {
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        byte[] secret = "test-v3-secret-key".getBytes(StandardCharsets.UTF_8);
        byte[] clientNonce = TransportProtocol.randomBytes(TransportProtocol.CLIENT_NONCE_BYTES);
        byte[] serverNonce = TransportProtocol.randomBytes(TransportProtocol.SERVER_NONCE_BYTES);

        // 1) plain stays on VERSION (v2)
        ByteBuf plainHello = TransportProtocol.encodeHello(alloc,
                TransportProtocol.FLAG_RAW_STREAM | TransportProtocol.FLAG_COMPRESS,
                EgressCodec.NONE, 3, 1280, 1001L, clientNonce, "peer-plain", secret);
        try {
            assertEquals(TransportProtocol.VERSION, plainHello.getByte(plainHello.readerIndex() + 4));
            TransportProtocol.Hello decoded = TransportProtocol.tryDecodeHello(plainHello);
            assertNotNull(decoded);
            assertTrue(TransportProtocol.verifyHelloAuth(secret, decoded));
            assertEquals(0, decoded.flags & TransportProtocol.FLAG_ADAPTIVE_UDP);
        } finally {
            plainHello.release();
        }

        // 2) All 4 enhanced profiles x {direct, udpHop, udp2raw} encode as VERSION_V3 and round-trip cleanly
        int[] enhancedIds = {
                RssProfile.DAILY_ID,
                RssProfile.WEAK_ID,
                RssProfile.GAME_FEC_ID,
                RssProfile.GAME_REPLICATION_ID
        };
        int[] carrierFlags = {
                0,
                TransportProtocol.FLAG_UDP_HOP,
                TransportProtocol.FLAG_UDP2RAW
        };
        for (int profileId : enhancedIds) {
            for (int carrier : carrierFlags) {
                int flags = TransportProtocol.FLAG_RAW_STREAM
                        | TransportProtocol.FLAG_ADAPTIVE_UDP
                        | TransportProtocol.FLAG_UDP_FIRST
                        | TransportProtocol.encodeProfileFlag(profileId)
                        | carrier;
                ByteBuf hello = TransportProtocol.encodeHello(alloc, flags, EgressCodec.NONE,
                        3, 1280, 2000L + profileId, clientNonce, "peer-" + profileId, secret);
                try {
                    assertEquals(TransportProtocol.VERSION_V3, hello.getByte(hello.readerIndex() + 4),
                            "Enhanced profile " + profileId + " must use v3");
                    TransportProtocol.Hello decoded = TransportProtocol.tryDecodeHello(hello);
                    assertNotNull(decoded);
                    assertTrue(TransportProtocol.verifyHelloAuth(secret, decoded));
                    assertEquals(profileId, TransportProtocol.decodeProfileFlag(decoded.flags));
                    assertEquals((carrier & TransportProtocol.FLAG_UDP_HOP) != 0,
                            (decoded.flags & TransportProtocol.FLAG_UDP_HOP) != 0);
                    assertEquals((carrier & TransportProtocol.FLAG_UDP2RAW) != 0,
                            (decoded.flags & TransportProtocol.FLAG_UDP2RAW) != 0);
                } finally {
                    hello.release();
                }

                int aliasPort = (carrier & TransportProtocol.FLAG_UDP_HOP) != 0 ? 20001 : 20000;
                ByteBuf ack = TransportProtocol.encodeHelloAck(alloc, flags, EgressCodec.NONE,
                        3, 1280, 20000, aliasPort, 2000L + profileId, clientNonce, serverNonce, "srv", secret);
                try {
                    assertEquals(TransportProtocol.VERSION_V3, ack.getByte(ack.readerIndex() + 4));
                    TransportProtocol.HelloAck decodedAck = TransportProtocol.tryDecodeHelloAck(ack);
                    assertNotNull(decodedAck);
                    assertTrue(TransportProtocol.verifyHelloAckAuth(secret, clientNonce, decodedAck));
                    assertEquals(profileId, TransportProtocol.decodeProfileFlag(decodedAck.flags));
                } finally {
                    ack.release();
                }
            }
        }

        // 3) Legacy v2 wire packet carrying FLAG_ADAPTIVE_UDP must be explicitly rejected (no silent downgrade)
        ByteBuf forgedLegacyV2 = TransportProtocol.encodeHello(alloc,
                TransportProtocol.FLAG_RAW_STREAM | TransportProtocol.FLAG_ADAPTIVE_UDP
                        | TransportProtocol.encodeProfileFlag(RssProfile.WEAK_ID),
                EgressCodec.NONE, 3, 1280, 3001L, clientNonce, "legacy", secret);
        try {
            forgedLegacyV2.setByte(forgedLegacyV2.readerIndex() + 4, TransportProtocol.VERSION);
            assertThrows(IllegalArgumentException.class, () -> TransportProtocol.tryDecodeHello(forgedLegacyV2));
        } finally {
            forgedLegacyV2.release();
        }

        // 4) Mutually exclusive carrier flags and plain + hop/udp2raw rejected on wire
        assertThrows(IllegalArgumentException.class, () -> TransportProtocol.encodeHello(alloc,
                TransportProtocol.FLAG_ADAPTIVE_UDP | TransportProtocol.FLAG_UDP_HOP | TransportProtocol.FLAG_UDP2RAW
                        | TransportProtocol.encodeProfileFlag(RssProfile.DAILY_ID),
                EgressCodec.NONE, 0, 1280, 4001L, clientNonce, "bad", secret));
        assertThrows(IllegalArgumentException.class, () -> TransportProtocol.encodeHello(alloc,
                TransportProtocol.FLAG_UDP_HOP,
                EgressCodec.NONE, 0, 1280, 4002L, clientNonce, "bad-plain-hop", secret));
        assertThrows(IllegalArgumentException.class, () -> TransportProtocol.encodeHello(alloc,
                TransportProtocol.FLAG_UDP2RAW,
                EgressCodec.NONE, 0, 1280, 4003L, clientNonce, "bad-plain-raw", secret));
    }

    @Test
    void lightweightAckMacBindsV3ProfileAndCarrierBitsUniquely() {
        byte[] secret = "test-lw-v3-secret".getBytes(StandardCharsets.UTF_8);
        byte[] clientNonce = TransportProtocol.randomBytes(TransportProtocol.CLIENT_NONCE_BYTES);
        byte[] serverNonce = TransportProtocol.randomBytes(TransportProtocol.SERVER_NONCE_BYTES);

        int[] profiles = {RssProfile.DAILY_ID, RssProfile.WEAK_ID, RssProfile.GAME_FEC_ID, RssProfile.GAME_REPLICATION_ID};
        for (int p : profiles) {
            int baseFlags = 1 | (p << 4);
            byte[] macDirect = TransportProtocol.computeLightweightAckMac(secret, (byte) 3, baseFlags,
                    EgressCodec.NONE.wireCode(), 3, 1280, 20000, 20000, 99L, clientNonce, serverNonce);
            byte[] macHop = TransportProtocol.computeLightweightAckMac(secret, (byte) 3, baseFlags | (1 << 2),
                    EgressCodec.NONE.wireCode(), 3, 1280, 20000, 20001, 99L, clientNonce, serverNonce);
            byte[] macRaw = TransportProtocol.computeLightweightAckMac(secret, (byte) 3, baseFlags | (1 << 3),
                    EgressCodec.NONE.wireCode(), 3, 1280, 20000, 20000, 99L, clientNonce, serverNonce);

            assertTrue(TransportProtocol.verifyLightweightAckMac(secret, (byte) 3, baseFlags,
                    EgressCodec.NONE.wireCode(), 3, 1280, 20000, 20000, 99L, clientNonce, serverNonce, macDirect));
            // Version downgrade (3 -> 1) must fail MAC verification
            assertFalse(TransportProtocol.verifyLightweightAckMac(secret, (byte) 1, baseFlags,
                    EgressCodec.NONE.wireCode(), 3, 1280, 20000, 20000, 99L, clientNonce, serverNonce, macDirect));
            assertFalse(java.util.Arrays.equals(macDirect, macHop));
            assertFalse(java.util.Arrays.equals(macDirect, macRaw));
            assertFalse(java.util.Arrays.equals(macHop, macRaw));
        }
    }
}
