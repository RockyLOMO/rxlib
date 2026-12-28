package org.rx.io;

import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.FastThreadLocal;
import lombok.SneakyThrows;
import org.apache.fury.Fury;
import org.apache.fury.memory.MemoryBuffer;
import org.rx.core.Constants;

import java.io.EOFException;
import java.io.StreamCorruptedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class FurySerializer implements Serializer {
    static final short REGISTER_BASE_ID = 3400;
    public static final FurySerializer DEFAULT = new FurySerializer();
    final Set<String> allowedClassPrefixes = FurySupport.defaultAllowedClassPrefixes();
    transient volatile FastThreadLocal<Fury> furyLocal;
    transient volatile FurySupport.FuryPool furyPool;

    public FurySerializer allowPrefix(String prefix) {
        FurySupport.allowPrefix(allowedClassPrefixes, prefix);
        furyLocal = null;
        furyPool = null;
        return this;
    }

    public FurySerializer allowClass(Class<?> type) {
        FurySupport.allowClass(allowedClassPrefixes, type);
        furyLocal = null;
        furyPool = null;
        return this;
    }

    @Override
    public <T> byte[] serializeToBytes(T obj) {
        byte[] payload = serializePayload(obj);
        byte[] framed = new byte[8 + payload.length];
        framed[0] = (byte) (FurySupport.FRAME_MAGIC >>> 8);
        framed[1] = (byte) FurySupport.FRAME_MAGIC;
        framed[2] = FurySupport.FRAME_VERSION;
        framed[3] = FurySupport.CODEC_ID_FURY;
        int len = payload.length;
        framed[4] = (byte) (len >>> 24);
        framed[5] = (byte) (len >>> 16);
        framed[6] = (byte) (len >>> 8);
        framed[7] = (byte) len;
        System.arraycopy(payload, 0, framed, 8, len);
        return framed;
    }

    @SneakyThrows
    @Override
    public <T> T deserializeFromBytes(byte[] data) {
        if (data == null || data.length < 8) {
            throw new EOFException("Fury frame too short");
        }
        short magic = (short) (((data[0] & 0xFF) << 8) | (data[1] & 0xFF));
        int version = data[2] & 0xFF;
        int codecId = data[3] & 0xFF;
        int payloadLength = ((data[4] & 0xFF) << 24)
                | ((data[5] & 0xFF) << 16)
                | ((data[6] & 0xFF) << 8)
                | (data[7] & 0xFF);
        validateFrame(magic, version, codecId, payloadLength);
        if (data.length - 8 < payloadLength) {
            throw new EOFException("Fury frame truncated");
        }
        MemoryBuffer memoryBuffer = payloadLength == 0
                ? MemoryBuffer.fromByteArray(new byte[0])
                : MemoryBuffer.fromByteArray(data, 8, payloadLength);
        FurySupport.FuryPool pool = furyPool();
        Fury fury = pool.borrow();
        try {
            return (T) fury.deserializeJavaObjectAndClass(memoryBuffer);
        } finally {
            pool.release(fury);
        }
    }

    @SneakyThrows
    @Override
    public <T> void serialize(T obj, DuplexStream stream) {
        long start = stream.canSeek() ? stream.getPosition() : -1;
        boolean success = false;
        try {
            byte[] payload = serializePayload(obj);
            writeFrameHeader(stream, payload.length);
            stream.write(payload);
            stream.flush();
            success = true;
        } finally {
            if (!success && start >= 0) {
                stream.setPosition(start);
            }
        }
    }

    @SneakyThrows
    @Override
    public <T> T deserialize(DuplexStream stream, boolean leveOpen) {
        try {
            short magic = stream.readShort();
            int version = stream.read();
            int codecId = stream.read();
            int payloadLength = stream.readInt();
            validateFrame(magic, version, codecId, payloadLength);

            FurySupport.FuryPool pool = furyPool();
            Fury fury = pool.borrow();
            try {
                return (T) fury.deserializeJavaObjectAndClass(readPayload(stream, payloadLength));
            } finally {
                pool.release(fury);
            }
        } finally {
            if (!leveOpen) {
                stream.close();
            }
        }
    }

    Fury fury() {
        FastThreadLocal<Fury> local = furyLocal;
        if (local != null) {
            return local.get();
        }
        synchronized (this) {
            local = furyLocal;
            if (local == null) {
                local = FurySupport.sharedFuryLocal(FurySerializer.class, "serializer",
                        new ArrayList<String>(allowedClassPrefixes),
                        fury -> registerTypes(fury));
                furyLocal = local;
            }
        }
        return local.get();
    }

    FurySupport.FuryPool furyPool() {
        FurySupport.FuryPool pool = furyPool;
        if (pool != null) {
            return pool;
        }
        synchronized (this) {
            pool = furyPool;
            if (pool == null) {
                pool = FurySupport.sharedFuryPool(FurySerializer.class, "serializer",
                        new ArrayList<String>(allowedClassPrefixes),
                        fury -> registerTypes(fury));
                furyPool = pool;
            }
        }
        return pool;
    }

    Fury newFury(List<String> allowedPrefixes) {
        return FurySupport.newFury(FurySerializer.class, allowedPrefixes, fury -> registerTypes(fury));
    }

    static void registerTypes(Fury fury) {
        FurySupport.registerDateTime(fury, (short) (REGISTER_BASE_ID + FurySupport.DATE_TIME_REGISTER_ID_OFFSET));
        FurySupport.registerInetAddress(fury,
                (short) (REGISTER_BASE_ID + FurySupport.INET4_ADDRESS_REGISTER_ID_OFFSET),
                (short) (REGISTER_BASE_ID + FurySupport.INET6_ADDRESS_REGISTER_ID_OFFSET));
        FurySupport.registerInetSocketAddress(fury,
                (short) (REGISTER_BASE_ID + FurySupport.INET_SOCKET_ADDRESS_REGISTER_ID_OFFSET));
    }

    @SneakyThrows
    private byte[] serializePayload(Object obj) {
        FurySupport.FuryPool pool = furyPool();
        Fury fury = pool.borrow();
        try {
            byte[] payload = fury.serializeJavaObjectAndClass(obj);
            if (payload.length > Constants.MAX_HEAP_BUF_SIZE) {
                throw new StreamCorruptedException("Fury payload too large " + payload.length);
            }
            return payload;
        } finally {
            pool.release(fury);
        }
    }

    private void writeFrameHeader(DuplexStream stream, int payloadLength) {
        stream.writeShort(FurySupport.FRAME_MAGIC);
        stream.write(FurySupport.FRAME_VERSION);
        stream.write(FurySupport.CODEC_ID_FURY);
        stream.writeInt(payloadLength);
    }

    private void validateFrame(short magic, int version, int codecId, int payloadLength) throws StreamCorruptedException {
        if (magic != FurySupport.FRAME_MAGIC) {
            throw new StreamCorruptedException("Fury frame magic mismatch " + Integer.toHexString(magic & 0xFFFF));
        }
        if (version != FurySupport.FRAME_VERSION) {
            throw new StreamCorruptedException("Fury frame version mismatch " + version);
        }
        if (codecId != FurySupport.CODEC_ID_FURY) {
            throw new StreamCorruptedException("Fury frame codec mismatch " + codecId);
        }
        if (payloadLength < 0 || payloadLength > Constants.MAX_HEAP_BUF_SIZE) {
            throw new StreamCorruptedException("Fury frame payload length invalid " + payloadLength);
        }
    }

    private MemoryBuffer readPayload(DuplexStream stream, int payloadLength) throws EOFException {
        if (payloadLength == 0) {
            return MemoryBuffer.fromByteArray(new byte[0]);
        }
        if (stream instanceof MemoryStream) {
            ByteBuf buffer = ((MemoryStream) stream).getBuffer();
            int readerIndex = buffer.readerIndex();
            if (buffer.readableBytes() < payloadLength) {
                throw new EOFException();
            }
            MemoryBuffer memoryBuffer = FurySupport.toMemoryBuffer(buffer, readerIndex, payloadLength);
            stream.setPosition(stream.getPosition() + payloadLength);
            return memoryBuffer;
        }

        byte[] payload = new byte[payloadLength];
        int offset = 0;
        while (offset < payloadLength) {
            int read = stream.read(payload, offset, payloadLength - offset);
            if (read < 0) {
                throw new EOFException();
            }
            offset += read;
        }
        return MemoryBuffer.fromByteArray(payload);
    }
}
