package org.rx.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.transport.core.wire.NativeProtocol;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class NativeCryptoTest {

    @Test
    void platformDetectionTargetsLinuxX86_64Only() {
        assertTrue(NativeCrypto.isSupportedPlatform("Linux", "amd64"));
        assertTrue(NativeCrypto.isSupportedPlatform("Linux", "x86_64"));
        assertFalse(NativeCrypto.isSupportedPlatform("Linux", "aarch64"));
        assertFalse(NativeCrypto.isSupportedPlatform("Windows 11", "amd64"));
        assertFalse(NativeCrypto.isSupportedPlatform("Mac OS X", "x86_64"));
        assertFalse(NativeCrypto.isSupportedPlatform(null, "amd64"));
        assertFalse(NativeCrypto.isSupportedPlatform("Linux", null));
    }

    @Test
    void aesGcmAndHmacAreBitExactWithJdkAcrossSizesAndKeyLengths() throws Exception {
        NativeCrypto.warmup();
        assertNotNull(NativeCrypto.providerName());
        assertFalse(NativeCrypto.providerName().isEmpty());

        byte[] aad = "rx-native-crypto-aad-22".getBytes(StandardCharsets.US_ASCII);
        int[] keyLens = {16, 32};
        int[] sizes = {0, 1, 15, 16, 17, 1180, 16384};
        long seq = 1L;
        for (int keyLen : keyLens) {
            byte[] keyBytes = new byte[keyLen];
            for (int i = 0; i < keyLen; i++) {
                keyBytes[i] = (byte) (i * 19 + keyLen);
            }
            SecretKeySpec key = new SecretKeySpec(keyBytes, "AES");
            Cipher activeEnc = NativeCrypto.newAesGcmCipher();
            Cipher activeDec = NativeCrypto.newAesGcmCipher();
            Cipher jdkEnc = NativeCrypto.newJdkAesGcmCipher();
            Cipher jdkDec = NativeCrypto.newJdkAesGcmCipher();

            for (int size : sizes) {
                byte[] plain = new byte[size];
                for (int i = 0; i < size; i++) {
                    plain[i] = (byte) (i * 31 + size);
                }
                byte[] nonce = nonceFor(++seq);

                // Active -> JDK
                activeEnc.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                activeEnc.updateAAD(aad);
                byte[] ct1 = activeEnc.doFinal(plain);

                jdkDec.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                jdkDec.updateAAD(aad);
                assertArrayEquals(plain, jdkDec.doFinal(ct1));

                // JDK -> Active
                byte[] nonce2 = nonceFor(++seq);
                jdkEnc.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce2));
                jdkEnc.updateAAD(aad);
                byte[] ct2 = jdkEnc.doFinal(plain);

                activeDec.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce2));
                activeDec.updateAAD(aad);
                assertArrayEquals(plain, activeDec.doFinal(ct2));

                // Tamper rejection
                byte[] tampered = ct2.clone();
                tampered[tampered.length - 1] ^= 0x01;
                activeDec.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce2));
                activeDec.updateAAD(aad);
                assertThrows(AEADBadTagException.class, () -> activeDec.doFinal(tampered));
            }
        }

        byte[] hmacKey = "rx-hmac-parity-key-0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        byte[] msg = "rx-hmac-payload-check".getBytes(StandardCharsets.US_ASCII);
        Mac activeMac = NativeCrypto.newHmacSha256();
        activeMac.init(new SecretKeySpec(hmacKey, NativeCrypto.HMAC_SHA256_ALGORITHM));
        Mac jdkMac = NativeCrypto.newJdkHmacSha256();
        jdkMac.init(new SecretKeySpec(hmacKey, NativeCrypto.HMAC_SHA256_ALGORITHM));
        assertArrayEquals(jdkMac.doFinal(msg), activeMac.doFinal(msg));
    }

    @Test
    void sessionPacketEnvelopeRoundTripsEmptySmallAndMtuPayloadsWithZeroLeaks() {
        byte[] secret = "rx-envelope-secret-32-bytes-long".getBytes(StandardCharsets.UTF_8);
        byte[] cNonce = new byte[16];
        byte[] sNonce = new byte[16];
        cNonce[0] = 3;
        sNonce[0] = 7;

        NativeProtocol.SessionPacketAuth client = NativeProtocol.SessionPacketAuth.derive(
                secret, 42L, 2, UdpCarrierMode.DIRECT, true, false, cNonce, sNonce);
        NativeProtocol.SessionPacketAuth server = NativeProtocol.SessionPacketAuth.derive(
                secret, 42L, 2, UdpCarrierMode.DIRECT, true, true, cNonce, sNonce);
        UdpFirstProtocol.PacketAuth.DecodedPacket decoded = new UdpFirstProtocol.PacketAuth.DecodedPacket();

        int[] sizes = {0, 1, 15, 16, 17, 1180};
        for (int size : sizes) {
            ByteBuf plain = ByteBufAllocator.DEFAULT.ioBuffer(size + 4);
            plain.writerIndex(4).readerIndex(4);
            for (int i = 0; i < size; i++) {
                plain.writeByte((byte) (i * 17 + size));
            }
            ByteBuf sealed = null;
            try {
                sealed = client.sealTaggedWithHeadroom(
                        ByteBufAllocator.DEFAULT, NativeProtocol.PKT_STREAM_KCP_DATA, 1, 0x12345678, plain);
                assertTrue(server.open(ByteBufAllocator.DEFAULT, sealed, false, decoded));
                try {
                    assertEquals(size + 4, decoded.payload.readableBytes());
                    assertEquals(0x12345678, decoded.payload.readInt());
                    for (int i = 0; i < size; i++) {
                        assertEquals((byte) (i * 17 + size), decoded.payload.readByte());
                    }
                } finally {
                    decoded.payload.release();
                    decoded.payload = null;
                }
            } finally {
                plain.release();
                if (sealed != null) {
                    sealed.release();
                }
            }
        }
    }

    private static byte[] nonceFor(long seq) {
        byte[] nonce = new byte[12];
        nonce[0] = 0x5A;
        for (int i = 11; i >= 4; i--) {
            nonce[i] = (byte) seq;
            seq >>>= 8;
        }
        return nonce;
    }
}
