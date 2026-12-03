package org.rx.net.transport.core.wire;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.path.UdpCarrierMode;
import org.rx.net.transport.core.path.UdpFirstProtocol;
import org.rx.net.udp.UdpSequenceWindow;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Native Transport Core v4 wire codec &amp; cryptographic primitives ("RXU4", version 4) supporting:
 * <ul>
 *   <li>Cold 1-RTT {@code SESSION_OPEN} (optionally carrying initial {@code STREAM_OPEN}/{@code DATAGRAM_OPEN} metadata).</li>
 *   <li>Warm 0-RTT ticket/grant {@code SESSION_OPEN} with domain-separated {@link EarlyPacketAuth} encrypted early payload.</li>
 *   <li>Hot live-session multiplexed {@code STREAM_OPEN} / {@code DATAGRAM_OPEN} with zero extra handshake or RPC.</li>
 *   <li>Scheme B shared authenticated session + per-stream independent KCP + independent non-ARQ {@code DatagramFlow}.</li>
 *   <li>Session-level challenge-bound {@code TCP_BIND} / {@code TCP_BIND_ACK} and batched {@code STREAM_RESUME_STATE}.</li>
 *   <li>Fail-closed 3x anti-amplification budget before source-address validation and monotonic sequence wrap-around guard.</li>
 * </ul>
 *
 * <p>Transport Core remains strictly business-agnostic: OPEN metadata is treated as opaque authenticated bytes
 * (RSS adapters encode target address/port inside metadata).</p>
 */
public final class NativeProtocol {
    public static final int MAGIC = 0x52585534; // "RXU4"
    public static final int VERSION = 4;

    // Security & capability flags in SESSION_OPEN / SESSION_ACK
    public static final int FLAG_AEAD = 1;
    public static final int FLAG_COMPRESS = 1 << 1;
    public static final int FLAG_WARM_GRANT = 1 << 2;
    public static final int FLAG_HAS_INITIAL_OPEN = 1 << 3;
    public static final int FLAG_MULTIPLEX = 1 << 4;
    public static final int VALID_SESSION_FLAGS_MASK =
            FLAG_AEAD | FLAG_COMPRESS | FLAG_WARM_GRANT | FLAG_HAS_INITIAL_OPEN | FLAG_MULTIPLEX;

    // Open flags
    public static final int OPEN_FLAG_DATAGRAM = 1;
    public static final int OPEN_FLAG_HAS_EARLY_DATA = 1 << 1;
    public static final int OPEN_FLAG_ALLOW_EARLY_FORWARD = 1 << 2;

    // Early decision codes in SESSION_ACK & OPEN_RESULT (N4 explicit semantics)
    public static final int EARLY_NONE = 0;
    public static final int EARLY_ACCEPTED_BUFFERED = 1;
    public static final int EARLY_ACCEPTED_FORWARDED = 2;
    public static final int EARLY_REJECTED_NOT_EXECUTED = 3;
    public static final int EARLY_UNKNOWN = 4;

    // OPEN_RESULT status codes
    public static final int OPEN_STATUS_OK = 0;
    public static final int OPEN_STATUS_DENIED = 1;
    public static final int OPEN_STATUS_CONNECT_FAILED = 2;
    public static final int OPEN_STATUS_CAPACITY_EXCEEDED = 3;
    public static final int OPEN_STATUS_INVALID_REQUEST = 4;
    public static final int OPEN_STATUS_NOT_EXECUTED = 5;
    public static final int OPEN_STATUS_UNKNOWN = 6;
    public static final int OPEN_STATUS_CONFLICT = 7;

    // Wire v4 packet types
    public static final int PKT_SESSION_OPEN = 0x01;
    public static final int PKT_SESSION_ACK = 0x02;
    public static final int PKT_STREAM_OPEN = 0x03;
    public static final int PKT_DATAGRAM_OPEN = 0x04;
    public static final int PKT_OPEN_RESULT = 0x05;
    public static final int PKT_STREAM_KCP_DATA = 0x06;
    public static final int PKT_STREAM_KCP_CTRL = 0x07;
    public static final int PKT_STREAM_TCP_DATA = 0x08;
    public static final int PKT_STREAM_FEC_CTRL = 0x09;
    public static final int PKT_STREAM_RESET = 0x0A;
    public static final int PKT_DATAGRAM_DATA = 0x0B;
    public static final int PKT_DATAGRAM_TCP_DATA = 0x0C;
    public static final int PKT_DATAGRAM_FEC_CTRL = 0x0D;
    public static final int PKT_DATAGRAM_CLOSE = 0x0E;
    public static final int PKT_PROBE = 0x10;
    public static final int PKT_PROBE_ACK = 0x11;
    public static final int PKT_SWITCH_PREPARE = 0x12;
    public static final int PKT_SWITCH_READY = 0x13;
    public static final int PKT_SWITCH_COMMIT = 0x14;
    public static final int PKT_SWITCH_COMMIT_ACK = 0x15;
    public static final int PKT_STREAM_RESUME_STATE = 0x16;
    public static final int PKT_NAT_REBIND_CHALLENGE = 0x17;
    public static final int PKT_NAT_REBIND_ACK = 0x18;
    public static final int PKT_HEALTH_ADVISORY = 0x19;
    public static final int PKT_TCP_BIND = 0x1A;
    public static final int PKT_TCP_BIND_ACK = 0x1B;
    public static final int PKT_GOAWAY = 0x1C;
    public static final int PKT_SESSION_CLOSE = 0x1D;

    // Bounds & header sizes
    public static final int ENVELOPE_HEADER_BYTES = 22; // [verFlags:1][pktType:1][sessionId:8][epoch:4][seq:8]
    public static final int AUTH_TAG_BYTES = 16;
    public static final int ENVELOPE_OVERHEAD_BYTES = ENVELOPE_HEADER_BYTES + AUTH_TAG_BYTES;
    public static final int STREAM_PREFIX_BYTES = 4; // streamId / flowId inside encrypted payload
    public static final int CLIENT_NONCE_BYTES = 20;
    public static final int SERVER_NONCE_BYTES = 16;
    public static final int BIND_CHALLENGE_BYTES = 16;
    public static final int EARLY_SECRET_BYTES = 32;
    public static final int MAX_PEER_ID_BYTES = 64;
    public static final int MAX_OPEN_METADATA_BYTES = 384;
    public static final int MAX_EARLY_DATA_BYTES = 16 * 1024;
    public static final int DEFAULT_MAX_STREAMS_PER_SESSION = 64;
    public static final int DEFAULT_MAX_FLOWS_PER_SESSION = 64;
    public static final int REPLAY_WINDOW_BITS = 1024;

    private static final byte[] GRANT_SIGN_DOMAIN = "rxlib-native-v4-grant-sign".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SESSION_OPEN_DOMAIN = "rxlib-native-v4-session-open".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SESSION_ACK_DOMAIN = "rxlib-native-v4-session-ack".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EARLY_KEY_DOMAIN = "rxlib-native-v4-early-aead".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SESSION_KEY_DOMAIN = "rxlib-native-v4-session-key".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TCP_BIND_DOMAIN = "rxlib-native-v4-tcp-bind".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TCP_BIND_ACK_DOMAIN = "rxlib-native-v4-tcp-bind-ack".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EMPTY = new byte[0];

    private NativeProtocol() {
    }

    // ---- 1. Short-lived RPC NativeGrant (memory-only, server-instance bound, never logged) ----

    public static final class NativeGrant implements Serializable {
        private static final long serialVersionUID = 1L;
        public static final int WIRE_VERSION = 1;

        public final long serverInstanceId;
        public final int serverGeneration;
        public final long ticketId;
        public final long issuedAtEpochSeconds;
        public final long expiresAtEpochSeconds;
        public final int maxEarlyBytes;
        public final int maxStreams;
        public final int maxFlows;
        public final int allowedProfilesMask;
        public final int allowedCarriersMask;
        public final int requiredSecurityFlags;
        public final String peerId;
        public final byte[] ticketBytes;
        /** Transmitted strictly over authenticated encrypted RPC, never persisted or logged. */
        public final transient byte[] earlySecret;
        /** Serialized copy strictly for authenticated FAST RPC wire transport; cleared after deserialization if desired. */
        private byte[] rpcEarlySecret;

        public NativeGrant(long serverInstanceId, int serverGeneration, long ticketId,
                           long issuedAtEpochSeconds, long expiresAtEpochSeconds,
                           int maxEarlyBytes, int maxStreams, int maxFlows,
                           int allowedProfilesMask, int allowedCarriersMask, int requiredSecurityFlags,
                           String peerId, byte[] ticketBytes, byte[] earlySecret) {
            this.serverInstanceId = serverInstanceId;
            this.serverGeneration = serverGeneration;
            this.ticketId = ticketId;
            this.issuedAtEpochSeconds = issuedAtEpochSeconds;
            this.expiresAtEpochSeconds = expiresAtEpochSeconds;
            this.maxEarlyBytes = maxEarlyBytes;
            this.maxStreams = maxStreams;
            this.maxFlows = maxFlows;
            this.allowedProfilesMask = allowedProfilesMask;
            this.allowedCarriersMask = allowedCarriersMask;
            this.requiredSecurityFlags = requiredSecurityFlags;
            this.peerId = peerId == null ? "" : peerId;
            this.ticketBytes = ticketBytes == null ? EMPTY : Arrays.copyOf(ticketBytes, ticketBytes.length);
            this.earlySecret = earlySecret == null ? EMPTY : Arrays.copyOf(earlySecret, earlySecret.length);
            this.rpcEarlySecret = this.earlySecret.length == 0 ? EMPTY : Arrays.copyOf(this.earlySecret, this.earlySecret.length);
        }

        public byte[] effectiveEarlySecret() {
            if (earlySecret != null && earlySecret.length == EARLY_SECRET_BYTES) {
                return earlySecret;
            }
            return rpcEarlySecret != null ? rpcEarlySecret : EMPTY;
        }

        public boolean isExpired(long nowEpochSeconds) {
            return nowEpochSeconds >= expiresAtEpochSeconds;
        }

        public boolean needsRenewal(long nowEpochSeconds, long renewWindowSeconds) {
            return nowEpochSeconds >= (expiresAtEpochSeconds - Math.max(5L, renewWindowSeconds));
        }

        public boolean allowsProfile(int profileId) {
            return profileId >= 1 && profileId <= 4 && (allowedProfilesMask & (1 << (profileId - 1))) != 0;
        }

        public boolean allowsCarrier(UdpCarrierMode mode) {
            return mode != null && (allowedCarriersMask & (1 << mode.wireId)) != 0;
        }

        public void wipeSecret() {
            if (earlySecret != null) {
                Arrays.fill(earlySecret, (byte) 0);
            }
            if (rpcEarlySecret != null) {
                Arrays.fill(rpcEarlySecret, (byte) 0);
            }
        }

        @Override
        public String toString() {
            return "NativeGrant{instance=" + serverInstanceId + ", gen=" + serverGeneration
                    + ", ticketId=" + ticketId + ", exp=" + expiresAtEpochSeconds
                    + ", maxEarly=" + maxEarlyBytes + ", maxStreams=" + maxStreams + "}";
        }
    }

    /**
     * Issues a server-signed opaque ticket token bound to {@code (serverInstanceId, serverGeneration, peerId, ticketId)}.
     */
    public static byte[] signGrantTicket(byte[] serverSigningKey,
                                         long serverInstanceId,
                                         int serverGeneration,
                                         long ticketId,
                                         long issuedAtEpochSeconds,
                                         long expiresAtEpochSeconds,
                                         int maxEarlyBytes,
                                         int maxStreams,
                                         int maxFlows,
                                         int allowedProfilesMask,
                                         int allowedCarriersMask,
                                         int requiredSecurityFlags,
                                         String peerId,
                                         byte[] earlySecret) {
        if (serverSigningKey == null || serverSigningKey.length < 16) {
            throw new IllegalArgumentException("serverSigningKey must be >= 16 bytes");
        }
        if (earlySecret == null || earlySecret.length != EARLY_SECRET_BYTES) {
            throw new IllegalArgumentException("earlySecret must be 32 bytes");
        }
        byte[] peerBytes = (peerId == null ? "" : peerId).getBytes(StandardCharsets.UTF_8);
        if (peerBytes.length > MAX_PEER_ID_BYTES) {
            throw new IllegalArgumentException("peerId exceeds 64 bytes");
        }
        int bodyLen = 1 + 8 + 4 + 8 + 8 + 8 + 2 + 2 + 2 + 1 + 1 + 1 + 1 + peerBytes.length;
        byte[] out = new byte[bodyLen + AUTH_TAG_BYTES];
        int o = 0;
        out[o++] = (byte) NativeGrant.WIRE_VERSION;
        o = putLong(out, o, serverInstanceId);
        o = putInt(out, o, serverGeneration);
        o = putLong(out, o, ticketId);
        o = putLong(out, o, issuedAtEpochSeconds);
        o = putLong(out, o, expiresAtEpochSeconds);
        o = putShort(out, o, maxEarlyBytes);
        o = putShort(out, o, maxStreams);
        o = putShort(out, o, maxFlows);
        out[o++] = (byte) allowedProfilesMask;
        out[o++] = (byte) allowedCarriersMask;
        out[o++] = (byte) requiredSecurityFlags;
        out[o++] = (byte) peerBytes.length;
        System.arraycopy(peerBytes, 0, out, o, peerBytes.length);
        o += peerBytes.length;

        byte[] tag = hmacTag(serverSigningKey, GRANT_SIGN_DOMAIN, out, 0, o, earlySecret);
        System.arraycopy(tag, 0, out, o, AUTH_TAG_BYTES);
        return out;
    }

    /**
     * Verifies a grant ticket against the current server instance, generation, clock, and signing key.
     * Re-derives/validates the server-side {@code earlySecret} via HMAC-SHA256(serverSigningKey, ticketBody).
     */
    public static byte[] deriveDeterministicEarlySecret(byte[] serverSigningKey,
                                                        long serverInstanceId,
                                                        int serverGeneration,
                                                        long ticketId,
                                                        String peerId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(serverSigningKey, "HmacSHA256"));
            mac.update("rxlib-native-v4-early-secret".getBytes(StandardCharsets.UTF_8));
            byte[] meta = new byte[20];
            putLong(meta, 0, serverInstanceId);
            putInt(meta, 8, serverGeneration);
            putLong(meta, 12, ticketId);
            mac.update(meta);
            mac.update((peerId == null ? "" : peerId).getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(); // 32 bytes
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static NativeGrant verifyGrantTicket(byte[] ticketBytes,
                                                byte[] serverSigningKey,
                                                long expectedInstanceId,
                                                int expectedGeneration,
                                                long nowEpochSeconds) {
        if (ticketBytes == null || serverSigningKey == null || serverSigningKey.length < 16) {
            return null;
        }
        int minBody = 1 + 8 + 4 + 8 + 8 + 8 + 2 + 2 + 2 + 1 + 1 + 1 + 1;
        if (ticketBytes.length < minBody + AUTH_TAG_BYTES) {
            return null;
        }
        int o = 0;
        int ver = ticketBytes[o++] & 0xFF;
        if (ver != NativeGrant.WIRE_VERSION) {
            return null;
        }
        long instanceId = getLong(ticketBytes, o);
        o += 8;
        int gen = getInt(ticketBytes, o);
        o += 4;
        if (instanceId != expectedInstanceId || gen != expectedGeneration) {
            return null;
        }
        long ticketId = getLong(ticketBytes, o);
        o += 8;
        long issuedAt = getLong(ticketBytes, o);
        o += 8;
        long expiresAt = getLong(ticketBytes, o);
        o += 8;
        if (nowEpochSeconds >= expiresAt || expiresAt <= issuedAt) {
            return null;
        }
        int maxEarly = getUnsignedShort(ticketBytes, o);
        o += 2;
        int maxStreams = getUnsignedShort(ticketBytes, o);
        o += 2;
        int maxFlows = getUnsignedShort(ticketBytes, o);
        o += 2;
        int profilesMask = ticketBytes[o++] & 0xFF;
        int carriersMask = ticketBytes[o++] & 0xFF;
        int reqSecFlags = ticketBytes[o++] & 0xFF;
        int peerLen = ticketBytes[o++] & 0xFF;
        if (peerLen > MAX_PEER_ID_BYTES || ticketBytes.length != o + peerLen + AUTH_TAG_BYTES) {
            return null;
        }
        String peerId = new String(ticketBytes, o, peerLen, StandardCharsets.UTF_8);
        int bodyLen = o + peerLen;
        byte[] earlySecret = deriveDeterministicEarlySecret(serverSigningKey, instanceId, gen, ticketId, peerId);
        byte[] expectedTag = hmacTag(serverSigningKey, GRANT_SIGN_DOMAIN, ticketBytes, 0, bodyLen, earlySecret);
        byte[] recvTag = Arrays.copyOfRange(ticketBytes, bodyLen, bodyLen + AUTH_TAG_BYTES);
        if (!MessageDigest.isEqual(expectedTag, recvTag)) {
            return null;
        }
        return new NativeGrant(instanceId, gen, ticketId, issuedAt, expiresAt,
                maxEarly, maxStreams, maxFlows, profilesMask, carriersMask, reqSecFlags,
                peerId, ticketBytes, earlySecret);
    }

    // ---- 2. OpenPayload (used inside SESSION_OPEN early envelope AND hot STREAM_OPEN/DATAGRAM_OPEN) ----

    public static final class OpenRequest {
        public final int targetId; // streamId or flowId (> 0)
        public final long openId;  // unique random idempotent claim ID (!= 0)
        public final int openFlags;
        public final byte[] metadata; // opaque authenticated open metadata (e.g. target host+port)
        public final byte[] earlyData; // optional bounded early payload (empty if none)

        public OpenRequest(int targetId, long openId, int openFlags, byte[] metadata, byte[] earlyData) {
            if (targetId <= 0) {
                throw new IllegalArgumentException("targetId must be > 0: " + targetId);
            }
            if (openId == 0L) {
                throw new IllegalArgumentException("openId must be non-zero");
            }
            byte[] meta = metadata == null ? EMPTY : metadata;
            byte[] early = earlyData == null ? EMPTY : earlyData;
            if (meta.length > MAX_OPEN_METADATA_BYTES) {
                throw new IllegalArgumentException("metadata exceeds " + MAX_OPEN_METADATA_BYTES + " bytes");
            }
            if (early.length > MAX_EARLY_DATA_BYTES) {
                throw new IllegalArgumentException("earlyData exceeds " + MAX_EARLY_DATA_BYTES + " bytes");
            }
            this.targetId = targetId;
            this.openId = openId;
            this.openFlags = early.length > 0 ? (openFlags | OPEN_FLAG_HAS_EARLY_DATA) : (openFlags & ~OPEN_FLAG_HAS_EARLY_DATA);
            this.metadata = Arrays.copyOf(meta, meta.length);
            this.earlyData = Arrays.copyOf(early, early.length);
        }

        public boolean isDatagram() {
            return (openFlags & OPEN_FLAG_DATAGRAM) != 0;
        }

        public boolean allowEarlyForward() {
            return (openFlags & OPEN_FLAG_ALLOW_EARLY_FORWARD) != 0;
        }

        /** Immutable SHA-256 request digest binding (isDatagram, targetId, openFlags, metadata, earlyData). */
        public byte[] computeRequestDigest() {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] hdr = new byte[13];
                putInt(hdr, 0, targetId);
                putLong(hdr, 4, openId);
                hdr[12] = (byte) openFlags;
                md.update(hdr);
                md.update((byte) (metadata.length >>> 8));
                md.update((byte) metadata.length);
                md.update(metadata);
                md.update((byte) (earlyData.length >>> 8));
                md.update((byte) earlyData.length);
                md.update(earlyData);
                return md.digest();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
    }

    public static void writeOpenRequest(ByteBuf out, OpenRequest req) {
        out.writeInt(req.targetId);
        out.writeLong(req.openId);
        out.writeByte(req.openFlags);
        out.writeShort(req.metadata.length);
        out.writeBytes(req.metadata);
        out.writeShort(req.earlyData.length);
        if (req.earlyData.length > 0) {
            out.writeBytes(req.earlyData);
        }
    }

    public static OpenRequest readOpenRequest(ByteBuf in) {
        if (in == null || in.readableBytes() < 4 + 8 + 1 + 2 + 2) {
            return null;
        }
        int targetId = in.readInt();
        long openId = in.readLong();
        int openFlags = in.readUnsignedByte();
        int metaLen = in.readUnsignedShort();
        if (targetId <= 0 || openId == 0L || metaLen > MAX_OPEN_METADATA_BYTES || in.readableBytes() < metaLen + 2) {
            return null;
        }
        byte[] meta = new byte[metaLen];
        if (metaLen > 0) {
            in.readBytes(meta);
        }
        int earlyLen = in.readUnsignedShort();
        if (earlyLen > MAX_EARLY_DATA_BYTES || in.readableBytes() < earlyLen) {
            return null;
        }
        byte[] early = earlyLen == 0 ? EMPTY : new byte[earlyLen];
        if (earlyLen > 0) {
            in.readBytes(early);
        }
        return new OpenRequest(targetId, openId, openFlags, meta, early);
    }

    // ---- 3. OPEN_RESULT ----

    public static final class OpenResult {
        public final int targetId;
        public final long openId;
        public final boolean datagram;
        public final int status;
        public final int earlyStatus;
        public final long committedEarlyOffset;

        public OpenResult(int targetId, long openId, boolean datagram, int status,
                          int earlyStatus, long committedEarlyOffset) {
            this.targetId = targetId;
            this.openId = openId;
            this.datagram = datagram;
            this.status = status;
            this.earlyStatus = earlyStatus;
            this.committedEarlyOffset = Math.max(0L, committedEarlyOffset);
        }
    }

    public static ByteBuf encodeOpenResult(ByteBufAllocator alloc, OpenResult res) {
        ByteBuf out = alloc.ioBuffer(23);
        out.writeInt(res.targetId);
        out.writeLong(res.openId);
        out.writeByte(res.datagram ? 1 : 0);
        out.writeByte(res.status);
        out.writeByte(res.earlyStatus);
        out.writeLong(res.committedEarlyOffset);
        return out;
    }

    public static OpenResult decodeOpenResult(ByteBuf in) {
        if (in == null || in.readableBytes() < 23) {
            return null;
        }
        int targetId = in.readInt();
        long openId = in.readLong();
        boolean datagram = in.readUnsignedByte() != 0;
        int status = in.readUnsignedByte();
        int earlyStatus = in.readUnsignedByte();
        long offset = in.readLong();
        if (targetId <= 0 || openId == 0L || offset < 0L) {
            return null;
        }
        return new OpenResult(targetId, openId, datagram, status, earlyStatus, offset);
    }

    // ---- 4. SESSION_OPEN & SESSION_ACK (Cold 1-RTT + Warm 0-RTT Ticket Unified Wire) ----

    public static final class SessionOpen {
        public final int profileId;
        public final UdpCarrierMode carrierMode;
        public final int sessionFlags;
        public final int compressionLevel;
        public final int udpMtu;
        public final int maxStreams;
        public final int maxFlows;
        public final long sessionId;
        public final int epoch;
        public final byte[] clientNonce;
        public final String peerId;
        public final byte[] ticketBytes;      // non-empty when FLAG_WARM_GRANT is set
        public final OpenRequest initialOpen; // optional initial STREAM_OPEN/DATAGRAM_OPEN

        public SessionOpen(int profileId, UdpCarrierMode carrierMode, int sessionFlags, int compressionLevel,
                           int udpMtu, int maxStreams, int maxFlows, long sessionId, int epoch,
                           byte[] clientNonce, String peerId, byte[] ticketBytes, OpenRequest initialOpen) {
            if (profileId < 1 || profileId > 4) {
                throw new IllegalArgumentException("profileId must be 1..4: " + profileId);
            }
            if (carrierMode == null) {
                throw new NullPointerException("carrierMode");
            }
            if ((sessionFlags & ~VALID_SESSION_FLAGS_MASK) != 0) {
                throw new IllegalArgumentException("Unknown sessionFlags bits: 0x" + Integer.toHexString(sessionFlags));
            }
            if (compressionLevel < 0 || compressionLevel > 9) {
                throw new IllegalArgumentException("compressionLevel must be 0..9");
            }
            if ((sessionFlags & FLAG_COMPRESS) == 0 && compressionLevel != 0) {
                throw new IllegalArgumentException("compressionLevel must be 0 when FLAG_COMPRESS is clear");
            }
            if ((sessionFlags & FLAG_COMPRESS) != 0 && compressionLevel < 1) {
                throw new IllegalArgumentException("compressionLevel must be 1..9 when FLAG_COMPRESS is set");
            }
            if (udpMtu < UdpFirstProtocol.MIN_UDP_MTU || udpMtu > UdpFirstProtocol.MAX_UDP_MTU) {
                throw new IllegalArgumentException("udpMtu out of range: " + udpMtu);
            }
            if (epoch < 1 || maxStreams < 1 || maxFlows < 1) {
                throw new IllegalArgumentException("epoch/maxStreams/maxFlows must be >= 1");
            }
            if (clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES) {
                throw new IllegalArgumentException("clientNonce must be 20 bytes");
            }
            this.profileId = profileId;
            this.carrierMode = carrierMode;
            int flags = sessionFlags;
            if (ticketBytes != null && ticketBytes.length > 0) {
                flags |= FLAG_WARM_GRANT;
            } else {
                flags &= ~FLAG_WARM_GRANT;
            }
            if (initialOpen != null) {
                flags |= FLAG_HAS_INITIAL_OPEN;
            } else {
                flags &= ~FLAG_HAS_INITIAL_OPEN;
            }
            this.sessionFlags = flags;
            this.compressionLevel = compressionLevel;
            this.udpMtu = udpMtu;
            this.maxStreams = Math.min(65535, maxStreams);
            this.maxFlows = Math.min(65535, maxFlows);
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.clientNonce = Arrays.copyOf(clientNonce, CLIENT_NONCE_BYTES);
            this.peerId = peerId == null ? "" : peerId;
            this.ticketBytes = ticketBytes == null ? EMPTY : Arrays.copyOf(ticketBytes, ticketBytes.length);
            this.initialOpen = initialOpen;
        }

        public boolean isWarmGrant() {
            return (sessionFlags & FLAG_WARM_GRANT) != 0 && ticketBytes.length > 0;
        }
    }

    public static final class SessionAck {
        public final int profileId;
        public final UdpCarrierMode carrierMode;
        public final int sessionFlags;
        public final int compressionLevel;
        public final int negotiatedMtu;
        public final int maxStreams;
        public final int maxFlows;
        public final int serverUdpPort;
        public final int serverUdpAliasPort;
        public final long sessionId;
        public final int epoch;
        public final int earlyDecision;
        public final byte[] serverNonce;
        public final OpenResult initialOpenResult; // optional

        public SessionAck(int profileId, UdpCarrierMode carrierMode, int sessionFlags, int compressionLevel,
                          int negotiatedMtu, int maxStreams, int maxFlows,
                          int serverUdpPort, int serverUdpAliasPort,
                          long sessionId, int epoch, int earlyDecision,
                          byte[] serverNonce, OpenResult initialOpenResult) {
            if (profileId < 1 || profileId > 4 || carrierMode == null
                    || (sessionFlags & ~VALID_SESSION_FLAGS_MASK) != 0
                    || compressionLevel < 0 || compressionLevel > 9
                    || negotiatedMtu < UdpFirstProtocol.MIN_UDP_MTU || negotiatedMtu > UdpFirstProtocol.MAX_UDP_MTU
                    || epoch < 1 || serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES) {
                throw new IllegalArgumentException("Invalid SessionAck arguments");
            }
            this.profileId = profileId;
            this.carrierMode = carrierMode;
            this.sessionFlags = sessionFlags;
            this.compressionLevel = compressionLevel;
            this.negotiatedMtu = negotiatedMtu;
            this.maxStreams = Math.max(1, Math.min(65535, maxStreams));
            this.maxFlows = Math.max(1, Math.min(65535, maxFlows));
            this.serverUdpPort = serverUdpPort;
            this.serverUdpAliasPort = serverUdpAliasPort;
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.earlyDecision = earlyDecision;
            this.serverNonce = Arrays.copyOf(serverNonce, SERVER_NONCE_BYTES);
            this.initialOpenResult = initialOpenResult;
        }
    }

    /**
     * Encodes {@link SessionOpen}:
     * <pre>
     * [MAGIC:4][VER:1=4][PKT_SESSION_OPEN:1][totalBodyLen:2]
     * [profileId:1][carrierId:1][sessionFlags:1][compLevel:1][udpMtu:2][maxStreams:2][maxFlows:2]
     * [sessionId:8][epoch:4][clientNonce:20][peerLen:1][peerBytes][ticketLen:2][ticketBytes]
     * [earlyEnvelopeLen:2][earlyEnvelopeBytes]
     * [authTag:16]
     * </pre>
     * For warm 0-RTT with {@code earlySecret != null}, {@code earlyEnvelopeBytes} is AES-128-GCM encrypted
     * using {@link EarlyPacketAuth} bound to the exact header AAD! For cold 1-RTT, {@code earlyEnvelopeBytes}
     * carries only open metadata (ZERO earlyData) authenticated by the outer HMAC tag.
     */
    public static ByteBuf encodeSessionOpen(ByteBufAllocator alloc, SessionOpen open,
                                            byte[] authSecret, byte[] earlySecret) {
        byte[] peerBytes = open.peerId.getBytes(StandardCharsets.UTF_8);
        if (peerBytes.length > MAX_PEER_ID_BYTES) {
            throw new IllegalArgumentException("peerId exceeds 64 bytes");
        }
        // Build unencrypted header prefix (excluding magic/ver/type/totalLen + earlyEnvelope)
        ByteBuf header = alloc.ioBuffer(96 + peerBytes.length + open.ticketBytes.length);
        ByteBuf earlyPlain = null;
        try {
            header.writeByte(open.profileId);
            header.writeByte(open.carrierMode.wireId);
            header.writeByte(open.sessionFlags);
            header.writeByte(open.compressionLevel);
            header.writeShort(open.udpMtu);
            header.writeShort(open.maxStreams);
            header.writeShort(open.maxFlows);
            header.writeLong(open.sessionId);
            header.writeInt(open.epoch);
            header.writeBytes(open.clientNonce);
            header.writeByte(peerBytes.length);
            header.writeBytes(peerBytes);
            header.writeShort(open.ticketBytes.length);
            if (open.ticketBytes.length > 0) {
                header.writeBytes(open.ticketBytes);
            }
            byte[] headerAad = new byte[header.readableBytes()];
            header.getBytes(header.readerIndex(), headerAad);

            byte[] earlyWire = EMPTY;
            if (open.initialOpen != null) {
                if (!open.isWarmGrant() && open.initialOpen.earlyData.length > 0) {
                    throw new IllegalArgumentException("Cold SESSION_OPEN cannot carry earlyData (N3)");
                }
                earlyPlain = alloc.ioBuffer(64 + open.initialOpen.metadata.length + open.initialOpen.earlyData.length);
                writeOpenRequest(earlyPlain, open.initialOpen);
                byte[] plainBytes = new byte[earlyPlain.readableBytes()];
                earlyPlain.getBytes(earlyPlain.readerIndex(), plainBytes);
                if (open.isWarmGrant()) {
                    if (earlySecret == null || earlySecret.length != EARLY_SECRET_BYTES) {
                        throw new IllegalArgumentException("Warm SESSION_OPEN requires 32-byte earlySecret");
                    }
                    earlyWire = EarlyPacketAuth.seal(earlySecret, open.sessionId, open.clientNonce, headerAad, plainBytes);
                } else {
                    earlyWire = plainBytes;
                }
            }

            int bodyLen = headerAad.length + 2 + earlyWire.length;
            if (bodyLen > 65500) {
                throw new IllegalArgumentException("SESSION_OPEN body exceeds 16-bit length: " + bodyLen);
            }
            int framePrefixAndBody = 8 + bodyLen;
            ByteBuf out = alloc.ioBuffer(framePrefixAndBody + AUTH_TAG_BYTES);
            out.writeInt(MAGIC);
            out.writeByte(VERSION);
            out.writeByte(PKT_SESSION_OPEN);
            out.writeShort(bodyLen);
            out.writeBytes(headerAad);
            out.writeShort(earlyWire.length);
            if (earlyWire.length > 0) {
                out.writeBytes(earlyWire);
            }
            byte[] fullRaw = new byte[framePrefixAndBody];
            out.getBytes(out.readerIndex(), fullRaw);
            byte[] tag = hmacTag(authSecret, SESSION_OPEN_DOMAIN, fullRaw, 0, fullRaw.length, null);
            out.writeBytes(tag);
            return out;
        } finally {
            header.release();
            if (earlyPlain != null) {
                earlyPlain.release();
            }
        }
    }

    public static final class DecodedSessionOpen {
        public final SessionOpen open;
        public final NativeGrant verifiedGrant;
        public final boolean earlyDecrypted;
        public final boolean warmGrantRejected;

        DecodedSessionOpen(SessionOpen open, NativeGrant verifiedGrant, boolean earlyDecrypted, boolean warmGrantRejected) {
            this.open = open;
            this.verifiedGrant = verifiedGrant;
            this.earlyDecrypted = earlyDecrypted;
            this.warmGrantRejected = warmGrantRejected;
        }
    }

    public interface GrantVerifier {
        NativeGrant verify(byte[] ticketBytes, String peerId);
    }

    /**
     * Decodes and verifies {@link SessionOpen} (both cold 1-RTT and warm 0-RTT).
     * Never decrypts or trusts earlyData unless {@code grantVerifier} verifies the server-signed ticket!
     */
    public static DecodedSessionOpen decodeAndVerifySessionOpen(ByteBuf packet,
                                                                UdpFirstProtocol.SecretLookup secretLookup,
                                                                GrantVerifier grantVerifier) {
        if (packet == null || secretLookup == null || packet.readableBytes() < 8 + 46 + AUTH_TAG_BYTES) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_SESSION_OPEN) {
            return null;
        }
        int bodyLen = packet.getUnsignedShort(pos + 6);
        int totalLen = 8 + bodyLen + AUTH_TAG_BYTES;
        if (packet.readableBytes() != totalLen) {
            return null;
        }
        int cur = pos + 8;
        int end = pos + 8 + bodyLen;
        if (end - cur < 44) {
            return null;
        }
        int profileId = packet.getUnsignedByte(cur++);
        int carrierId = packet.getUnsignedByte(cur++);
        int sessionFlags = packet.getUnsignedByte(cur++);
        int compLevel = packet.getUnsignedByte(cur++);
        int udpMtu = packet.getUnsignedShort(cur);
        cur += 2;
        int maxStreams = packet.getUnsignedShort(cur);
        cur += 2;
        int maxFlows = packet.getUnsignedShort(cur);
        cur += 2;
        long sessionId = packet.getLong(cur);
        cur += 8;
        int epoch = packet.getInt(cur);
        cur += 4;
        byte[] clientNonce = new byte[CLIENT_NONCE_BYTES];
        packet.getBytes(cur, clientNonce);
        cur += CLIENT_NONCE_BYTES;

        if (profileId < 1 || profileId > 4
                || (sessionFlags & ~VALID_SESSION_FLAGS_MASK) != 0
                || compLevel > 9
                || ((sessionFlags & FLAG_COMPRESS) == 0 && compLevel != 0)
                || ((sessionFlags & FLAG_COMPRESS) != 0 && compLevel < 1)
                || udpMtu < UdpFirstProtocol.MIN_UDP_MTU || udpMtu > UdpFirstProtocol.MAX_UDP_MTU
                || maxStreams < 1 || maxFlows < 1 || epoch < 1) {
            return null;
        }
        UdpCarrierMode carrier;
        try {
            carrier = UdpCarrierMode.fromWireId(carrierId);
        } catch (IllegalArgumentException e) {
            return null;
        }

        if (cur >= end) {
            return null;
        }
        int peerLen = packet.getUnsignedByte(cur++);
        if (peerLen > MAX_PEER_ID_BYTES || cur + peerLen + 2 > end) {
            return null;
        }
        byte[] peerBytes = new byte[peerLen];
        if (peerLen > 0) {
            packet.getBytes(cur, peerBytes);
            cur += peerLen;
        }
        String peerId = new String(peerBytes, StandardCharsets.UTF_8);

        int ticketLen = packet.getUnsignedShort(cur);
        cur += 2;
        if (cur + ticketLen + 2 > end) {
            return null;
        }
        byte[] ticketBytes = ticketLen == 0 ? EMPTY : new byte[ticketLen];
        if (ticketLen > 0) {
            packet.getBytes(cur, ticketBytes);
            cur += ticketLen;
        }
        int headerAadLen = cur - (pos + 8);
        int earlyWireLen = packet.getUnsignedShort(cur);
        cur += 2;
        if (cur + earlyWireLen != end) {
            return null;
        }

        // Verify outer HMAC strictly BEFORE decrypting early envelope or allocating session state!
        byte[] secret = secretLookup.lookupSecret(peerId);
        if (secret == null || secret.length == 0) {
            return null;
        }
        byte[] fullRaw = new byte[8 + bodyLen];
        packet.getBytes(pos, fullRaw);
        byte[] recvTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + 8 + bodyLen, recvTag);
        byte[] expectedTag = hmacTag(secret, SESSION_OPEN_DOMAIN, fullRaw, 0, fullRaw.length, null);
        if (!MessageDigest.isEqual(expectedTag, recvTag)) {
            return null;
        }

        boolean warmFlag = (sessionFlags & FLAG_WARM_GRANT) != 0;
        boolean hasOpenFlag = (sessionFlags & FLAG_HAS_INITIAL_OPEN) != 0;
        NativeGrant verifiedGrant = null;
        boolean warmRejected = false;
        boolean earlyDecrypted = false;
        OpenRequest initialOpen = null;

        if (warmFlag) {
            if (ticketLen > 0 && grantVerifier != null) {
                verifiedGrant = grantVerifier.verify(ticketBytes, peerId);
            }
            if (verifiedGrant == null) {
                warmRejected = true;
            }
        }

        if (hasOpenFlag && earlyWireLen > 0) {
            byte[] earlyWire = new byte[earlyWireLen];
            packet.getBytes(cur, earlyWire);
            if (warmFlag) {
                if (verifiedGrant != null) {
                    byte[] headerAad = Arrays.copyOfRange(fullRaw, 8, 8 + headerAadLen);
                    byte[] plain = EarlyPacketAuth.open(
                            verifiedGrant.effectiveEarlySecret(), sessionId, clientNonce, headerAad, earlyWire);
                    if (plain == null) {
                        warmRejected = true;
                    } else {
                        ByteBuf tmp = packet.alloc().ioBuffer(plain.length);
                        try {
                            tmp.writeBytes(plain);
                            initialOpen = readOpenRequest(tmp);
                            if (initialOpen != null) {
                                earlyDecrypted = true;
                            } else {
                                warmRejected = true;
                            }
                        } finally {
                            tmp.release();
                        }
                    }
                }
            } else {
                // Cold 1-RTT initial OPEN: metadata only (ZERO earlyData permitted)
                ByteBuf tmp = packet.alloc().ioBuffer(earlyWire.length);
                try {
                    tmp.writeBytes(earlyWire);
                    initialOpen = readOpenRequest(tmp);
                    if (initialOpen == null || initialOpen.earlyData.length > 0) {
                        return null;
                    }
                } finally {
                    tmp.release();
                }
            }
        }

        SessionOpen open = new SessionOpen(profileId, carrier, sessionFlags, compLevel, udpMtu,
                maxStreams, maxFlows, sessionId, epoch, clientNonce, peerId, ticketBytes, initialOpen);
        return new DecodedSessionOpen(open, verifiedGrant, earlyDecrypted, warmRejected);
    }

    public static ByteBuf encodeSessionAck(ByteBufAllocator alloc, SessionAck ack,
                                           byte[] clientNonce, byte[] authSecret) {
        if (clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES) {
            throw new IllegalArgumentException("clientNonce must be 20 bytes");
        }
        int bodyLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 2 + 2 + 2 + 2 + 8 + 4 + 1 + SERVER_NONCE_BYTES
                + 1 + (ack.initialOpenResult != null ? 23 : 0);
        ByteBuf out = alloc.ioBuffer(bodyLen + AUTH_TAG_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(PKT_SESSION_ACK);
        out.writeByte(ack.profileId);
        out.writeByte(ack.carrierMode.wireId);
        out.writeByte(ack.sessionFlags);
        out.writeByte(ack.compressionLevel);
        out.writeShort(ack.negotiatedMtu);
        out.writeShort(ack.maxStreams);
        out.writeShort(ack.maxFlows);
        out.writeShort(ack.serverUdpPort);
        out.writeShort(ack.serverUdpAliasPort);
        out.writeLong(ack.sessionId);
        out.writeInt(ack.epoch);
        out.writeByte(ack.earlyDecision);
        out.writeBytes(ack.serverNonce);
        if (ack.initialOpenResult != null) {
            out.writeByte(1);
            ByteBuf resBuf = encodeOpenResult(alloc, ack.initialOpenResult);
            try {
                out.writeBytes(resBuf);
            } finally {
                resBuf.release();
            }
        } else {
            out.writeByte(0);
        }

        byte[] raw = new byte[bodyLen];
        out.getBytes(out.readerIndex(), raw);
        byte[] tag = hmacTag(authSecret, SESSION_ACK_DOMAIN, raw, 0, raw.length, clientNonce);
        out.writeBytes(tag);
        return out;
    }

    public static SessionAck decodeAndVerifySessionAck(ByteBuf packet, byte[] clientNonce, byte[] authSecret) {
        int baseLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 2 + 2 + 2 + 2 + 8 + 4 + 1 + SERVER_NONCE_BYTES + 1;
        if (packet == null || clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES
                || authSecret == null || authSecret.length == 0
                || packet.readableBytes() < baseLen + AUTH_TAG_BYTES) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_SESSION_ACK) {
            return null;
        }
        boolean hasResult = packet.getUnsignedByte(pos + baseLen - 1) != 0;
        int bodyLen = baseLen + (hasResult ? 23 : 0);
        if (packet.readableBytes() != bodyLen + AUTH_TAG_BYTES) {
            return null;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] recvTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, recvTag);
        byte[] expectedTag = hmacTag(authSecret, SESSION_ACK_DOMAIN, raw, 0, raw.length, clientNonce);
        if (!MessageDigest.isEqual(expectedTag, recvTag)) {
            return null;
        }
        int cur = pos + 6;
        int profileId = packet.getUnsignedByte(cur++);
        int carrierId = packet.getUnsignedByte(cur++);
        int sessionFlags = packet.getUnsignedByte(cur++);
        int compLevel = packet.getUnsignedByte(cur++);
        int mtu = packet.getUnsignedShort(cur);
        cur += 2;
        int maxStreams = packet.getUnsignedShort(cur);
        cur += 2;
        int maxFlows = packet.getUnsignedShort(cur);
        cur += 2;
        int udpPort = packet.getUnsignedShort(cur);
        cur += 2;
        int aliasPort = packet.getUnsignedShort(cur);
        cur += 2;
        long sid = packet.getLong(cur);
        cur += 8;
        int epoch = packet.getInt(cur);
        cur += 4;
        int earlyDecision = packet.getUnsignedByte(cur++);
        byte[] serverNonce = new byte[SERVER_NONCE_BYTES];
        packet.getBytes(cur, serverNonce);
        cur += SERVER_NONCE_BYTES + 1;

        if (profileId < 1 || profileId > 4
                || (sessionFlags & ~VALID_SESSION_FLAGS_MASK) != 0
                || compLevel > 9
                || mtu < UdpFirstProtocol.MIN_UDP_MTU || mtu > UdpFirstProtocol.MAX_UDP_MTU
                || epoch < 1 || maxStreams < 1 || maxFlows < 1) {
            return null;
        }
        UdpCarrierMode carrier;
        try {
            carrier = UdpCarrierMode.fromWireId(carrierId);
        } catch (IllegalArgumentException e) {
            return null;
        }
        OpenResult res = null;
        if (hasResult) {
            ByteBuf slice = packet.slice(cur, 23);
            res = decodeOpenResult(slice);
            if (res == null) {
                return null;
            }
        }
        return new SessionAck(profileId, carrier, sessionFlags, compLevel, mtu, maxStreams, maxFlows,
                udpPort, aliasPort, sid, epoch, earlyDecision, serverNonce, res);
    }

    // ---- 5. Native v4 TCP_BIND / TCP_BIND_ACK (Session-level, challenge + serverNonce bound) ----

    public static final int TCP_BIND_FIXED_BEFORE_PEER = 4 + 1 + 1 + 8 + 4 + CLIENT_NONCE_BYTES + BIND_CHALLENGE_BYTES;

    public static ByteBuf encodeTcpBind(ByteBufAllocator alloc, UdpFirstProtocol.TcpBind bind,
                                        byte[] serverNonce, byte[] authSecret) {
        if (serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES) {
            throw new IllegalArgumentException("serverNonce must be 16 bytes");
        }
        byte[] peerBytes = bind.peerId.getBytes(StandardCharsets.UTF_8);
        if (peerBytes.length > MAX_PEER_ID_BYTES) {
            throw new IllegalArgumentException("peerId exceeds 64 bytes");
        }
        int bodyLen = TCP_BIND_FIXED_BEFORE_PEER + 1 + peerBytes.length;
        ByteBuf out = alloc.ioBuffer(bodyLen + AUTH_TAG_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(PKT_TCP_BIND);
        out.writeLong(bind.sessionId);
        out.writeInt(bind.epoch);
        out.writeBytes(bind.clientNonce);
        out.writeBytes(bind.bindChallenge);
        out.writeByte(peerBytes.length);
        out.writeBytes(peerBytes);
        byte[] raw = new byte[bodyLen];
        out.getBytes(out.readerIndex(), raw);
        out.writeBytes(hmacTag(authSecret, TCP_BIND_DOMAIN, raw, 0, raw.length, serverNonce));
        return out;
    }

    public static UdpFirstProtocol.TcpBind decodeTcpBindUnverified(ByteBuf packet) {
        if (packet == null || packet.readableBytes() < TCP_BIND_FIXED_BEFORE_PEER + 1 + AUTH_TAG_BYTES) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_TCP_BIND) {
            return null;
        }
        long sid = packet.getLong(pos + 6);
        int epoch = packet.getInt(pos + 14);
        if (epoch < 1) {
            return null;
        }
        int peerLenOffset = pos + TCP_BIND_FIXED_BEFORE_PEER;
        int peerLen = packet.getUnsignedByte(peerLenOffset);
        if (peerLen > MAX_PEER_ID_BYTES || packet.readableBytes() != TCP_BIND_FIXED_BEFORE_PEER + 1 + peerLen + AUTH_TAG_BYTES) {
            return null;
        }
        byte[] clientNonce = new byte[CLIENT_NONCE_BYTES];
        packet.getBytes(pos + 18, clientNonce);
        byte[] bindChallenge = new byte[BIND_CHALLENGE_BYTES];
        packet.getBytes(pos + 18 + CLIENT_NONCE_BYTES, bindChallenge);
        byte[] peerBytes = new byte[peerLen];
        if (peerLen > 0) {
            packet.getBytes(peerLenOffset + 1, peerBytes);
        }
        return new UdpFirstProtocol.TcpBind(sid, epoch, clientNonce, bindChallenge, new String(peerBytes, StandardCharsets.UTF_8));
    }

    public static boolean verifyTcpBind(ByteBuf packet, byte[] serverNonce, byte[] authSecret) {
        if (packet == null || serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES
                || authSecret == null || authSecret.length == 0) {
            return false;
        }
        int pos = packet.readerIndex();
        int readable = packet.readableBytes();
        if (readable < TCP_BIND_FIXED_BEFORE_PEER + 1 + AUTH_TAG_BYTES) {
            return false;
        }
        int peerLen = packet.getUnsignedByte(pos + TCP_BIND_FIXED_BEFORE_PEER);
        int bodyLen = TCP_BIND_FIXED_BEFORE_PEER + 1 + peerLen;
        if (readable != bodyLen + AUTH_TAG_BYTES) {
            return false;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] recvTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, recvTag);
        return MessageDigest.isEqual(hmacTag(authSecret, TCP_BIND_DOMAIN, raw, 0, raw.length, serverNonce), recvTag);
    }

    public static ByteBuf encodeTcpBindAck(ByteBufAllocator alloc, UdpFirstProtocol.TcpBindAck ack,
                                           byte[] clientNonce, byte[] serverNonce, byte[] authSecret) {
        int bodyLen = 4 + 1 + 1 + 8 + 4 + BIND_CHALLENGE_BYTES;
        ByteBuf out = alloc.ioBuffer(bodyLen + AUTH_TAG_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(PKT_TCP_BIND_ACK);
        out.writeLong(ack.sessionId);
        out.writeInt(ack.epoch);
        out.writeBytes(ack.bindChallenge);
        byte[] raw = new byte[bodyLen];
        out.getBytes(out.readerIndex(), raw);
        byte[] combined = new byte[clientNonce.length + serverNonce.length];
        System.arraycopy(clientNonce, 0, combined, 0, clientNonce.length);
        System.arraycopy(serverNonce, 0, combined, clientNonce.length, serverNonce.length);
        out.writeBytes(hmacTag(authSecret, TCP_BIND_ACK_DOMAIN, raw, 0, raw.length, combined));
        return out;
    }

    public static UdpFirstProtocol.TcpBindAck decodeAndVerifyTcpBindAck(ByteBuf packet, byte[] clientNonce,
                                                                        byte[] serverNonce, byte[] authSecret) {
        int bodyLen = 4 + 1 + 1 + 8 + 4 + BIND_CHALLENGE_BYTES;
        if (packet == null || clientNonce == null || serverNonce == null || authSecret == null
                || packet.readableBytes() != bodyLen + AUTH_TAG_BYTES) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_TCP_BIND_ACK) {
            return null;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] recvTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, recvTag);
        byte[] combined = new byte[clientNonce.length + serverNonce.length];
        System.arraycopy(clientNonce, 0, combined, 0, clientNonce.length);
        System.arraycopy(serverNonce, 0, combined, clientNonce.length, serverNonce.length);
        if (!MessageDigest.isEqual(hmacTag(authSecret, TCP_BIND_ACK_DOMAIN, raw, 0, raw.length, combined), recvTag)) {
            return null;
        }
        long sid = packet.getLong(pos + 6);
        int epoch = packet.getInt(pos + 14);
        if (epoch < 1) {
            return null;
        }
        byte[] ch = new byte[BIND_CHALLENGE_BYTES];
        packet.getBytes(pos + 18, ch);
        return new UdpFirstProtocol.TcpBindAck(sid, epoch, ch);
    }

    // ---- 6. Domain-Separated EarlyPacketAuth (0-RTT early envelope only; NEVER shares SessionPacketAuth key/nonce!) ----

    public static final class EarlyPacketAuth {
        private EarlyPacketAuth() {
        }

        public static byte[] seal(byte[] earlySecret, long sessionId, byte[] clientNonce,
                                  byte[] headerAad, byte[] plaintext) {
            try {
                byte[] km = deriveEarlyKeyAndNonce(earlySecret, sessionId, clientNonce);
                SecretKeySpec key = new SecretKeySpec(km, 0, 16, "AES");
                byte[] nonce = Arrays.copyOfRange(km, 16, 28);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                if (headerAad != null && headerAad.length > 0) {
                    cipher.updateAAD(headerAad);
                }
                return cipher.doFinal(plaintext == null ? EMPTY : plaintext);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("EarlyPacketAuth seal failed", e);
            }
        }

        public static byte[] open(byte[] earlySecret, long sessionId, byte[] clientNonce,
                                  byte[] headerAad, byte[] ciphertextAndTag) {
            if (earlySecret == null || earlySecret.length != EARLY_SECRET_BYTES
                    || ciphertextAndTag == null || ciphertextAndTag.length < AUTH_TAG_BYTES) {
                return null;
            }
            try {
                byte[] km = deriveEarlyKeyAndNonce(earlySecret, sessionId, clientNonce);
                SecretKeySpec key = new SecretKeySpec(km, 0, 16, "AES");
                byte[] nonce = Arrays.copyOfRange(km, 16, 28);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                if (headerAad != null && headerAad.length > 0) {
                    cipher.updateAAD(headerAad);
                }
                return cipher.doFinal(ciphertextAndTag);
            } catch (GeneralSecurityException e) {
                return null;
            }
        }

        private static byte[] deriveEarlyKeyAndNonce(byte[] earlySecret, long sessionId, byte[] clientNonce)
                throws GeneralSecurityException {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(earlySecret, "HmacSHA256"));
            mac.update(EARLY_KEY_DOMAIN);
            byte[] sid = new byte[8];
            putLong(sid, 0, sessionId);
            mac.update(sid);
            mac.update(clientNonce);
            return mac.doFinal(); // 32 bytes: [0..15] AES-128 key, [16..27] 12B GCM nonce
        }
    }

    // ---- 7. SessionPacketAuth (v4 session-level AEAD/HMAC + 1024-bit per-epoch replay window + wrap guard) ----

    public static final class SessionPacketAuth {
        public static final long MAX_SAFE_TX_SEQ = Long.MAX_VALUE - 1024L;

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
        private UdpSequenceWindow rxUdpReplay = new UdpSequenceWindow(REPLAY_WINDOW_BITS);
        private int rxTcpEpoch = 1;
        private UdpSequenceWindow rxTcpReplay = new UdpSequenceWindow(REPLAY_WINDOW_BITS);

        private final byte[] nonceScratch = new byte[12];
        private final byte[] aadScratch = new byte[ENVELOPE_HEADER_BYTES];
        // T09 zero-alloc event-loop-confined crypto scratch buffers (eliminates ~4 heap byte[] allocs/packet!)
        private byte[] txPlainScratch = new byte[2048];
        private byte[] txCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
        private byte[] rxCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
        private byte[] rxPlainScratch = new byte[2048];
        private final byte[] rxTagScratch = new byte[AUTH_TAG_BYTES];
        private byte[] macDigestScratch = new byte[32];

        private static byte[] ensureCap(byte[] buf, int needed) {
            if (buf.length >= needed) {
                return buf;
            }
            int next = buf.length;
            while (next < needed) {
                next = Math.max(needed, next << 1);
            }
            return new byte[next];
        }

        private SessionPacketAuth(long sessionId, boolean aead, byte[] txKeyBytes, int txSalt,
                                  byte[] rxKeyBytes, int rxSalt) {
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
                throw new IllegalStateException("SessionPacketAuth crypto init failed", e);
            }
        }

        public static SessionPacketAuth derive(byte[] secret, long sessionId, int profileId,
                                               UdpCarrierMode carrierMode, boolean aead, boolean serverRole,
                                               byte[] clientNonce, byte[] serverNonce) {
            if (secret == null || secret.length == 0) {
                throw new IllegalArgumentException("secret required");
            }
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                byte[] c2s = deriveBlock(mac, (byte) 1, sessionId, profileId, carrierMode.wireId, aead, clientNonce, serverNonce);
                byte[] s2c = deriveBlock(mac, (byte) 2, sessionId, profileId, carrierMode.wireId, aead, clientNonce, serverNonce);
                byte[] txFull = serverRole ? s2c : c2s;
                byte[] rxFull = serverRole ? c2s : s2c;
                int keyLen = aead ? 16 : 32;
                byte[] txK = Arrays.copyOf(txFull, keyLen);
                byte[] rxK = Arrays.copyOf(rxFull, keyLen);
                int txSalt = getInt(txFull, 16);
                int rxSalt = getInt(rxFull, 16);
                return new SessionPacketAuth(sessionId, aead, txK, txSalt, rxK, rxSalt);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Key derivation failed", e);
            }
        }

        private static byte[] deriveBlock(Mac mac, byte dir, long sessionId, int profileId, int carrierId,
                                          boolean aead, byte[] clientNonce, byte[] serverNonce) {
            mac.reset();
            mac.update(SESSION_KEY_DOMAIN);
            mac.update(dir);
            mac.update((byte) VERSION);
            mac.update((byte) profileId);
            mac.update((byte) carrierId);
            mac.update((byte) (aead ? 1 : 0));
            byte[] sid = new byte[8];
            putLong(sid, 0, sessionId);
            mac.update(sid);
            mac.update(clientNonce);
            mac.update(serverNonce);
            return mac.doFinal();
        }

        public boolean isAead() {
            return aead;
        }

        public long sessionId() {
            return sessionId;
        }

        public long txSeq() {
            return txSeq;
        }

        public void setTxSeqForTest(long seq) {
            this.txSeq = seq;
        }

        public void advanceTxEpoch(int newEpoch) {
            if (newEpoch > txEpoch) {
                txEpoch = newEpoch;
                txSeq = 0L;
            }
        }

        public void advanceRxEpoch(int newEpoch) {
            if (newEpoch > rxUdpEpoch) {
                rxUdpEpoch = newEpoch;
                rxUdpReplay = new UdpSequenceWindow(REPLAY_WINDOW_BITS);
            }
            if (newEpoch > rxTcpEpoch) {
                rxTcpEpoch = newEpoch;
                rxTcpReplay = new UdpSequenceWindow(REPLAY_WINDOW_BITS);
            }
        }

        public ByteBuf seal(ByteBufAllocator alloc, int pktType, int epoch, ByteBuf payload) {
            return sealInternal(alloc, pktType, epoch, false, 0, payload);
        }

        /**
         * P05a: Seals a 4-byte tagged payload ({@code [tag:4B][payload]}) directly into scratch without
         * allocating or copying an intermediate tagged {@link ByteBuf}. Wire-identical to {@link #seal}.
         */
        public ByteBuf sealTagged(ByteBufAllocator alloc, int pktType, int epoch, int tag, ByteBuf payload) {
            return sealInternal(alloc, pktType, epoch, true, tag, payload);
        }

        private ByteBuf sealInternal(ByteBufAllocator alloc, int pktType, int epoch,
                                     boolean hasTag, int tag, ByteBuf payload) {
            if (epoch < 1) {
                throw new IllegalArgumentException("epoch must be >= 1");
            }
            if (epoch > txEpoch) {
                txEpoch = epoch;
                txSeq = 0L;
            }
            if (txSeq >= MAX_SAFE_TX_SEQ) {
                throw new IllegalStateException("Native v4 SessionPacketAuth txSeq exhausted (fail-closed)");
            }
            long seq = ++txSeq;
            int bodyLen = payload == null ? 0 : payload.readableBytes();
            int payloadLen = (hasTag ? 4 : 0) + bodyLen;
            int verFlags = ((VERSION & 0x0F) << 4) | (aead ? FLAG_AEAD : 0);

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
                    putInt(txPlainScratch, 0, tag);
                    off = 4;
                }
                if (bodyLen > 0) {
                    payload.getBytes(payload.readerIndex(), txPlainScratch, off, bodyLen);
                }
            }

            if (aead) {
                fillNonce(nonceScratch, epoch ^ txSalt, seq);
                txCipherScratch = ensureCap(txCipherScratch, payloadLen + AUTH_TAG_BYTES);
                try {
                    txCipher.init(Cipher.ENCRYPT_MODE, txKey, new GCMParameterSpec(128, nonceScratch));
                    txCipher.updateAAD(aadScratch);
                    int written = txCipher.doFinal(txPlainScratch, 0, payloadLen, txCipherScratch, 0);
                    out.writeBytes(txCipherScratch, 0, written);
                } catch (GeneralSecurityException e) {
                    out.release();
                    throw new IllegalStateException("AEAD seal failed", e);
                }
            } else {
                if (payloadLen > 0) {
                    out.writeBytes(txPlainScratch, 0, payloadLen);
                }
                txMac.reset();
                txMac.update(aadScratch);
                if (payloadLen > 0) {
                    txMac.update(txPlainScratch, 0, payloadLen);
                }
                try {
                    txMac.doFinal(macDigestScratch, 0);
                } catch (GeneralSecurityException e) {
                    out.release();
                    throw new IllegalStateException("HMAC seal failed", e);
                }
                out.writeBytes(macDigestScratch, 0, AUTH_TAG_BYTES);
            }
            return out;
        }

        public boolean open(ByteBufAllocator alloc, ByteBuf wire, boolean fromTcp,
                            UdpFirstProtocol.PacketAuth.DecodedPacket out) {
            if (wire == null || wire.readableBytes() < ENVELOPE_OVERHEAD_BYTES) {
                return false;
            }
            int pos = wire.readerIndex();
            int verFlags = wire.getUnsignedByte(pos);
            int ver = (verFlags >>> 4) & 0x0F;
            boolean pktAead = (verFlags & FLAG_AEAD) != 0;
            if (ver != VERSION || pktAead != aead) {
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

            int trackedEpoch = fromTcp ? rxTcpEpoch : rxUdpEpoch;
            if (epoch < trackedEpoch) {
                return false;
            }
            UdpSequenceWindow win = fromTcp ? rxTcpReplay : rxUdpReplay;
            if (epoch == trackedEpoch && win.isDuplicate(seq)) {
                return false;
            }

            wire.getBytes(pos, aadScratch, 0, ENVELOPE_HEADER_BYTES);
            int bodyAndTagLen = wire.readableBytes() - ENVELOPE_HEADER_BYTES;
            int payloadLen = bodyAndTagLen - AUTH_TAG_BYTES;
            int actualPlainLen;

            if (aead) {
                fillNonce(nonceScratch, epoch ^ rxSalt, seq);
                rxCipherScratch = ensureCap(rxCipherScratch, bodyAndTagLen);
                rxPlainScratch = ensureCap(rxPlainScratch, Math.max(1, payloadLen));
                wire.getBytes(pos + ENVELOPE_HEADER_BYTES, rxCipherScratch, 0, bodyAndTagLen);
                try {
                    rxCipher.init(Cipher.DECRYPT_MODE, rxKey, new GCMParameterSpec(128, nonceScratch));
                    rxCipher.updateAAD(aadScratch);
                    actualPlainLen = rxCipher.doFinal(rxCipherScratch, 0, bodyAndTagLen, rxPlainScratch, 0);
                } catch (GeneralSecurityException e) {
                    return false;
                }
            } else {
                if (payloadLen > 0) {
                    rxPlainScratch = ensureCap(rxPlainScratch, payloadLen);
                    wire.getBytes(pos + ENVELOPE_HEADER_BYTES, rxPlainScratch, 0, payloadLen);
                }
                wire.getBytes(pos + ENVELOPE_HEADER_BYTES + payloadLen, rxTagScratch, 0, AUTH_TAG_BYTES);
                rxMac.reset();
                rxMac.update(aadScratch);
                if (payloadLen > 0) {
                    rxMac.update(rxPlainScratch, 0, payloadLen);
                }
                try {
                    rxMac.doFinal(macDigestScratch, 0);
                } catch (GeneralSecurityException e) {
                    return false;
                }
                int diff = 0;
                for (int i = 0; i < AUTH_TAG_BYTES; i++) {
                    diff |= (macDigestScratch[i] ^ rxTagScratch[i]);
                }
                if (diff != 0) {
                    return false;
                }
                actualPlainLen = payloadLen;
            }

            if (epoch > trackedEpoch) {
                UdpSequenceWindow fresh = new UdpSequenceWindow(REPLAY_WINDOW_BITS);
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

            ByteBuf payloadBuf = alloc.ioBuffer(actualPlainLen, Math.max(1, actualPlainLen));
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
    }

    // ---- 8. 3x Anti-Amplification Window (N4) ----

    public static final class AntiAmplificationWindow {
        public static final int DEFAULT_FACTOR = 3;
        private final int factor;
        private long rxBytes;
        private long txBytes;
        private long reservedTxBytes;
        private boolean addressValidated;

        public AntiAmplificationWindow() {
            this(DEFAULT_FACTOR);
        }

        public AntiAmplificationWindow(int factor) {
            this.factor = Math.max(1, factor);
        }

        public synchronized void recordReceived(int bytes) {
            if (bytes > 0) {
                rxBytes += bytes;
            }
        }

        public synchronized void markAddressValidated() {
            this.addressValidated = true;
            this.reservedTxBytes = 0L;
        }

        public synchronized boolean isAddressValidated() {
            return addressValidated;
        }

        public synchronized boolean canConsumeSend(int bytes) {
            if (bytes <= 0 || addressValidated) {
                return true;
            }
            return txBytes + reservedTxBytes + bytes <= rxBytes * factor;
        }

        /**
         * P01b: Atomically reserves anti-amplification budget before KCP advances segment state
         * (handles buffered KCP output before wire emission). Must be paired with {@link #releaseUnspentReservations()}.
         */
        public synchronized boolean tryReserveSend(int bytes) {
            if (bytes <= 0 || addressValidated) {
                return true;
            }
            if (txBytes + reservedTxBytes + bytes > rxBytes * factor) {
                return false;
            }
            reservedTxBytes += bytes;
            return true;
        }

        public synchronized void releaseUnspentReservations() {
            this.reservedTxBytes = 0L;
        }

        public synchronized boolean tryConsumeSend(int bytes) {
            if (bytes <= 0 || addressValidated) {
                return true;
            }
            long fromReserved = Math.min(reservedTxBytes, bytes);
            long extra = bytes - fromReserved;
            if (txBytes + reservedTxBytes + extra > rxBytes * factor) {
                return false;
            }
            reservedTxBytes -= fromReserved;
            txBytes += bytes;
            return true;
        }

        public synchronized long remainingSendBytes() {
            if (addressValidated) {
                return Long.MAX_VALUE;
            }
            return Math.max(0L, rxBytes * factor - txBytes - reservedTxBytes);
        }
    }

    // ---- Helpers ----

    private static byte[] hmacTag(byte[] secret, byte[] domain, byte[] data, int off, int len, byte[] extra) {
        return UdpFirstProtocol.deriveHandshakeTag(secret, domain, data, off, len, extra);
    }

    private static void fillNonce(byte[] nonce, int saltWord, long seq) {
        putInt(nonce, 0, saltWord);
        putLong(nonce, 4, seq);
    }

    private static int putShort(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 8);
        b[o + 1] = (byte) v;
        return o + 2;
    }

    private static int putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24);
        b[o + 1] = (byte) (v >>> 16);
        b[o + 2] = (byte) (v >>> 8);
        b[o + 3] = (byte) v;
        return o + 4;
    }

    private static int putLong(byte[] b, int o, long v) {
        for (int i = 56; i >= 0; i -= 8) {
            b[o++] = (byte) (v >>> i);
        }
        return o;
    }

    private static int getUnsignedShort(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int getInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long getLong(byte[] b, int o) {
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[o + i] & 0xFFL);
        }
        return v;
    }
}
