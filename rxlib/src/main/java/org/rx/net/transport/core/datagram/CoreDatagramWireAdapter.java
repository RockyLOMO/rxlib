package org.rx.net.transport.core.datagram;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import org.rx.net.transport.core.multiplex.MultiplexTransportSession;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;

import java.util.function.Consumer;

/**
 * Composes {@link CoreDatagramCodec} (adaptive LZ4 fast compression) and {@link CoreDatagramFragmenter}
 * (budget-tracked UDP/TCP fragmentation &amp; reassembly) for Transport Core native datagrams (T05).
 *
 * <p>Pipeline:
 * <ul>
 *   <li>TX: {@code appDatagram -> CoreDatagramCodec.encode (LZ4 or raw) -> single unit if <= maxUnitPayload, else CoreDatagramFragmenter.fragment}</li>
 *   <li>RX: {@code unit -> if fragment, CoreDatagramFragmenter.accept -> CoreDatagramCodec.decode -> appDatagram}</li>
 * </ul>
 * Supports full 1B..65507B opaque datagrams over both UDP (bounded by negotiated MTU) and TCP fallback
 * (bounded by MAX_TCP_FRAME).</p>
 */
public final class CoreDatagramWireAdapter implements MultiplexTransportSession.DatagramWireAdapter, AutoCloseable {
    private final ByteBufAllocator alloc;
    private final CoreDatagramCodec codec;
    private final CoreDatagramFragmenter fragmenter;
    private final int maxDatagramBytes;

    public CoreDatagramWireAdapter(ByteBufAllocator alloc,
                                   RecoveryMemoryBudget.Slice memorySlice,
                                   boolean compressionEnabled) {
        this(alloc, memorySlice, compressionEnabled, CoreDatagramCodec.MAX_DATAGRAM_BYTES);
    }

    public CoreDatagramWireAdapter(ByteBufAllocator alloc,
                                   RecoveryMemoryBudget.Slice memorySlice,
                                   boolean compressionEnabled,
                                   int maxDatagramBytes) {
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
        this.codec = new CoreDatagramCodec(compressionEnabled);
        this.fragmenter = new CoreDatagramFragmenter(memorySlice);
        this.maxDatagramBytes = Math.min(CoreDatagramCodec.MAX_DATAGRAM_BYTES, Math.max(64, maxDatagramBytes));
    }

    public CoreDatagramCodec codec() {
        return codec;
    }

    public CoreDatagramFragmenter fragmenter() {
        return fragmenter;
    }

    @Override
    public void encodeForUdp(ByteBuf appDatagram, int maxUnitPayload, Consumer<ByteBuf> unitConsumer) {
        encodeInternal(appDatagram, maxUnitPayload, unitConsumer);
    }

    @Override
    public void decodeFromUdp(ByteBuf wireUnit, Consumer<ByteBuf> appConsumer) {
        decodeInternal(wireUnit, appConsumer);
    }

    @Override
    public void encodeForTcp(ByteBuf appDatagram, int maxTcpFramePayload, Consumer<ByteBuf> unitConsumer) {
        encodeInternal(appDatagram, maxTcpFramePayload, unitConsumer);
    }

    @Override
    public void decodeFromTcp(ByteBuf wireUnit, Consumer<ByteBuf> appConsumer) {
        decodeInternal(wireUnit, appConsumer);
    }

    private void encodeInternal(ByteBuf appDatagram, int maxUnitPayload, Consumer<ByteBuf> unitConsumer) {
        if (appDatagram == null || !appDatagram.isReadable() || appDatagram.readableBytes() > maxDatagramBytes) {
            return;
        }
        ByteBuf encoded = codec.encode(alloc, appDatagram, System.nanoTime());
        if (encoded.readableBytes() <= maxUnitPayload) {
            unitConsumer.accept(encoded);
            return;
        }
        try {
            fragmenter.fragment(alloc, encoded, maxUnitPayload, (frag, last) -> unitConsumer.accept(frag));
        } finally {
            encoded.release();
        }
    }

    private void decodeInternal(ByteBuf wireUnit, Consumer<ByteBuf> appConsumer) {
        if (wireUnit == null || !wireUnit.isReadable()) {
            return;
        }
        ByteBuf whole;
        if (CoreDatagramFragmenter.isFragment(wireUnit)) {
            whole = fragmenter.accept(wireUnit.retain(), alloc, System.nanoTime());
            if (whole == null) {
                return;
            }
        } else {
            whole = wireUnit.retain();
        }
        ByteBuf decoded = codec.decode(alloc, whole, maxDatagramBytes);
        if (decoded != null) {
            appConsumer.accept(decoded);
        }
    }

    public void expire() {
        fragmenter.expire(System.nanoTime());
    }

    public long nextDelayMillis() {
        return fragmenter.nextDelayMillis(System.nanoTime());
    }

    @Override
    public void close() {
        fragmenter.close();
    }
}
