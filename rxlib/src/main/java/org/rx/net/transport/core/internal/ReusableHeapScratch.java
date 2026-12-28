package org.rx.net.transport.core.internal;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.buffer.UnpooledHeapByteBuf;

/**
 * Single-EventLoop reusable heap {@link ByteBuf} scratch holder shared by {@code KcpCore} and
 * {@code FecGroupEncoder}.
 *
 * <p>Eliminates per-packet {@code PoolArena.allocate/free}, {@code LongAdder} contention, and
 * Direct-to-Heap copies on synchronous outbound pipelines while exposing {@code hasArray() == true}
 * so {@link SessionPacketEnvelope} hits its zero-copy {@code useTagHeadroom} AEAD path. If a caller
 * retains the returned buffer past the callback ({@code refCnt > 1}), the next borrow allocates a
 * fresh buffer without aliasing or corrupting retained data.</p>
 */
public final class ReusableHeapScratch {
    private static final class ScratchBuf extends UnpooledHeapByteBuf {
        private ReusableHeapScratch owner;

        ScratchBuf(int initialCapacity, ReusableHeapScratch owner) {
            super(UnpooledByteBufAllocator.DEFAULT, initialCapacity, Integer.MAX_VALUE);
            this.owner = owner;
        }

        @Override
        protected void deallocate() {
            ReusableHeapScratch o = this.owner;
            if (o != null && !o.closed && o.cached == null) {
                setRefCnt(1);
                clear();
                o.cached = this;
                return;
            }
            this.owner = null;
            super.deallocate();
        }
    }

    private ScratchBuf cached;
    private boolean closed;

    /**
     * Borrows a heap {@link ByteBuf} of at least {@code minCapacity} bytes with {@code readerIndex} and
     * {@code writerIndex} initialized to {@code headroom} and {@code refCnt() == 1}.
     */
    public ByteBuf borrow(int minCapacity, int headroom) {
        int cap = Math.max(headroom, minCapacity);
        ScratchBuf buf = cached;
        if (buf != null) {
            cached = null;
            if (buf.capacity() >= cap) {
                buf.setIndex(headroom, headroom);
                return buf;
            }
            buf.owner = null;
            buf.release();
        }
        ScratchBuf fresh = new ScratchBuf(cap, closed ? null : this);
        if (headroom > 0) {
            fresh.setIndex(headroom, headroom);
        }
        return fresh;
    }

    /**
     * Releases any parked scratch buffer permanently (call on owner close/release).
     */
    public void close() {
        closed = true;
        ScratchBuf buf = cached;
        if (buf != null) {
            cached = null;
            buf.owner = null;
            buf.release();
        }
    }
}
