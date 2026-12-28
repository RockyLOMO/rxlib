package org.rx.net.rpc;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.util.concurrent.FastThreadLocal;
import lombok.NoArgsConstructor;
import org.apache.fury.Fury;
import org.apache.fury.memory.MemoryBuffer;
import org.rx.core.EventArgs;
import org.rx.core.NEventArgs;
import org.rx.exception.InvalidException;
import org.rx.net.FuryCodecSupport;
import org.rx.net.rpc.protocol.EventFlag;
import org.rx.net.rpc.protocol.EventMessage;
import org.rx.net.rpc.protocol.MetadataMessage;
import org.rx.net.rpc.protocol.MethodMessage;
import org.rx.net.transport.protocol.ErrorPacket;
import org.rx.net.transport.protocol.PingPacket;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@NoArgsConstructor
public class FuryRemotingCodecFactory implements RemotingCodecFactory {
    private static final long serialVersionUID = 5637987785585559036L;
    static final short FRAME_MAGIC = FuryCodecSupport.FRAME_MAGIC;
    static final byte FRAME_VERSION = FuryCodecSupport.FRAME_VERSION;
    static final byte CODEC_ID_FURY = FuryCodecSupport.CODEC_ID_FURY;
    static final short REGISTER_BASE_ID = 3000;

    public static FuryRemotingCodecFactory createDefault() {
        return new FuryRemotingCodecFactory();
    }

    final Set<String> allowedClassPrefixes = FuryCodecSupport.defaultAllowedClassPrefixes();

    public FuryRemotingCodecFactory allowPrefix(String prefix) {
        FuryCodecSupport.allowPrefix(allowedClassPrefixes, prefix);
        return this;
    }

    public FuryRemotingCodecFactory allowClass(Class<?> type) {
        FuryCodecSupport.allowClass(allowedClassPrefixes, type);
        return this;
    }

    @Override
    public RemotingCodec newCodec() {
        return new FuryRemotingCodec(new ArrayList<String>(allowedClassPrefixes));
    }

    static final class FuryRemotingSupport implements Serializable {
        private static final long serialVersionUID = -3042962101241652126L;
        final List<String> allowedPrefixes;

        FuryRemotingSupport(List<String> allowedPrefixes) {
            this.allowedPrefixes = allowedPrefixes;
        }

        void registerTypes(Fury fury) {
            fury.register(PingPacket.class, (short) (REGISTER_BASE_ID + 1));
            fury.register(ErrorPacket.class, (short) (REGISTER_BASE_ID + 2));
            fury.register(MetadataMessage.class, (short) (REGISTER_BASE_ID + 3));
            fury.register(MethodMessage.class, (short) (REGISTER_BASE_ID + 4));
            fury.register(EventMessage.class, (short) (REGISTER_BASE_ID + 5));
            fury.register(EventFlag.class, (short) (REGISTER_BASE_ID + 6));
            fury.register(EventArgs.class, (short) (REGISTER_BASE_ID + 7));
            fury.register(NEventArgs.class, (short) (REGISTER_BASE_ID + 8));
            fury.register(RemotingEventArgs.class, (short) (REGISTER_BASE_ID + 9));
            FuryCodecSupport.registerDateTime(fury, (short) (REGISTER_BASE_ID + 10));
            FuryCodecSupport.registerInetAddress(fury, (short) (REGISTER_BASE_ID + 11), (short) (REGISTER_BASE_ID + 12));
            FuryCodecSupport.registerInetSocketAddress(fury, (short) (REGISTER_BASE_ID + 13));
            fury.register(EventDispatchMode.class, (short) (REGISTER_BASE_ID + 14));
        }
    }

    static final class FuryRemotingCodec implements RemotingCodec {
        private static final long serialVersionUID = 2863199051413105376L;
        final List<String> allowedPrefixes;
        transient volatile FastThreadLocal<Fury> furyLocal;
        transient volatile org.rx.io.FurySupport.FuryPool furyPool;

        FuryRemotingCodec(List<String> allowedPrefixes) {
            this.allowedPrefixes = allowedPrefixes;
        }

        @Override
        public void warmUp() {
            org.rx.io.FurySupport.FuryPool pool = furyPool();
            Fury f = pool.borrow();
            pool.release(f);
        }

        @Override
        public ByteBuf encode(ByteBufAllocator allocator, Object packet) throws Exception {
            ByteBuf payload = allocator.ioBuffer();
            boolean success = false;
            try {
                payload.writeShort(FRAME_MAGIC);
                payload.writeByte(FRAME_VERSION);
                payload.writeByte(CODEC_ID_FURY);
                int lengthIndex = payload.writerIndex();
                payload.writeInt(0);
                int payloadStart = payload.writerIndex();
                org.rx.io.FurySupport.FuryPool pool = furyPool();
                Fury fury = pool.borrow();
                try {
                    try (ByteBufOutputStream stream = new ByteBufOutputStream(payload)) {
                        fury.serializeJavaObjectAndClass(stream, packet);
                    }
                } finally {
                    pool.release(fury);
                }
                payload.setInt(lengthIndex, payload.writerIndex() - payloadStart);
                success = true;
                return payload;
            } finally {
                if (!success) {
                    payload.release();
                }
            }
        }

        @Override
        public Object decode(ByteBuf payload) {
            if (payload.readableBytes() < 8) {
                throw new InvalidException("Fury frame too short {}", payload.readableBytes());
            }

            short magic = payload.readShort();
            int version = payload.readUnsignedByte();
            int codecId = payload.readUnsignedByte();
            int payloadLength = payload.readInt();
            if (magic != FRAME_MAGIC) {
                throw new InvalidException("Fury frame magic mismatch {}", Integer.toHexString(magic & 0xFFFF));
            }
            if (version != FRAME_VERSION) {
                throw new InvalidException("Fury frame version mismatch {}", version);
            }
            if (codecId != CODEC_ID_FURY) {
                throw new InvalidException("Fury frame codec mismatch {}", codecId);
            }
            if (payloadLength < 0 || payloadLength != payload.readableBytes()) {
                throw new InvalidException("Fury frame payload length mismatch payload={} actual={}", payloadLength, payload.readableBytes());
            }

            org.rx.io.FurySupport.FuryPool pool = furyPool();
            Fury fury = pool.borrow();
            try {
                return fury.deserializeJavaObjectAndClass(toMemoryBuffer(payload, payloadLength));
            } finally {
                pool.release(fury);
                payload.skipBytes(payloadLength);
            }
        }

        org.rx.io.FurySupport.FuryPool furyPool() {
            org.rx.io.FurySupport.FuryPool pool = furyPool;
            if (pool != null) {
                return pool;
            }
            synchronized (this) {
                pool = furyPool;
                if (pool == null) {
                    final FuryRemotingSupport support = new FuryRemotingSupport(allowedPrefixes);
                    pool = FuryCodecSupport.sharedFuryPool(FuryRemotingCodecFactory.class, "remoting-core",
                            allowedPrefixes, support::registerTypes);
                    furyPool = pool;
                }
            }
            return pool;
        }

        Fury fury() {
            FastThreadLocal<Fury> local = furyLocal;
            if (local != null) {
                return local.get();
            }
            synchronized (this) {
                local = furyLocal;
                if (local == null) {
                    final FuryRemotingSupport support = new FuryRemotingSupport(allowedPrefixes);
                    local = FuryCodecSupport.sharedFuryLocal(FuryRemotingCodecFactory.class, "remoting-core",
                            allowedPrefixes, support::registerTypes);
                    furyLocal = local;
                }
            }
            return local.get();
        }

        MemoryBuffer toMemoryBuffer(ByteBuf frame, int payloadLength) {
            return FuryCodecSupport.toMemoryBuffer(frame, frame.readerIndex(), payloadLength);
        }
    }
}
