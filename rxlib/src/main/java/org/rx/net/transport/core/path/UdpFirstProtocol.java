package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.udp.UdpSequenceWindow;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Wire v3 UDP-first authenticated envelope, handshake, probe, switch, and NAT-rebind codec (§2, §5, §8).
 *
 * <p>Key properties:
 * <ul>
 *   <li>Explicit incompatible wire version {@link #VERSION} (= 3), never silently downgrading to legacy v2 TCP repair.</li>
 *   <li>Full 8-bit {@code profileId} supporting all 5 independent profiles (never 2-bit).</li>
 *   <li>Per-direction HMAC-SHA256 or single-layer AES-128-GCM with 12-byte nonce {@code [epoch ^ dirSalt : 4B][seq : 8B]},
 *       preventing nonce/epoch reuse across directions and epochs.</li>
 *   <li>Per-epoch 512-bit sliding anti-replay window ({@link UdpSequenceWindow}) checked prior to FEC/stream decode.</li>
 * </ul>
 * </p>
 */
public final class UdpFirstProtocol {
    public static final int MAGIC = 0x52585533; // "RXU3"
    public static final int VERSION = 3;

    public static final int FLAG_AEAD = 1;
    public static final int FLAG_COMPRESS = 1 << 1;
    public static final int FLAG_DATAGRAM_ONLY = 1 << 2;
    public static final int VALID_SECURITY_FLAGS_MASK = FLAG_AEAD | FLAG_COMPRESS | FLAG_DATAGRAM_ONLY;

    public static final int MIN_UDP_MTU = 256;
    public static final int MAX_UDP_MTU = 65507;

    public static final int PKT_HELLO = 1;
    public static final int PKT_HELLO_ACK = 2;
    public static final int PKT_KCP_DATA = 3;
    public static final int PKT_KCP_CTRL = 4;
    public static final int PKT_NATIVE_UDP = 5;
    public static final int PKT_FEC_CTRL = 6;
    public static final int PKT_PROBE = 7;
    public static final int PKT_PROBE_ACK = 8;
    public static final int PKT_SWITCH_PREPARE = 9;
    public static final int PKT_SWITCH_READY = 10;
    public static final int PKT_SWITCH_COMMIT = 11;
    public static final int PKT_SWITCH_COMMIT_ACK = 12;
    public static final int PKT_TCP_STREAM = 13;
    public static final int PKT_TCP_DATAGRAM = 14;
    public static final int PKT_NAT_REBIND_CHALLENGE = 15;
    public static final int PKT_NAT_REBIND_ACK = 16;
    public static final int PKT_HEALTH_ADVISORY = 17;
    public static final int PKT_TCP_BIND = 18;
    public static final int PKT_TCP_BIND_ACK = 19;
    public static final int PKT_SESSION_CLOSE = 20;

    public static final int HEALTH_ADVISORY_PEER_RX_DEAD = 1;

    public static final int PATH_UDP = 1;
    public static final int PATH_TCP = 2;

    /**
     * Envelope header (22B): [verFlags:1B][pktType:1B][sessionId:8B][epoch:4B][seq:8B]
     * Trailing auth/GCM tag: 16B -> total overhead 38B.
     */
    public static final int ENVELOPE_HEADER_BYTES = 22;
    public static final int AUTH_TAG_BYTES = 16;
    public static final int ENVELOPE_OVERHEAD_BYTES = ENVELOPE_HEADER_BYTES + AUTH_TAG_BYTES;

    public static final int CLIENT_NONCE_BYTES = 20;
    public static final int SERVER_NONCE_BYTES = 16;
    public static final int BIND_CHALLENGE_BYTES = 16;
    public static final int MAX_PEER_ID_BYTES = 64;

    private static final byte[] HELLO_DOMAIN = "rxlib-udp-first-hello-v3".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HELLO_ACK_DOMAIN = "rxlib-udp-first-hello-ack-v3".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TCP_BIND_DOMAIN = "rxlib-udp-first-tcp-bind-v3".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TCP_BIND_ACK_DOMAIN = "rxlib-udp-first-tcp-bind-ack-v3".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SESSION_KEY_DOMAIN = "rxlib-udp-first-session-v3".getBytes(StandardCharsets.UTF_8);

    private UdpFirstProtocol() {
    }

    public static byte[] deriveHandshakeTag(byte[] secret, byte[] domain, byte[] data, int offset, int len, byte[] extra) {
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException("Authentication secret is required (fail-closed)");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(domain);
            mac.update(data, offset, len);
            if (extra != null && extra.length > 0) {
                mac.update(extra);
            }
            return Arrays.copyOf(mac.doFinal(), AUTH_TAG_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static final class Hello {
        public final int profileId;
        public final UdpCarrierMode carrierMode;
        public final int securityFlags;
        public final int compressionLevel;
        public final int udpMtu;
        public final long sessionId;
        public final int epoch;
        public final byte[] clientNonce;
        public final String peerId;

        public Hello(int profileId, UdpCarrierMode carrierMode, int securityFlags, int compressionLevel,
                     int udpMtu, long sessionId, int epoch, byte[] clientNonce, String peerId) {
            if (profileId < 1 || profileId > 4) {
                throw new IllegalArgumentException("Enhanced UDP-first requires profileId in 1..4, got: " + profileId);
            }
            if (carrierMode == null) {
                throw new NullPointerException("carrierMode");
            }
            if ((securityFlags & ~VALID_SECURITY_FLAGS_MASK) != 0) {
                throw new IllegalArgumentException("Unknown securityFlags bits: 0x" + Integer.toHexString(securityFlags));
            }
            if (compressionLevel < 0 || compressionLevel > 9) {
                throw new IllegalArgumentException("compressionLevel must be 0..9, got: " + compressionLevel);
            }
            if ((securityFlags & FLAG_COMPRESS) != 0 && compressionLevel < 1) {
                throw new IllegalArgumentException("compressionLevel must be 1..9 when FLAG_COMPRESS is set");
            }
            if (udpMtu != 0 && (udpMtu < MIN_UDP_MTU || udpMtu > MAX_UDP_MTU)) {
                throw new IllegalArgumentException("udpMtu out of range: " + udpMtu);
            }
            if (epoch < 1) {
                throw new IllegalArgumentException("epoch must be >= 1, got: " + epoch);
            }
            if (clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES) {
                throw new IllegalArgumentException("clientNonce must be 20 bytes");
            }
            this.profileId = profileId;
            this.carrierMode = carrierMode;
            this.securityFlags = securityFlags;
            this.compressionLevel = compressionLevel;
            this.udpMtu = udpMtu;
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.clientNonce = Arrays.copyOf(clientNonce, CLIENT_NONCE_BYTES);
            this.peerId = peerId == null ? "" : peerId;
        }
    }

    public static final class HelloAck {
        public final int profileId;
        public final UdpCarrierMode carrierMode;
        public final int securityFlags;
        public final int compressionLevel;
        public final int negotiatedMtu;
        public final int serverUdpPort;
        public final int serverUdpAliasPort;
        public final long sessionId;
        public final int epoch;
        public final byte[] serverNonce;

        public HelloAck(int profileId, UdpCarrierMode carrierMode, int securityFlags, int compressionLevel,
                        int negotiatedMtu, int serverUdpPort, int serverUdpAliasPort,
                        long sessionId, int epoch, byte[] serverNonce) {
            if (profileId < 1 || profileId > 4) {
                throw new IllegalArgumentException("Invalid negotiated profileId: " + profileId);
            }
            if (carrierMode == null) {
                throw new NullPointerException("carrierMode");
            }
            if ((securityFlags & ~VALID_SECURITY_FLAGS_MASK) != 0) {
                throw new IllegalArgumentException("Unknown securityFlags bits: 0x" + Integer.toHexString(securityFlags));
            }
            if (compressionLevel < 0 || compressionLevel > 9) {
                throw new IllegalArgumentException("Invalid compressionLevel: " + compressionLevel);
            }
            if (negotiatedMtu < MIN_UDP_MTU || negotiatedMtu > MAX_UDP_MTU) {
                throw new IllegalArgumentException("Invalid negotiatedMtu: " + negotiatedMtu);
            }
            if (epoch < 1) {
                throw new IllegalArgumentException("Invalid epoch: " + epoch);
            }
            if (serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES) {
                throw new IllegalArgumentException("serverNonce must be 16 bytes");
            }
            this.profileId = profileId;
            this.carrierMode = carrierMode;
            this.securityFlags = securityFlags;
            this.compressionLevel = compressionLevel;
            this.negotiatedMtu = negotiatedMtu;
            this.serverUdpPort = serverUdpPort;
            this.serverUdpAliasPort = serverUdpAliasPort;
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.serverNonce = Arrays.copyOf(serverNonce, SERVER_NONCE_BYTES);
        }
    }

    public static ByteBuf encodeHello(ByteBufAllocator alloc, Hello hello, byte[] authSecret) {
        byte[] peerBytes = hello.peerId.getBytes(StandardCharsets.UTF_8);
        if (peerBytes.length > MAX_PEER_ID_BYTES) {
            throw new IllegalArgumentException("peerId exceeds 64 bytes");
        }
        int bodyLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 8 + 4 + CLIENT_NONCE_BYTES + 1 + peerBytes.length;
        ByteBuf out = alloc.ioBuffer(bodyLen + AUTH_TAG_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(PKT_HELLO);
        out.writeByte(hello.profileId);
        out.writeByte(hello.carrierMode.wireId);
        out.writeByte(hello.securityFlags);
        out.writeByte(hello.compressionLevel);
        out.writeShort(hello.udpMtu);
        out.writeLong(hello.sessionId);
        out.writeInt(hello.epoch);
        out.writeBytes(hello.clientNonce);
        out.writeByte(peerBytes.length);
        out.writeBytes(peerBytes);

        byte[] raw = new byte[bodyLen];
        out.getBytes(out.readerIndex(), raw);
        byte[] tag = deriveHandshakeTag(authSecret, HELLO_DOMAIN, raw, 0, raw.length, null);
        out.writeBytes(tag);
        return out;
    }

    public interface SecretLookup {
        byte[] lookupSecret(String peerId);
    }

    public static Hello decodeAndVerifyHello(ByteBuf packet, SecretLookup secretLookup) {
        if (packet == null || secretLookup == null) {
            return null;
        }
        int readable = packet.readableBytes();
        int minLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 8 + 4 + CLIENT_NONCE_BYTES + 1 + AUTH_TAG_BYTES;
        if (readable < minLen) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_HELLO) {
            return null;
        }
        int profileId = packet.getUnsignedByte(pos + 6);
        if (profileId < 1 || profileId > 4) {
            return null;
        }
        int carrierWire = packet.getUnsignedByte(pos + 7);
        UdpCarrierMode carrier;
        try {
            carrier = UdpCarrierMode.fromWireId(carrierWire);
        } catch (IllegalArgumentException e) {
            return null;
        }
        int securityFlags = packet.getUnsignedByte(pos + 8);
        int compLevel = packet.getUnsignedByte(pos + 9);
        int udpMtu = packet.getUnsignedShort(pos + 10);
        if ((securityFlags & ~VALID_SECURITY_FLAGS_MASK) != 0
                || compLevel > 9
                || ((securityFlags & FLAG_COMPRESS) != 0 && compLevel < 1)
                || (udpMtu != 0 && (udpMtu < MIN_UDP_MTU || udpMtu > MAX_UDP_MTU))) {
            return null;
        }
        long sessionId = packet.getLong(pos + 12);
        int epoch = packet.getInt(pos + 20);
        if (epoch < 1) {
            return null;
        }
        int peerLenOffset = pos + 24 + CLIENT_NONCE_BYTES;
        int peerLen = packet.getUnsignedByte(peerLenOffset);
        if (peerLen > MAX_PEER_ID_BYTES) {
            return null;
        }
        int bodyLen = (peerLenOffset - pos) + 1 + peerLen;
        if (readable != bodyLen + AUTH_TAG_BYTES) {
            return null;
        }

        byte[] peerBytes = new byte[peerLen];
        if (peerLen > 0) {
            packet.getBytes(peerLenOffset + 1, peerBytes);
        }
        String peerId = new String(peerBytes, StandardCharsets.UTF_8);
        byte[] secret = secretLookup.lookupSecret(peerId);
        if (secret == null || secret.length == 0) {
            return null;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] receivedTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, receivedTag);
        byte[] expectedTag = deriveHandshakeTag(secret, HELLO_DOMAIN, raw, 0, raw.length, null);
        if (!MessageDigest.isEqual(expectedTag, receivedTag)) {
            return null;
        }
        byte[] clientNonce = new byte[CLIENT_NONCE_BYTES];
        packet.getBytes(pos + 24, clientNonce);
        return new Hello(profileId, carrier, securityFlags, compLevel, udpMtu, sessionId, epoch, clientNonce, peerId);
    }

    public static ByteBuf encodeHelloAck(ByteBufAllocator alloc, HelloAck ack, byte[] clientNonce, byte[] authSecret) {
        int bodyLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 2 + 2 + 8 + 4 + SERVER_NONCE_BYTES;
        ByteBuf out = alloc.ioBuffer(bodyLen + AUTH_TAG_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(PKT_HELLO_ACK);
        out.writeByte(ack.profileId);
        out.writeByte(ack.carrierMode.wireId);
        out.writeByte(ack.securityFlags);
        out.writeByte(ack.compressionLevel);
        out.writeShort(ack.negotiatedMtu);
        out.writeShort(ack.serverUdpPort);
        out.writeShort(ack.serverUdpAliasPort);
        out.writeLong(ack.sessionId);
        out.writeInt(ack.epoch);
        out.writeBytes(ack.serverNonce);

        byte[] raw = new byte[bodyLen];
        out.getBytes(out.readerIndex(), raw);
        byte[] tag = deriveHandshakeTag(authSecret, HELLO_ACK_DOMAIN, raw, 0, raw.length, clientNonce);
        out.writeBytes(tag);
        return out;
    }

    public static HelloAck decodeAndVerifyHelloAck(ByteBuf packet, byte[] clientNonce, byte[] authSecret) {
        if (packet == null || clientNonce == null || authSecret == null || authSecret.length == 0) {
            return null;
        }
        int bodyLen = 4 + 1 + 1 + 1 + 1 + 1 + 1 + 2 + 2 + 2 + 8 + 4 + SERVER_NONCE_BYTES;
        if (packet.readableBytes() != bodyLen + AUTH_TAG_BYTES) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_HELLO_ACK) {
            return null;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] receivedTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, receivedTag);
        byte[] expectedTag = deriveHandshakeTag(authSecret, HELLO_ACK_DOMAIN, raw, 0, raw.length, clientNonce);
        if (!MessageDigest.isEqual(expectedTag, receivedTag)) {
            return null;
        }
        int profileId = packet.getUnsignedByte(pos + 6);
        if (profileId < 1 || profileId > 4) {
            return null;
        }
        UdpCarrierMode carrier;
        try {
            carrier = UdpCarrierMode.fromWireId(packet.getUnsignedByte(pos + 7));
        } catch (IllegalArgumentException e) {
            return null;
        }
        int securityFlags = packet.getUnsignedByte(pos + 8);
        int compLevel = packet.getUnsignedByte(pos + 9);
        int negotiatedMtu = packet.getUnsignedShort(pos + 10);
        int serverUdpPort = packet.getUnsignedShort(pos + 12);
        int serverUdpAliasPort = packet.getUnsignedShort(pos + 14);
        long sessionId = packet.getLong(pos + 16);
        int epoch = packet.getInt(pos + 24);
        if ((securityFlags & ~VALID_SECURITY_FLAGS_MASK) != 0
                || compLevel > 9
                || negotiatedMtu < MIN_UDP_MTU || negotiatedMtu > MAX_UDP_MTU
                || epoch < 1) {
            return null;
        }
        byte[] serverNonce = new byte[SERVER_NONCE_BYTES];
        packet.getBytes(pos + 28, serverNonce);
        return new HelloAck(profileId, carrier, securityFlags, compLevel,
                negotiatedMtu, serverUdpPort, serverUdpAliasPort, sessionId, epoch, serverNonce);
    }

    /**
     * Authenticated on-demand TCP fallback attachment preface for binding an independently dialed
     * native TCP socket onto an existing UDP-first session/epoch (T01: challenge + serverNonce bound).
     */
    public static final class TcpBind {
        public final long sessionId;
        public final int epoch;
        public final byte[] clientNonce;
        public final byte[] bindChallenge;
        public final String peerId;

        public TcpBind(long sessionId, int epoch, byte[] clientNonce, byte[] bindChallenge, String peerId) {
            if (epoch < 1) {
                throw new IllegalArgumentException("epoch must be >= 1");
            }
            if (clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES) {
                throw new IllegalArgumentException("clientNonce must be 20 bytes");
            }
            if (bindChallenge == null || bindChallenge.length != BIND_CHALLENGE_BYTES) {
                throw new IllegalArgumentException("bindChallenge must be 16 bytes");
            }
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.clientNonce = Arrays.copyOf(clientNonce, CLIENT_NONCE_BYTES);
            this.bindChallenge = Arrays.copyOf(bindChallenge, BIND_CHALLENGE_BYTES);
            this.peerId = peerId == null ? "" : peerId;
        }
    }

    /**
     * Server-side authenticated acknowledgement confirming atomic TCP fallback attachment (T01).
     */
    public static final class TcpBindAck {
        public final long sessionId;
        public final int epoch;
        public final byte[] bindChallenge;

        public TcpBindAck(long sessionId, int epoch, byte[] bindChallenge) {
            if (epoch < 1) {
                throw new IllegalArgumentException("epoch must be >= 1");
            }
            if (bindChallenge == null || bindChallenge.length != BIND_CHALLENGE_BYTES) {
                throw new IllegalArgumentException("bindChallenge must be 16 bytes");
            }
            this.sessionId = sessionId;
            this.epoch = epoch;
            this.bindChallenge = Arrays.copyOf(bindChallenge, BIND_CHALLENGE_BYTES);
        }
    }

    public static final int TCP_BIND_FIXED_BEFORE_PEER = 4 + 1 + 1 + 8 + 4 + CLIENT_NONCE_BYTES + BIND_CHALLENGE_BYTES;

    public static ByteBuf encodeTcpBind(ByteBufAllocator alloc, TcpBind bind, byte[] serverNonce, byte[] authSecret) {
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
        byte[] tag = deriveHandshakeTag(authSecret, TCP_BIND_DOMAIN, raw, 0, raw.length, serverNonce);
        out.writeBytes(tag);
        return out;
    }

    /**
     * Parses unauthenticated {@link TcpBind} structural header so the hub can look up the target
     * session by {@code sessionId} and verify the session-bound MAC with {@link #verifyTcpBind}.
     */
    public static TcpBind decodeTcpBindUnverified(ByteBuf packet) {
        if (packet == null) {
            return null;
        }
        int readable = packet.readableBytes();
        int minLen = TCP_BIND_FIXED_BEFORE_PEER + 1 + AUTH_TAG_BYTES;
        if (readable < minLen) {
            return null;
        }
        int pos = packet.readerIndex();
        if (packet.getInt(pos) != MAGIC
                || packet.getUnsignedByte(pos + 4) != VERSION
                || packet.getUnsignedByte(pos + 5) != PKT_TCP_BIND) {
            return null;
        }
        long sessionId = packet.getLong(pos + 6);
        int epoch = packet.getInt(pos + 14);
        if (epoch < 1) {
            return null;
        }
        int peerLenOffset = pos + TCP_BIND_FIXED_BEFORE_PEER;
        int peerLen = packet.getUnsignedByte(peerLenOffset);
        if (peerLen > MAX_PEER_ID_BYTES) {
            return null;
        }
        int bodyLen = TCP_BIND_FIXED_BEFORE_PEER + 1 + peerLen;
        if (readable != bodyLen + AUTH_TAG_BYTES) {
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
        return new TcpBind(sessionId, epoch, clientNonce, bindChallenge, new String(peerBytes, StandardCharsets.UTF_8));
    }

    public static boolean verifyTcpBind(ByteBuf packet, byte[] serverNonce, byte[] authSecret) {
        if (packet == null || serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES
                || authSecret == null || authSecret.length == 0) {
            return false;
        }
        int readable = packet.readableBytes();
        if (readable < TCP_BIND_FIXED_BEFORE_PEER + 1 + AUTH_TAG_BYTES) {
            return false;
        }
        int pos = packet.readerIndex();
        int peerLen = packet.getUnsignedByte(pos + TCP_BIND_FIXED_BEFORE_PEER);
        int bodyLen = TCP_BIND_FIXED_BEFORE_PEER + 1 + peerLen;
        if (readable != bodyLen + AUTH_TAG_BYTES) {
            return false;
        }
        byte[] raw = new byte[bodyLen];
        packet.getBytes(pos, raw);
        byte[] receivedTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, receivedTag);
        byte[] expectedTag = deriveHandshakeTag(authSecret, TCP_BIND_DOMAIN, raw, 0, raw.length, serverNonce);
        return MessageDigest.isEqual(expectedTag, receivedTag);
    }

    public static TcpBind decodeAndVerifyTcpBind(ByteBuf packet, byte[] serverNonce, SecretLookup secretLookup) {
        if (secretLookup == null) {
            return null;
        }
        TcpBind parsed = decodeTcpBindUnverified(packet);
        if (parsed == null) {
            return null;
        }
        byte[] secret = secretLookup.lookupSecret(parsed.peerId);
        return verifyTcpBind(packet, serverNonce, secret) ? parsed : null;
    }

    public static ByteBuf encodeTcpBindAck(ByteBufAllocator alloc, TcpBindAck ack,
                                           byte[] clientNonce, byte[] serverNonce, byte[] authSecret) {
        if (clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES
                || serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES) {
            throw new IllegalArgumentException("clientNonce and serverNonce are required");
        }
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
        byte[] extra = concatNonces(clientNonce, serverNonce);
        byte[] tag = deriveHandshakeTag(authSecret, TCP_BIND_ACK_DOMAIN, raw, 0, raw.length, extra);
        out.writeBytes(tag);
        return out;
    }

    public static TcpBindAck decodeAndVerifyTcpBindAck(ByteBuf packet, byte[] clientNonce,
                                                       byte[] serverNonce, byte[] authSecret) {
        if (packet == null || clientNonce == null || clientNonce.length != CLIENT_NONCE_BYTES
                || serverNonce == null || serverNonce.length != SERVER_NONCE_BYTES
                || authSecret == null || authSecret.length == 0) {
            return null;
        }
        int bodyLen = 4 + 1 + 1 + 8 + 4 + BIND_CHALLENGE_BYTES;
        if (packet.readableBytes() != bodyLen + AUTH_TAG_BYTES) {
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
        byte[] receivedTag = new byte[AUTH_TAG_BYTES];
        packet.getBytes(pos + bodyLen, receivedTag);
        byte[] extra = concatNonces(clientNonce, serverNonce);
        byte[] expectedTag = deriveHandshakeTag(authSecret, TCP_BIND_ACK_DOMAIN, raw, 0, raw.length, extra);
        if (!MessageDigest.isEqual(expectedTag, receivedTag)) {
            return null;
        }
        long sessionId = packet.getLong(pos + 6);
        int epoch = packet.getInt(pos + 14);
        if (epoch < 1) {
            return null;
        }
        byte[] challenge = new byte[BIND_CHALLENGE_BYTES];
        packet.getBytes(pos + 18, challenge);
        return new TcpBindAck(sessionId, epoch, challenge);
    }

    private static byte[] concatNonces(byte[] a, byte[] b) {
        byte[] combined = new byte[a.length + b.length];
        System.arraycopy(a, 0, combined, 0, a.length);
        System.arraycopy(b, 0, combined, a.length, b.length);
        return combined;
    }

    /**
     * Established per-session directional cryptographic protector (HMAC-SHA256 or AES-128-GCM)
     * with monotonic per-epoch sequence counters and per-epoch 512-bit anti-replay window.
     */
    public static final class PacketAuth {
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
        private long txSeq = 0;

        private int rxUdpEpoch = 1;
        private UdpSequenceWindow rxUdpReplay = new UdpSequenceWindow(512);
        private int rxTcpEpoch = 1;
        private UdpSequenceWindow rxTcpReplay = new UdpSequenceWindow(512);

        private final byte[] nonceScratch = new byte[12];
        private final byte[] aadScratch = new byte[ENVELOPE_HEADER_BYTES];
        // Event-loop-confined scratch buffers to avoid per-packet heap byte[] allocations (T09).
        private byte[] txPlainScratch = new byte[2048];
        private byte[] txCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
        private byte[] rxCipherScratch = new byte[2048 + AUTH_TAG_BYTES];
        private byte[] rxPlainScratch = new byte[2048];
        private final byte[] rxTagScratch = new byte[AUTH_TAG_BYTES];
        private final byte[] macDigestScratch = new byte[32];

        private PacketAuth(long sessionId, boolean aead, byte[] txKeyBytes, int txSalt, byte[] rxKeyBytes, int rxSalt) {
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
                throw new IllegalStateException("Crypto init failed", e);
            }
        }

        public static PacketAuth derive(byte[] secret, long sessionId, int profileId,
                                        UdpCarrierMode carrierMode, boolean aead, boolean serverRole,
                                        byte[] clientNonce, byte[] serverNonce) {
            if (secret == null || secret.length == 0) {
                throw new IllegalArgumentException("secret required for PacketAuth");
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
                int txSalt = ((txFull[16] & 0xFF) << 24) | ((txFull[17] & 0xFF) << 16)
                        | ((txFull[18] & 0xFF) << 8) | (txFull[19] & 0xFF);
                int rxSalt = ((rxFull[16] & 0xFF) << 24) | ((rxFull[17] & 0xFF) << 16)
                        | ((rxFull[18] & 0xFF) << 8) | (rxFull[19] & 0xFF);
                return new PacketAuth(sessionId, aead, txK, txSalt, rxK, rxSalt);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Key derivation failed", e);
            }
        }

        private static byte[] deriveBlock(Mac mac, byte dir, long sessionId, int profileId, int carrierId,
                                          boolean aead, byte[] clientNonce, byte[] serverNonce) {
            mac.reset();
            mac.update(SESSION_KEY_DOMAIN);
            mac.update(dir);
            mac.update((byte) profileId);
            mac.update((byte) carrierId);
            mac.update((byte) (aead ? 1 : 0));
            for (int i = 56; i >= 0; i -= 8) {
                mac.update((byte) (sessionId >>> i));
            }
            mac.update(clientNonce);
            mac.update(serverNonce);
            return mac.doFinal();
        }

        public static final long MAX_SAFE_TX_SEQ = Long.MAX_VALUE - 1024L;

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
                txSeq = 0;
            }
        }

        public void advanceRxEpoch(int newEpoch) {
            if (newEpoch > rxUdpEpoch) {
                rxUdpEpoch = newEpoch;
                rxUdpReplay = new UdpSequenceWindow(512);
            }
            if (newEpoch > rxTcpEpoch) {
                rxTcpEpoch = newEpoch;
                rxTcpReplay = new UdpSequenceWindow(512);
            }
        }

        /**
         * Seals an outbound packet for {@code epoch}. {@code payload} is borrowed (not released).
         */
        public ByteBuf seal(ByteBufAllocator alloc, int pktType, int epoch, ByteBuf payload) {
            if (epoch < 1) {
                throw new IllegalArgumentException("epoch must be >= 1");
            }
            if (epoch > txEpoch) {
                txEpoch = epoch;
                txSeq = 0;
            }
            if (txSeq >= MAX_SAFE_TX_SEQ) {
                throw new IllegalStateException("PacketAuth sequence exhausted for epoch=" + txEpoch + " (fail-closed)");
            }
            long seq = ++txSeq;
            int payloadLen = payload == null ? 0 : payload.readableBytes();
            int verFlags = ((VERSION & 0x0F) << 4) | (aead ? FLAG_AEAD : 0);

            ByteBuf out = alloc.ioBuffer(ENVELOPE_HEADER_BYTES + payloadLen + AUTH_TAG_BYTES);
            out.writeByte(verFlags);
            out.writeByte(pktType);
            out.writeLong(sessionId);
            out.writeInt(epoch);
            out.writeLong(seq);

            out.getBytes(out.readerIndex(), aadScratch, 0, ENVELOPE_HEADER_BYTES);
            byte[] plain;
            if (payloadLen == 0) {
                plain = EMPTY;
            } else {
                if (txPlainScratch.length < payloadLen) {
                    txPlainScratch = new byte[Math.max(payloadLen, txPlainScratch.length * 2)];
                }
                plain = txPlainScratch;
                payload.getBytes(payload.readerIndex(), plain, 0, payloadLen);
            }

            if (aead) {
                fillNonce(nonceScratch, epoch ^ txSalt, seq);
                try {
                    txCipher.init(Cipher.ENCRYPT_MODE, txKey, new GCMParameterSpec(128, nonceScratch));
                    txCipher.updateAAD(aadScratch);
                    int needed = txCipher.getOutputSize(payloadLen);
                    if (txCipherScratch.length < needed) {
                        txCipherScratch = new byte[Math.max(needed, txCipherScratch.length * 2)];
                    }
                    int written = txCipher.doFinal(plain, 0, payloadLen, txCipherScratch, 0);
                    out.writeBytes(txCipherScratch, 0, written);
                } catch (GeneralSecurityException e) {
                    out.release();
                    throw new IllegalStateException("AEAD seal failed", e);
                }
            } else {
                if (payloadLen > 0) {
                    out.writeBytes(plain, 0, payloadLen);
                }
                txMac.reset();
                txMac.update(aadScratch);
                if (payloadLen > 0) {
                    txMac.update(plain, 0, payloadLen);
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

        public static final class DecodedPacket {
            public int pktType;
            public long sessionId;
            public int epoch;
            public long seq;
            public ByteBuf payload;
        }

        /**
         * Verifies authentication + anti-replay window and decrypts {@code wire} into {@code out}.
         * Returns {@code true} on valid packet (caller owns {@code out.payload} and must release it);
         * returns {@code false} on auth/version/session/replay failure (no buffer leaked).
         */
        public boolean open(ByteBufAllocator alloc, ByteBuf wire, boolean fromTcp, DecodedPacket out) {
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

            // Anti-replay pre-check before decryption / allocation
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
            byte[] plain;
            int plainLen;

            if (aead) {
                fillNonce(nonceScratch, epoch ^ rxSalt, seq);
                if (rxCipherScratch.length < bodyAndTagLen) {
                    rxCipherScratch = new byte[Math.max(bodyAndTagLen, rxCipherScratch.length * 2)];
                }
                wire.getBytes(pos + ENVELOPE_HEADER_BYTES, rxCipherScratch, 0, bodyAndTagLen);
                try {
                    rxCipher.init(Cipher.DECRYPT_MODE, rxKey, new GCMParameterSpec(128, nonceScratch));
                    rxCipher.updateAAD(aadScratch);
                    int needed = Math.max(payloadLen, rxCipher.getOutputSize(bodyAndTagLen));
                    if (rxPlainScratch.length < needed) {
                        rxPlainScratch = new byte[Math.max(needed, rxPlainScratch.length * 2)];
                    }
                    plainLen = rxCipher.doFinal(rxCipherScratch, 0, bodyAndTagLen, rxPlainScratch, 0);
                    plain = rxPlainScratch;
                } catch (GeneralSecurityException e) {
                    return false;
                }
            } else {
                if (payloadLen == 0) {
                    plain = EMPTY;
                } else {
                    if (rxPlainScratch.length < payloadLen) {
                        rxPlainScratch = new byte[Math.max(payloadLen, rxPlainScratch.length * 2)];
                    }
                    plain = rxPlainScratch;
                    wire.getBytes(pos + ENVELOPE_HEADER_BYTES, plain, 0, payloadLen);
                }
                plainLen = payloadLen;
                wire.getBytes(pos + ENVELOPE_HEADER_BYTES + payloadLen, rxTagScratch, 0, AUTH_TAG_BYTES);
                rxMac.reset();
                rxMac.update(aadScratch);
                if (payloadLen > 0) {
                    rxMac.update(plain, 0, payloadLen);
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
            }

            // Commit replay window AFTER cryptographic verification
            if (epoch > trackedEpoch) {
                UdpSequenceWindow fresh = new UdpSequenceWindow(512);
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

            ByteBuf payloadBuf = alloc.ioBuffer(plainLen);
            if (plainLen > 0) {
                payloadBuf.writeBytes(plain, 0, plainLen);
            }
            out.pktType = pktType;
            out.sessionId = sid;
            out.epoch = epoch;
            out.seq = seq;
            out.payload = payloadBuf;
            return true;
        }

        private static void fillNonce(byte[] nonce, int saltWord, long seq) {
            nonce[0] = (byte) (saltWord >>> 24);
            nonce[1] = (byte) (saltWord >>> 16);
            nonce[2] = (byte) (saltWord >>> 8);
            nonce[3] = (byte) saltWord;
            nonce[4] = (byte) (seq >>> 56);
            nonce[5] = (byte) (seq >>> 48);
            nonce[6] = (byte) (seq >>> 40);
            nonce[7] = (byte) (seq >>> 32);
            nonce[8] = (byte) (seq >>> 24);
            nonce[9] = (byte) (seq >>> 16);
            nonce[10] = (byte) (seq >>> 8);
            nonce[11] = (byte) seq;
        }

        private static final byte[] EMPTY = new byte[0];
    }
}
