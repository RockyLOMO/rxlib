package org.rx.net.transport.core.fec;

import io.netty.buffer.ByteBuf;

import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * Common event-loop-confined FEC / packet replication interface shared by KCP reliable streams
 * and native unreliable UDP datagrams (each stream/datagram lane uses its own independent instance
 * so streams never head-of-line block each other).
 */
public interface FecEngine extends AutoCloseable {
    /**
     * Maximum extra bytes added by this engine's wire framing on top of payload length.
     */
    int maxOverheadBytes();

    /**
     * Encodes an outbound payload. Input {@code payload} is borrowed (caller retains ownership).
     * Every {@link ByteBuf} passed to {@code wireOut} transfers ownership to the sink.
     *
     * @param payload   application or KCP datagram bytes
     * @param bypassFec when {@code true} (e.g. ACK-only / control), emit immediately without grouping
     * @param wireOut   sink receiving encoded wire packet(s)
     */
    void encode(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut);

    /** Reserves outer prefix bytes before this engine's own wire header (e.g. RXU4 4-byte stream/flow tag). */
    default void setWireHeadroom(int wireHeadroom) {
    }

    /** Total prefix to reserve before KCP output, including any outer framing space. */
    default int kcpHeadroomBytes() {
        return 0;
    }

    /**
     * Like {@link #encode}, but the caller grants exclusive use of the reserved FEC prefix.
     * Payload indices and ownership stay with the caller. A queued wire view may share its
     * storage, so the caller must not reuse the bytes after handing off the packet.
     */
    default void encodeKcp(ByteBuf payload, boolean bypassFec, Consumer<ByteBuf> wireOut) {
        encode(payload, bypassFec, wireOut);
    }

    /**
     * Decodes an inbound authenticated wire packet. Input {@code wirePacket} is borrowed.
     * Delivers systematic / recovered payloads to {@code appOut} and optional FEC feedback packets
     * to {@code controlOut} (each sink takes ownership of its delivered {@link ByteBuf}).
     */
    void decode(ByteBuf wirePacket, Consumer<ByteBuf> appOut, Consumer<ByteBuf> controlOut);

    /**
     * Processes a control/feedback frame delivered via the FEC control channel (borrowed buffer).
     */
    default void onControl(ByteBuf controlPacket, Consumer<ByteBuf> wireOut) {
        decode(controlPacket, ByteBuf::release, wireOut);
    }

    /**
     * Advances group flush deadlines and receiver expiry timers.
     */
    void tick(long nowMillis, Consumer<ByteBuf> wireOut);

    /**
     * Advances group flush deadlines and receiver expiry timers, emitting receiver-side feedback on {@code controlOut}.
     */
    default void tick(long nowMillis, Consumer<ByteBuf> wireOut, Consumer<ByteBuf> controlOut) {
        tick(nowMillis, wireOut);
    }

    /**
     * Updates carrier writability hint (used by replication/adaptive FEC to suppress extra copies under backpressure).
     */
    default void setWritable(boolean writable) {
    }

    /**
     * Optional pre-flight parity admission gate queried before computing/sealing stream-lane parity shards
     * (prevents wasting RS encode and AEAD seal CPU when the carrier pacing queue would shed parity).
     */
    default void setParityAcceptGate(IntPredicate gate) {
    }

    /**
     * Returns {@code true} if an emitted FEC wire payload is a parity shard or redundant extra copy
     * (used by carrier pacing for exact outer-wire accounting and priority lanes).
     */
    default boolean isParityOrExtraCopy(ByteBuf wirePayload) {
        return false;
    }

    /**
     * Returns milliseconds until next required {@link #tick(long, Consumer)}, or {@code -1} when idle.
     */
    long nextDelayMillis(long nowMillis);

    /**
     * Updates maximum allowed inner payload size (for MTU validation on decode).
     */
    default void updateMaxPayloadBytes(int maxPayloadBytes) {
    }

    /**
     * Drops in-flight encode/decode groups when switching transport epochs (isolates epochs).
     */
    void resetEpoch();

    /**
     * Current memory footprint held by encode/decode group buffers (for RecoveryMemoryBudget).
     */
    default long bufferedBytes() {
        return 0L;
    }

    FecStats stats();

    @Override
    void close();
}
