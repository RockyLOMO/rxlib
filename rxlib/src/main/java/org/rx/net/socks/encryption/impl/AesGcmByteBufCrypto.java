package org.rx.net.socks.encryption.impl;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.handler.codec.DecoderException;
import io.netty.util.concurrent.FastThreadLocal;
import org.rx.codec.CodecUtil;
import org.rx.codec.NativeCrypto;
import org.rx.io.Bytes;
import org.rx.net.socks.encryption.AeadCrypto;
import org.rx.net.socks.encryption.ShadowSocksKey;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

abstract class AesGcmByteBufCrypto extends AeadCrypto implements AutoCloseable {
    private static final String CIPHER_NAME = "AES/GCM/NoPadding";
    private static final String AES = "AES";
    private static final int MAX_KEY_LENGTH = 32;
    private static final int MAX_SALT_LENGTH = 32;
    private static final int TAG_LENGTH = 16;
    private static final int TAG_BITS = TAG_LENGTH * 8;
    private static final int NONCE_LENGTH = 12;
    private static final int PAYLOAD_SIZE_MASK = 0x3FFF;
    private static final int LEN_SIZE = 2;
    private static final int LEN_TAG_SIZE = LEN_SIZE + TAG_LENGTH;
    private static final byte[] ZERO_NONCE = new byte[NONCE_LENGTH];

    private static final FastThreadLocal<byte[]> SALT_BUF = new FastThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[MAX_SALT_LENGTH];
        }
    };
    private static final FastThreadLocal<byte[]> UDP_SUBKEY = new FastThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[MAX_KEY_LENGTH];
        }
    };
    private static final FastThreadLocal<Cipher> UDP_ENC_CIPHER = new FastThreadLocal<Cipher>() {
        @Override
        protected Cipher initialValue() throws Exception {
            return NativeCrypto.newAesGcmCipher();
        }
    };
    private static final FastThreadLocal<Cipher> UDP_DEC_CIPHER = new FastThreadLocal<Cipher>() {
        @Override
        protected Cipher initialValue() throws Exception {
            return NativeCrypto.newAesGcmCipher();
        }
    };

    private final String cipherName;
    private final int keyLength;
    private final int saltLength;
    private final boolean directBuf;
    private boolean forUdp;

    private Cipher encCipher;
    private Cipher decCipher;
    private byte[] encSubkey;
    private byte[] decSubkey;
    private SecretKeySpec encKeySpec;
    private SecretKeySpec decKeySpec;
    private byte[] encNonce;
    private byte[] decNonce;

    private final byte[] encLenBytes = new byte[LEN_SIZE];
    private final byte[] decLenBytes = new byte[LEN_SIZE];
    private final ByteBuffer encLenBuffer = ByteBuffer.wrap(encLenBytes);
    private final ByteBuffer decLenBuffer = ByteBuffer.wrap(decLenBytes);

    private boolean readingLengthPhase = true;
    private int saltBytesRead;
    private int currentPayloadLength;
    private int phaseBytesRead;
    private ByteBuf pendingEncrypted;
    private boolean closed;

    AesGcmByteBufCrypto(String name, String cipherName, ShadowSocksKey masterKey, int keyLength, int saltLength, boolean directBuf) {
        super(masterKey);
        if (!cipherName.equalsIgnoreCase(name)) {
            throw new IllegalArgumentException("Unsupported cipher: " + name);
        }
        this.cipherName = cipherName;
        this.keyLength = keyLength;
        this.saltLength = saltLength;
        this.directBuf = directBuf;
    }

    @Override
    public void setForUdp(boolean forUdp) {
        this.forUdp = forUdp;
        if (!forUdp && encNonce == null && decNonce == null) {
            encNonce = new byte[NONCE_LENGTH];
            decNonce = new byte[NONCE_LENGTH];
        }
    }

    @Override
    public ByteBuf encrypt(ByteBuf in) {
        checkOpen();
        int readable = in.readableBytes();
        int chunks = readable == 0 ? 0 : (readable + PAYLOAD_SIZE_MASK - 1) / PAYLOAD_SIZE_MASK;
        int estimatedSize = forUdp
                ? saltLength + readable + TAG_LENGTH
                : (encCipher == null ? saltLength : 0) + readable + chunks * (LEN_TAG_SIZE + TAG_LENGTH);
        ByteBuf out = allocate(estimatedSize);
        try {
            if (forUdp) {
                encryptUdp(in, out);
            } else {
                encryptTcp(in, out);
            }
            return out;
        } catch (Throwable e) {
            Bytes.release(out);
            throw e;
        }
    }

    @Override
    public ByteBuf decrypt(ByteBuf in) {
        checkOpen();
        int estimatedSize;
        if (forUdp) {
            estimatedSize = Math.max(0, in.readableBytes() - saltLength - TAG_LENGTH);
        } else {
            estimatedSize = decCipher == null
                    ? Math.max(0, in.readableBytes() - saltLength)
                    : in.readableBytes();
        }
        ByteBuf out = allocate(estimatedSize);
        try {
            if (forUdp) {
                decryptUdp(in, out);
            } else {
                decryptTcp(in, out);
            }
            return out;
        } catch (Throwable e) {
            Bytes.release(out);
            throw e;
        }
    }

    private void encryptTcp(ByteBuf in, ByteBuf out) {
        try {
            if (encCipher == null) {
                byte[] salt = randomSalt();
                out.writeBytes(salt, 0, saltLength);
                encSubkey = new byte[keyLength];
                deriveSubkey(salt, saltLength, encSubkey, keyLength);
                encKeySpec = new SecretKeySpec(encSubkey, 0, keyLength, AES);
                encCipher = NativeCrypto.newAesGcmCipher();
            }

            while (in.isReadable()) {
                int chunkSize = Math.min(in.readableBytes(), PAYLOAD_SIZE_MASK);
                encLenBytes[0] = (byte) (chunkSize >>> 8);
                encLenBytes[1] = (byte) chunkSize;
                initCipher(encCipher, Cipher.ENCRYPT_MODE, encKeySpec, encNonce);
                ((Buffer) encLenBuffer).clear();
                applyCipher(encCipher, encLenBuffer, out, LEN_TAG_SIZE);
                increment(encNonce);

                int readerIndex = in.readerIndex();
                initCipher(encCipher, Cipher.ENCRYPT_MODE, encKeySpec, encNonce);
                applyCipher(encCipher, in, readerIndex, chunkSize, out, chunkSize + TAG_LENGTH);
                in.readerIndex(readerIndex + chunkSize);
                increment(encNonce);
            }
        } catch (GeneralSecurityException e) {
            throw new DecoderException(cipherName + " TCP encrypt failed", e);
        }
    }

    private void decryptTcp(ByteBuf in, ByteBuf out) {
        try {
            if (decCipher == null) {
                if (!readTcpSalt(in)) {
                    return;
                }
            }

            while (in.isReadable()) {
                int phaseSize = readingLengthPhase ? LEN_TAG_SIZE : currentPayloadLength + TAG_LENGTH;
                if (phaseBytesRead == 0 && in.readableBytes() >= phaseSize) {
                    int readerIndex = in.readerIndex();
                    decryptTcpPhase(in, readerIndex, phaseSize, out);
                    in.readerIndex(readerIndex + phaseSize);
                    continue;
                }

                ByteBuf pending = pendingEncrypted();
                int readNow = Math.min(phaseSize - phaseBytesRead, in.readableBytes());
                pending.writeBytes(in, in.readerIndex(), readNow);
                in.skipBytes(readNow);
                phaseBytesRead += readNow;
                if (phaseBytesRead < phaseSize) {
                    return;
                }

                decryptTcpPhase(pending, 0, phaseSize, out);
                pending.clear();
                phaseBytesRead = 0;
            }
        } catch (GeneralSecurityException e) {
            throw new DecoderException(cipherName + " TCP decrypt failed", e);
        }
    }

    private boolean readTcpSalt(ByteBuf in) throws GeneralSecurityException {
        byte[] salt = SALT_BUF.get();
        if (saltBytesRead == 0 && in.readableBytes() >= saltLength) {
            in.readBytes(salt, 0, saltLength);
        } else {
            int readNow = Math.min(saltLength - saltBytesRead, in.readableBytes());
            if (readNow <= 0) {
                return false;
            }
            ByteBuf pending = pendingEncrypted();
            pending.writeBytes(in, in.readerIndex(), readNow);
            in.skipBytes(readNow);
            saltBytesRead += readNow;
            if (saltBytesRead < saltLength) {
                return false;
            }
            pending.getBytes(0, salt, 0, saltLength);
            pending.clear();
            saltBytesRead = 0;
        }
        decSubkey = new byte[keyLength];
        receivedTcpSalt(salt, saltLength);
        deriveSubkey(salt, saltLength, decSubkey, keyLength);
        decKeySpec = new SecretKeySpec(decSubkey, 0, keyLength, AES);
        decCipher = NativeCrypto.newAesGcmCipher();
        resetDecryptState();
        return true;
    }

    private void decryptTcpPhase(ByteBuf in, int index, int length, ByteBuf out) throws GeneralSecurityException {
        if (readingLengthPhase) {
            initCipher(decCipher, Cipher.DECRYPT_MODE, decKeySpec, decNonce);
            ((Buffer) decLenBuffer).clear();
            int written = applyCipher(decCipher, in, index, length, decLenBuffer);
            if (written != LEN_SIZE) {
                throw new DecoderException("Invalid length chunk");
            }
            increment(decNonce);

            currentPayloadLength = ((decLenBytes[0] & 0xFF) << 8) | (decLenBytes[1] & 0xFF);
            if (currentPayloadLength > PAYLOAD_SIZE_MASK) {
                throw new AEADBadTagException("Invalid authenticated record length");
            }
            readingLengthPhase = false;
            return;
        }

        initCipher(decCipher, Cipher.DECRYPT_MODE, decKeySpec, decNonce);
        int written = applyCipher(decCipher, in, index, length, out, currentPayloadLength);
        if (written != currentPayloadLength) {
            throw new DecoderException("Invalid payload chunk");
        }
        authenticatedTcpPayload();
        increment(decNonce);
        readingLengthPhase = true;
        currentPayloadLength = 0;
    }

    private void encryptUdp(ByteBuf in, ByteBuf out) {
        try {
            byte[] salt = randomSalt();
            out.writeBytes(salt, 0, saltLength);
            byte[] subkey = UDP_SUBKEY.get();
            deriveSubkey(salt, saltLength, subkey, keyLength);
            Cipher cipher = UDP_ENC_CIPHER.get();
            initCipher(cipher, Cipher.ENCRYPT_MODE, new SecretKeySpec(subkey, 0, keyLength, AES), ZERO_NONCE);
            int len = in.readableBytes();
            int readerIndex = in.readerIndex();
            applyCipher(cipher, in, readerIndex, len, out, len + TAG_LENGTH);
            in.readerIndex(readerIndex + len);
        } catch (GeneralSecurityException e) {
            throw new DecoderException(cipherName + " UDP encrypt failed", e);
        }
    }

    private void decryptUdp(ByteBuf in, ByteBuf out) {
        try {
            if (in.readableBytes() < saltLength + TAG_LENGTH) {
                throw new AEADBadTagException("Truncated datagram");
            }
            byte[] salt = SALT_BUF.get();
            in.readBytes(salt, 0, saltLength);
            byte[] subkey = UDP_SUBKEY.get();
            deriveSubkey(salt, saltLength, subkey, keyLength);
            Cipher cipher = UDP_DEC_CIPHER.get();
            initCipher(cipher, Cipher.DECRYPT_MODE, new SecretKeySpec(subkey, 0, keyLength, AES), ZERO_NONCE);
            int len = in.readableBytes();
            int readerIndex = in.readerIndex();
            applyCipher(cipher, in, readerIndex, len, out, Math.max(0, len - TAG_LENGTH));
            authenticatedSalt(salt, saltLength);
            in.readerIndex(readerIndex + len);
        } catch (GeneralSecurityException e) {
            throw new DecoderException(cipherName + " UDP decrypt failed", e);
        }
    }

    private int applyCipher(Cipher cipher, ByteBuffer input, ByteBuffer output) throws GeneralSecurityException {
        int start = output.position();
        cipher.doFinal(input, output);
        return output.position() - start;
    }

    private int applyCipher(Cipher cipher, ByteBuffer input, ByteBuf out, int maxOutputLength)
            throws GeneralSecurityException {
        out.ensureWritable(maxOutputLength);
        int writerIndex = out.writerIndex();
        ByteBuffer output = out.nioBuffer(writerIndex, maxOutputLength);
        int written = applyCipher(cipher, input, output);
        out.writerIndex(writerIndex + written);
        return written;
    }

    private int applyCipher(Cipher cipher, ByteBuf in, int index, int length, ByteBuf out, int maxOutputLength)
            throws GeneralSecurityException {
        out.ensureWritable(maxOutputLength);
        int writerIndex = out.writerIndex();
        ByteBuffer output = out.nioBuffer(writerIndex, maxOutputLength);
        int written = applyCipher(cipher, in, index, length, output);
        out.writerIndex(writerIndex + written);
        return written;
    }

    private int applyCipher(Cipher cipher, ByteBuf in, int index, int length, ByteBuffer output)
            throws GeneralSecurityException {
        int start = output.position();
        if (length == 0) {
            cipher.doFinal(Bytes.EMPTY_NIO, output);
        } else if (in.nioBufferCount() == 1) {
            // Factor 4: Single-pass doFinal(ByteBuffer, ByteBuffer) avoids SunJCE GCM update() staging byte[].
            cipher.doFinal(in.nioBuffer(index, length), output);
        } else {
            ByteBuffer[] buffers = in.nioBuffers(index, length);
            int lastNonEmpty = -1;
            for (int i = buffers.length - 1; i >= 0; i--) {
                if (buffers[i].hasRemaining()) {
                    lastNonEmpty = i;
                    break;
                }
            }
            if (lastNonEmpty < 0) {
                cipher.doFinal(Bytes.EMPTY_NIO, output);
            } else {
                for (int i = 0; i < lastNonEmpty; i++) {
                    if (buffers[i].hasRemaining()) {
                        cipher.update(buffers[i], output);
                    }
                }
                cipher.doFinal(buffers[lastNonEmpty], output);
            }
        }
        return output.position() - start;
    }

    private void initCipher(Cipher cipher, int mode, SecretKeySpec keySpec, byte[] nonce) throws GeneralSecurityException {
        cipher.init(mode, keySpec, new GCMParameterSpec(TAG_BITS, nonce));
    }

    private byte[] randomSalt() {
        byte[] salt = SALT_BUF.get();
        do {
            CodecUtil.threadLocalSecureRandom().nextBytes(salt);
        } while (!reserveLocalSalt(salt, saltLength));
        return salt;
    }

    private ByteBuf allocate(int initialCapacity) {
        return directBuf
                ? Bytes.directBuffer(initialCapacity)
                : PooledByteBufAllocator.DEFAULT.heapBuffer(initialCapacity);
    }

    private ByteBuf pendingEncrypted() {
        if (pendingEncrypted == null) {
            pendingEncrypted = allocate(PAYLOAD_SIZE_MASK + TAG_LENGTH);
        }
        return pendingEncrypted;
    }

    private void resetDecryptState() {
        readingLengthPhase = true;
        currentPayloadLength = 0;
        phaseBytesRead = 0;
        if (pendingEncrypted != null) {
            pendingEncrypted.clear();
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("crypto closed");
        }
    }

    @Override
    public boolean hasIncompleteRecord() {
        return saltBytesRead != 0 || phaseBytesRead != 0 || !readingLengthPhase;
    }

    @Override
    public void close() {
        closed = true;
        Bytes.release(pendingEncrypted);
        pendingEncrypted = null;
        fill(encSubkey);
        fill(decSubkey);
        fill(encNonce);
        fill(decNonce);
    }

    private static void fill(byte[] value) {
        if (value != null) {
            Arrays.fill(value, (byte) 0);
        }
    }

    private static void increment(byte[] nonce) {
        for (int i = 0; i < nonce.length; i++) {
            if (++nonce[i] != 0) {
                break;
            }
        }
    }
}
