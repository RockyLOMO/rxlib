package org.rx.net.transport.core.internal;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.io.Bytes;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.udp.UdpSequenceWindow;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;

import static org.rx.net.transport.core.path.UdpFirstProtocol.AUTH_TAG_BYTES;
import static org.rx.net.transport.core.path.UdpFirstProtocol.ENVELOPE_HEADER_BYTES;
import static org.rx.net.transport.core.path.UdpFirstProtocol.ENVELOPE_OVERHEAD_BYTES;
import static org.rx.net.transport.core.path.UdpFirstProtocol.FLAG_AEAD;

/**
 * Event-loop confined authenticated session envelope shared by RXU3 and RXU4.
 * Each wire codec keeps its own key derivation and exposes its original public packet type.
 */
public abstract class SessionPacketEnvelope {
    protected static final long SEQUENCE_LIMIT = Long.MAX_VALUE - 1024L;

    private final int version;
    private final int replayWindowBits;
    private final long sessionId;
    private final boolean aead;
    private final SecretKeySpec txKey;
    private final SecretKeySpec rxKey;
    private final int txSalt;
    private final int rxSalt;

    private Mac txMac;
    private Mac rxMac;
    private Cipher txCipher;
    private Cipher rxCipher;

    private int txEpoch = 1;
    private long txSeq = 0L;

    private int rxUdpEpoch = 1;
    private UdpSequenceWindow rxUdpReplay;
    private int rxTcpEpoch = 1;
    private UdpSequenceWindow rxTcpReplay;

    // T09: Reusing these event-loop-confined crypto buffers avoids roughly four heap byte[]
    // allocations per packet once the scratch arrays have grown to fit the payload.
    private final byte[] nonceScratch = new byte[12];
    private final byte[] aadScratch = new byte[ENVELOPE_HEADER_BYTES];
    private byte[] txPlainScratch = new byte[2048];
    private byte[] txCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
    private byte[] rxCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
    private byte[] rxPlainScratch = new byte[2048];
    private final byte[] rxTagScratch = new byte[AUTH_TAG_BYTES];
    private final byte[] macDigestScratch = new byte[32];

    protected SessionPacketEnvelope(int version, int replayWindowBits, long sessionId, boolean aead,
                                    byte[] txKeyBytes, int txSalt, byte[] rxKeyBytes, int rxSalt) {
        this.version = version;
        this.replayWindowBits = replayWindowBits;
        rxUdpReplay = new UdpSequenceWindow(replayWindowBits);
        rxTcpReplay = new UdpSequenceWindow(replayWindowBits);
        this.sessionId = sessionId;
        this.aead = aead;
        String alg = aead ? "AES" : "HmacSHA256";
        this.txKey = new SecretKeySpec(txKeyBytes, alg);
        this.rxKey = new SecretKeySpec(rxKeyBytes, alg);
        this.txSalt = txSalt;
        this.rxSalt = rxSalt;
        try {
            if (aead) {
                this.txCipher = Cipher.getInstance("AES/GCM/NoPadding");
                this.rxCipher = Cipher.getInstance("AES/GCM/NoPadding");
            } else {
                this.txMac = Mac.getInstance("HmacSHA256");
                this.txMac.init(this.txKey);
                this.rxMac = Mac.getInstance("HmacSHA256");
                this.rxMac.init(this.rxKey);
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(version == UdpFirstProtocol.VERSION
                    ? "Crypto init failed" : "SessionPacketAuth crypto init failed", e);
        }
    }

    private static byte[] ensureCap(byte[] buf, int needed) {
        return buf.length >= needed ? buf : new byte[Math.max(needed, buf.length * 2)];
    }

    public final boolean isAead() {
        return aead;
    }

    public final long sessionId() {
        return sessionId;
    }

    public final long txSeq() {
        return txSeq;
    }

    public final void setTxSeqForTest(long seq) {
        this.txSeq = seq;
    }

    public final void advanceTxEpoch(int newEpoch) {
        if (newEpoch > txEpoch) {
            txEpoch = newEpoch;
            txSeq = 0L;
        }
    }

    public final void advanceRxEpoch(int newEpoch) {
        if (newEpoch > rxUdpEpoch) {
            rxUdpEpoch = newEpoch;
            rxUdpReplay = new UdpSequenceWindow(replayWindowBits);
        }
        if (newEpoch > rxTcpEpoch) {
            rxTcpEpoch = newEpoch;
            rxTcpReplay = new UdpSequenceWindow(replayWindowBits);
        }
    }

    /**
     * Seals an outbound packet for {@code epoch}. The caller retains ownership of the payload.
     * This method borrows {@code payload} without releasing it and returns a packet the caller must release.
     */
    public final ByteBuf seal(ByteBufAllocator alloc, int pktType, int epoch, ByteBuf payload) {
        return sealInternal(alloc, pktType, epoch, false, 0, payload);
    }

    protected final ByteBuf sealInternal(ByteBufAllocator alloc, int pktType, int epoch,
                                         boolean hasTag, int tag, ByteBuf payload) {
        if (epoch < 1) {
            throw new IllegalArgumentException("epoch must be >= 1");
        }
        advanceTxEpoch(epoch);
        if (txSeq >= SEQUENCE_LIMIT) {
            throw new IllegalStateException(version == UdpFirstProtocol.VERSION
                    ? "PacketAuth sequence exhausted for epoch=" + txEpoch + " (fail-closed)"
                    : "Native v4 SessionPacketAuth txSeq exhausted (fail-closed)");
        }
        long seq = ++txSeq;
        int bodyLen = payload == null ? 0 : payload.readableBytes();
        int payloadLen = (hasTag ? 4 : 0) + bodyLen;
        int verFlags = ((version & 0x0F) << 4) | (aead ? FLAG_AEAD : 0);

        ByteBuf out = alloc.ioBuffer(ENVELOPE_HEADER_BYTES + payloadLen + AUTH_TAG_BYTES);
        out.writeByte(verFlags);
        out.writeByte(pktType);
        out.writeLong(sessionId);
        out.writeInt(epoch);
        out.writeLong(seq);

        out.getBytes(out.readerIndex(), aadScratch, 0, ENVELOPE_HEADER_BYTES);
        if (payloadLen > 0) {
            txPlainScratch = ensureCap(txPlainScratch, payloadLen);
            int off = 0;
            if (hasTag) {
                Bytes.writeInt(txPlainScratch, 0, tag);
                off = 4;
            }
            if (bodyLen > 0) {
                payload.getBytes(payload.readerIndex(), txPlainScratch, off, bodyLen);
            }
        }
        try {
            sealPayload(out, epoch, seq, payloadLen);
            return out;
        } catch (GeneralSecurityException e) {
            out.release();
            throw new IllegalStateException(aead ? "AEAD seal failed" : "HMAC seal failed", e);
        }
    }

    private void sealPayload(ByteBuf out, int epoch, long seq, int payloadLen) throws GeneralSecurityException {
        if (aead) {
            fillNonce(epoch ^ txSalt, seq);
            txCipher.init(Cipher.ENCRYPT_MODE, txKey, new GCMParameterSpec(128, nonceScratch));
            txCipher.updateAAD(aadScratch);
            int needed = version == UdpFirstProtocol.VERSION
                    ? txCipher.getOutputSize(payloadLen) : payloadLen + AUTH_TAG_BYTES;
            txCipherScratch = ensureCap(txCipherScratch, needed);
            int written = txCipher.doFinal(txPlainScratch, 0, payloadLen, txCipherScratch, 0);
            out.writeBytes(txCipherScratch, 0, written);
        } else {
            if (payloadLen > 0) {
                out.writeBytes(txPlainScratch, 0, payloadLen);
            }
            computeMac(txMac, txPlainScratch, payloadLen);
            out.writeBytes(macDigestScratch, 0, AUTH_TAG_BYTES);
        }
    }

    /**
     * Borrows {@code wire} without releasing it, checks authentication and replay protection,
     * and decrypts the payload into {@code out} when AEAD is enabled.
     * Returns {@code true} on success. The caller owns {@code out.payload} and must release it.
     * Returns {@code false} on authentication, version, session or replay failure without leaking a buffer.
     * Rejected packets do not advance either replay window.
     */
    public final boolean open(ByteBufAllocator alloc, ByteBuf wire, boolean fromTcp,
                              UdpFirstProtocol.PacketAuth.DecodedPacket out) {
        if (wire == null || wire.readableBytes() < ENVELOPE_OVERHEAD_BYTES) {
            return false;
        }
        int pos = wire.readerIndex();
        int verFlags = wire.getUnsignedByte(pos);
        int ver = (verFlags >>> 4) & 0x0F;
        boolean pktAead = (verFlags & FLAG_AEAD) != 0;
        if (ver != version || pktAead != aead) {
            return false;
        }
        int pktType = wire.getUnsignedByte(pos + 1);
        long sid = wire.getLong(pos + 2);
        if (sid != sessionId) {
            return false;
        }
        int epoch = wire.getInt(pos + 10);
        long seq = wire.getLong(pos + 14);
        if (epoch < 1 || seq < 1) {
            return false;
        }

        // Check for replay before decryption or payload allocation.
        int trackedEpoch = fromTcp ? rxTcpEpoch : rxUdpEpoch;
        if (epoch < trackedEpoch) {
            return false;
        }
        UdpSequenceWindow win = fromTcp ? rxTcpReplay : rxUdpReplay;
        if (epoch == trackedEpoch && win.isDuplicate(seq)) {
            return false;
        }

        int actualPlainLen;
        try {
            actualPlainLen = openPayload(wire, pos, epoch, seq);
        } catch (GeneralSecurityException e) {
            return false;
        }
        if (actualPlainLen < 0) {
            return false;
        }

        // Commit the replay window only after cryptographic verification succeeds.
        if (epoch > trackedEpoch) {
            UdpSequenceWindow fresh = new UdpSequenceWindow(replayWindowBits);
            fresh.mark(seq);
            if (fromTcp) {
                rxTcpEpoch = epoch;
                rxTcpReplay = fresh;
            } else {
                rxUdpEpoch = epoch;
                rxUdpReplay = fresh;
            }
        } else {
            if (win.isDuplicate(seq)) {
                return false;
            }
            win.mark(seq);
        }

        // RXU3 returns an expandable buffer. RXU4 bounds capacity to the authenticated payload.
        ByteBuf payloadBuf = version == UdpFirstProtocol.VERSION
                ? alloc.ioBuffer(actualPlainLen) : alloc.ioBuffer(actualPlainLen, Math.max(1, actualPlainLen));
        if (actualPlainLen > 0) {
            payloadBuf.writeBytes(rxPlainScratch, 0, actualPlainLen);
        }
        out.pktType = pktType;
        out.sessionId = sid;
        out.epoch = epoch;
        out.seq = seq;
        out.payload = payloadBuf;
        return true;
    }

    private int openPayload(ByteBuf wire, int pos, int epoch, long seq) throws GeneralSecurityException {
        wire.getBytes(pos, aadScratch, 0, ENVELOPE_HEADER_BYTES);
        int bodyAndTagLen = wire.readableBytes() - ENVELOPE_HEADER_BYTES;
        int payloadLen = bodyAndTagLen - AUTH_TAG_BYTES;
        if (aead) {
            fillNonce(epoch ^ rxSalt, seq);
            rxCipherScratch = ensureCap(rxCipherScratch, bodyAndTagLen);
            wire.getBytes(pos + ENVELOPE_HEADER_BYTES, rxCipherScratch, 0, bodyAndTagLen);
            rxCipher.init(Cipher.DECRYPT_MODE, rxKey, new GCMParameterSpec(128, nonceScratch));
            rxCipher.updateAAD(aadScratch);
            int needed = version == UdpFirstProtocol.VERSION
                    ? Math.max(payloadLen, rxCipher.getOutputSize(bodyAndTagLen)) : Math.max(1, payloadLen);
            rxPlainScratch = ensureCap(rxPlainScratch, needed);
            return rxCipher.doFinal(rxCipherScratch, 0, bodyAndTagLen, rxPlainScratch, 0);
        }
        if (payloadLen > 0) {
            rxPlainScratch = ensureCap(rxPlainScratch, payloadLen);
            wire.getBytes(pos + ENVELOPE_HEADER_BYTES, rxPlainScratch, 0, payloadLen);
        }
        wire.getBytes(pos + ENVELOPE_HEADER_BYTES + payloadLen, rxTagScratch, 0, AUTH_TAG_BYTES);
        computeMac(rxMac, rxPlainScratch, payloadLen);
        int diff = 0;
        for (int i = 0; i < AUTH_TAG_BYTES; i++) {
            diff |= (macDigestScratch[i] ^ rxTagScratch[i]);
        }
        return diff == 0 ? payloadLen : -1;
    }

    private void computeMac(Mac mac, byte[] plain, int len) throws GeneralSecurityException {
        mac.reset();
        mac.update(aadScratch);
        if (len > 0) {
            mac.update(plain, 0, len);
        }
        mac.doFinal(macDigestScratch, 0);
    }

    private void fillNonce(int saltWord, long seq) {
        Bytes.writeInt(nonceScratch, 0, saltWord);
        Bytes.writeLong(nonceScratch, 4, seq);
    }
}
