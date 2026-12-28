package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;
import org.rx.diagnostic.DiagnosticMetrics;
import org.rx.net.transport.core.stream.RecoveryMemoryBudget;
import org.rx.net.transport.core.stream.SendBudget;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

/**
 * Unified single-EventLoop carrier wire pacing scheduler at the final UDP exit (Item 07 & T06).
 *
 * <p>All sealed outer UDP packets — KCP data/retransmits, RS/XOR parity, replication copies,
 * native UDP datagrams, and control/ACK/probe/switch frames — pass through one scheduler so actual
 * sealed outer wire bytes are paced and accounted cleanly without double-charging:</p>
 * <ul>
 *   <li>{@link Lane#CONTROL}: ACK, WASK/WINS, probes, switch control, NAT rebind, FEC control, health advisories.
 *       Uses dedicated rate-bounded control allowance and control-plane memory reserve; critical switch control
 *       frames are NEVER silently evicted by non-critical control overflow.</li>
 *   <li>{@link Lane#INTERACTIVE}: game first copies / low-latency datagrams. Sent ahead of bulk; bounded TTL
 *       expires stale unreliable packets cleanly.</li>
 *   <li>{@link Lane#BULK}: KCP stream data, retransmits, RS/XOR parity, non-game datagrams. Smoothly paced
 *       by {@link SendBudget} and strictly bounded by {@link RecoveryMemoryBudget.Slice} (T06). Reliable KCP
 *       bulk emission is gated BEFORE KCP advances segment state via {@link #canAcceptReliable(int, long)}.</li>
 * </ul>
 */
public final class UdpPacingScheduler implements AutoCloseable {
    public enum Lane {
        CONTROL,
        INTERACTIVE,
        BULK
    }

    public enum WireKind {
        CONTROL,
        INTERACTIVE,
        BULK_DATA,
        PARITY_OR_COPY,
        CONTROL_COPY
    }

    private static final int MAX_CONTROL_QUEUE = 256;
    private static final int MAX_INTERACTIVE_QUEUE = 256;
    private static final int MAX_BULK_SOFT_PACKETS = 512;
    private static final int MAX_BULK_HARD_PACKETS = 1024;
    private static final int MAX_BULK_HARD_BYTES = 2 * 1024 * 1024;

    private static final class QueuedPacket {
        final ByteBuf sealed;
        final WireKind kind;
        final long enqueuedMillis;
        final int ttlMillis; // <= 0 means reliable (NEVER TTL-expired or silently dropped!)
        final int reservedBytes;
        final boolean controlReserved;
        final boolean criticalControl;

        QueuedPacket(ByteBuf sealed, WireKind kind, long enqueuedMillis, int ttlMillis,
                     int reservedBytes, boolean controlReserved, boolean criticalControl) {
            this.sealed = sealed;
            this.kind = kind;
            this.enqueuedMillis = enqueuedMillis;
            this.ttlMillis = ttlMillis;
            this.reservedBytes = reservedBytes;
            this.controlReserved = controlReserved;
            this.criticalControl = criticalControl;
        }
    }

    private final UdpPath udpPath;
    private final SendBudget sendBudget;
    private final RecoveryMemoryBudget.Slice memorySlice;

    private final Deque<QueuedPacket> controlQueue = new ArrayDeque<>();
    private final Deque<QueuedPacket> interactiveQueue = new ArrayDeque<>();
    private final Deque<QueuedPacket> bulkQueue = new ArrayDeque<>();

    private int controlQueuedBytes;
    private int interactiveQueuedBytes;
    private int bulkQueuedBytes;
    private int bulkParityQueuedBytes;

    // P01: Atomic single-EventLoop reservation held between KCP pre-flight gate and submit(BULK_DATA).
    private int reservedReliableBytes;
    private int reservedReliablePackets;
    private int reservedReliableSliceBytes;

    private long sentControlPackets;
    private long sentInteractivePackets;
    private long sentBulkPackets;
    private long sentWireBytes;
    private long expiredInteractiveDrops;
    private long shedParityDrops;
    private long budgetRejectedDrops;
    private long reliableRejectedDrops;
    private long sendNowRejectedDrops;
    private long pacedBulkEnqueues;
    private long drainCalls;
    private long fastPathSends;
    private long bulkQueueDwellSamples;
    private long bulkQueueDwellSumMillis;
    private long maxBulkQueueDwellMillis;
    private final long[] burstCounts = DiagnosticMetrics.isEnabled() ? new long[5] : null;
    private long burstMillis;
    private long burstBytes;
    private boolean draining;
    private boolean closed;

    public UdpPacingScheduler(UdpPath udpPath, SendBudget sendBudget) {
        this(udpPath, sendBudget, null);
    }

    public UdpPacingScheduler(UdpPath udpPath, SendBudget sendBudget, RecoveryMemoryBudget.Slice memorySlice) {
        this.udpPath = udpPath;
        this.sendBudget = sendBudget;
        this.memorySlice = memorySlice;
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    private long computeDwellCapBytes() {
        // R4.10: Keep 40ms dwell at <=1 MiB/s (256-512 KiB/s -> 10-20 KiB), tighten to 20ms at >1 MiB/s (up to 192 KiB)
        // so high-rate WAN flows avoid 40ms RTO theft while high-BDP links (8+ MiB/s) retain >=2 KCP ticks of headroom.
        long rate = sendBudget.rateBytesPerSec();
        long dwellMs = rate <= 1024L * 1024L ? 40L : 20L;
        return Math.max(4L * 1024L, Math.min(192L * 1024L, (rate * dwellMs) / 1000L));
    }

    private long parityHeadroomBytes() {
        return Math.min(32L * 1024L, Math.max(4L * 1024L, computeDwellCapBytes() / 4L));
    }

    /**
     * Pre-flight check used by FEC encoders and {@link #submit} so optional parity is skipped BEFORE
     * spending RS matrix-multiply and AEAD seal CPU when the bulk pacing queue or memory slice is saturated.
     */
    public boolean canAcceptParity(int estimatedWireBytes) {
        if (closed || !udpPath.isActive()) {
            return false;
        }
        int need = Math.max(1, estimatedWireBytes);
        long parityQueueLimit = computeDwellCapBytes() + parityHeadroomBytes();
        if (bulkQueue.size() + reservedReliablePackets >= MAX_BULK_SOFT_PACKETS
                || (long) bulkQueuedBytes + reservedReliableBytes + need > parityQueueLimit) {
            return false;
        }
        return memorySlice == null
                || memorySlice.remainingBytes() >= Math.max((long) need + 16384L, (long) need * 2L);
    }

    /**
     * Read-only pre-flight check (compatible with legacy callers/tests).
     */
    public boolean canAcceptReliable(int estimatedWireBytes, long nowMillis) {
        if (closed || !udpPath.isActive()) {
            return false;
        }
        int need = Math.max(1, estimatedWireBytes);
        boolean writable = udpPath.isWritable();
        if (writable && controlQueue.isEmpty() && interactiveQueue.isEmpty() && bulkQueue.isEmpty()
                && reservedReliablePackets == 0 && sendBudget.availableBulkBytes(nowMillis) >= need) {
            return true;
        }
        return reliableShortfall(need, writable) <= 0 && (memorySlice == null || memorySlice.canReserve(need));
    }

    private long reliableShortfall(int need, boolean writable) {
        int packets = bulkQueue.size() + reservedReliablePackets;
        long cap = packets >= 3 ? computeDwellCapBytes() : MAX_BULK_HARD_BYTES;
        long reliableBytes = (long) (bulkQueuedBytes - bulkParityQueuedBytes) + reservedReliableBytes + need;
        long totalCap = packets >= 3 ? (cap + parityHeadroomBytes()) : MAX_BULK_HARD_BYTES;
        long totalBytes = (long) bulkQueuedBytes + reservedReliableBytes + need;
        int limit = writable ? MAX_BULK_HARD_PACKETS : MAX_BULK_SOFT_PACKETS;
        return Math.max(Math.max(reliableBytes - cap, totalBytes - totalCap), packets >= limit ? 1L : 0L);
    }

    /**
     * P01b: Atomic single-EventLoop reservation checked by KCP BEFORE advancing segment {@code xmit / ts / resendts}.
     * Pre-reserves queue/memory budget (reclaiming queued optional parity if needed) so subsequent
     * {@link #submit(Lane, WireKind, ByteBuf, int, long, boolean)} for {@link WireKind#BULK_DATA} never silently drops.
     * Caller MUST invoke {@link #releaseUnspentReliableReservations()} in a {@code finally} block after KCP emit.
     */
    public boolean tryReserveReliable(int estimatedWireBytes, long nowMillis) {
        if (closed || !udpPath.isActive()) {
            return false;
        }
        int need = Math.max(1, estimatedWireBytes);
        boolean writable = udpPath.isWritable();
        if (writable && controlQueue.isEmpty() && interactiveQueue.isEmpty() && bulkQueue.isEmpty()
                && reservedReliablePackets == 0 && sendBudget.availableBulkBytes(nowMillis) >= need) {
            reservedReliablePackets = 1;
            reservedReliableBytes = need;
            return true;
        }
        long shortfall = reliableShortfall(need, writable);
        if (shortfall > 0) {
            shedQueuedOptionalBulk(shortfall);
            if (reliableShortfall(need, writable) > 0) {
                return false;
            }
        }
        if (!reserveBulkBytes(need, false)) {
            return false;
        }
        reservedReliablePackets++;
        reservedReliableBytes += need;
        if (memorySlice != null) {
            reservedReliableSliceBytes += need;
        }
        return true;
    }

    /**
     * Refunds any unused single-EventLoop reliable reservation (e.g. when KCP coalesced segments or skipped output).
     */
    public void releaseUnspentReliableReservations() {
        if (reservedReliableSliceBytes > 0 && memorySlice != null) {
            memorySlice.release(reservedReliableSliceBytes);
        }
        reservedReliableBytes = 0;
        reservedReliablePackets = 0;
        reservedReliableSliceBytes = 0;
    }

    /** Check before sealing an optional copy. Submit rechecks in case UDP writability changed. */
    public boolean canSendControlCopy(int wireBytes, long nowMillis) {
        return !closed && canSendControlNow(wireBytes, nowMillis, true);
    }

    private boolean canSendControlNow(int wireBytes, long nowMillis, boolean copy) {
        return controlQueue.isEmpty() && udpPath.isActive() && udpPath.isWritable()
                && (copy ? sendBudget.hasControlTokens(wireBytes, nowMillis)
                         : sendBudget.canSendControl(wireBytes, nowMillis));
    }

    /**
     * Submits a sealed outer UDP packet (ownership of {@code sealedPacket} transfers to this scheduler).
     *
     * @return {@code true} if transmitted immediately or accepted into queue; {@code false} if shed/rejected
     * (in which case {@code sealedPacket} has already been released cleanly).
     */
    public boolean submit(Lane lane, WireKind kind, ByteBuf sealedPacket, int ttlMillis, long nowMillis) {
        return submit(lane, kind, sealedPacket, ttlMillis, nowMillis, false);
    }

    /**
     * Submits a sealed outer UDP packet with explicit {@code criticalControl} protection
     * (e.g. switch state-machine frames that must never be evicted by non-critical control overflow).
     */
    public boolean submit(Lane lane, WireKind kind, ByteBuf sealedPacket, int ttlMillis,
                          long nowMillis, boolean criticalControl) {
        if (closed || sealedPacket == null) {
            if (sealedPacket != null) {
                sealedPacket.release();
            }
            return false;
        }
        int wireBytes = sealedPacket.readableBytes();

        if (lane == Lane.CONTROL) {
            boolean copy = kind == WireKind.CONTROL_COPY;
            if (canSendControlNow(wireBytes, nowMillis, copy)) {
                boolean sent = sendNow(Lane.CONTROL, WireKind.CONTROL, sealedPacket, wireBytes, nowMillis);
                if (sent) {
                    fastPathSends++;
                } else {
                    sendNowRejectedDrops++;
                }
                return sent;
            }
            if (copy) {
                sealedPacket.release();
                return false;
            }
            if (controlQueue.size() >= MAX_CONTROL_QUEUE) {
                if (!evictOldestNonCriticalControl()) {
                    sealedPacket.release();
                    budgetRejectedDrops++;
                    return false;
                }
            }
            if (!reserveQueueBytes(wireBytes, true)) {
                if (criticalControl && evictOldestNonCriticalControl() && reserveQueueBytes(wireBytes, true)) {
                    // Reclaimed space from non-critical control frame
                } else {
                    sealedPacket.release();
                    budgetRejectedDrops++;
                    return false;
                }
            }
            controlQueue.addLast(new QueuedPacket(sealedPacket, WireKind.CONTROL, nowMillis, 0,
                    wireBytes, true, criticalControl));
            controlQueuedBytes += wireBytes;
            return true;
        }

        boolean udpWritable = udpPath.isActive() && udpPath.isWritable();
        if (lane == Lane.INTERACTIVE) {
            pruneExpired(interactiveQueue, true, nowMillis);
            if (udpWritable && controlQueue.isEmpty() && interactiveQueue.isEmpty()
                    && interactiveDelay(kind, wireBytes, nowMillis) == 0L) {
                return sendNow(Lane.INTERACTIVE, kind, sealedPacket, wireBytes, nowMillis);
            }
            // A blocked optional copy must not queue in front of the next original.
            if (kind == WireKind.PARITY_OR_COPY) {
                sealedPacket.release();
                shedParityDrops++;
                return false;
            }
            if (interactiveQueue.size() >= MAX_INTERACTIVE_QUEUE) {
                QueuedPacket oldest = interactiveQueue.pollFirst();
                if (oldest != null) {
                    interactiveQueuedBytes -= oldest.sealed.readableBytes();
                    releaseQueuedPacket(oldest);
                    expiredInteractiveDrops++;
                }
            }
            if (!reserveQueueBytes(wireBytes, false)) {
                sealedPacket.release();
                budgetRejectedDrops++;
                return false;
            }
            interactiveQueue.addLast(new QueuedPacket(sealedPacket, kind, nowMillis, ttlMillis,
                    wireBytes, false, false));
            interactiveQueuedBytes += wireBytes;
            return true;
        }

        // Lane.BULK: consume pre-reservation for reliable BULK_DATA (P01b)
        int preReservedSlice = 0;
        boolean hasPreReservation = false;
        if (kind == WireKind.BULK_DATA && reservedReliablePackets > 0) {
            hasPreReservation = true;
            if (reservedReliablePackets == 1) {
                preReservedSlice = reservedReliableSliceBytes;
                reservedReliablePackets = 0;
                reservedReliableBytes = 0;
                reservedReliableSliceBytes = 0;
            } else {
                int takeBytes = Math.min(reservedReliableBytes, wireBytes);
                preReservedSlice = Math.min(reservedReliableSliceBytes, wireBytes);
                reservedReliablePackets--;
                reservedReliableBytes -= takeBytes;
                reservedReliableSliceBytes -= preReservedSlice;
            }
        }

        // Fast path when all queues empty, UDP socket writable, and tokens available right now (zero allocation!)
        if (udpWritable && controlQueue.isEmpty() && interactiveQueue.isEmpty() && bulkQueue.isEmpty()) {
            int avail = sendBudget.availableBulkBytes(nowMillis);
            if (avail >= wireBytes) {
                if (preReservedSlice > 0 && memorySlice != null) {
                    memorySlice.release(preReservedSlice);
                }
                boolean sent = sendNow(Lane.BULK, kind, sealedPacket, wireBytes, nowMillis);
                if (sent) {
                    fastPathSends++;
                    return true;
                }
                sendNowRejectedDrops++;
                if (kind == WireKind.BULK_DATA) {
                    reliableRejectedDrops++;
                }
                return false;
            }
        }

        boolean droppable = (kind == WireKind.PARITY_OR_COPY || ttlMillis > 0);
        // P01c: Proactive optional parity shedding aligned with canAcceptParity() so accepted parity fits cleanly
        // inside the dedicated parity cushion without being evicted 1us later by the next reliable BULK_DATA packet.
        if (kind == WireKind.PARITY_OR_COPY && !canAcceptParity(wireBytes)) {
            sealedPacket.release();
            shedParityDrops++;
            return false;
        }
        long hardShortfall = (long) bulkQueuedBytes + wireBytes - MAX_BULK_HARD_BYTES;
        if (bulkQueue.size() >= MAX_BULK_HARD_PACKETS || hardShortfall > 0) {
            if (droppable) {
                sealedPacket.release();
                if (kind == WireKind.PARITY_OR_COPY) {
                    shedParityDrops++;
                } else {
                    expiredInteractiveDrops++;
                }
                return false;
            }
            // Try shedding queued optional parity/TTL packets to make room for already-emitted reliable data.
            if (!shedQueuedOptionalBulk(Math.max(1L, hardShortfall))) {
                if (preReservedSlice > 0 && memorySlice != null) {
                    memorySlice.release(preReservedSlice);
                }
                sealedPacket.release();
                budgetRejectedDrops++;
                reliableRejectedDrops++;
                return false;
            }
        }
        int deltaSlice = wireBytes - preReservedSlice;
        if (deltaSlice > 0 && !reserveBulkBytes(deltaSlice, droppable)) {
            if (preReservedSlice > 0) {
                memorySlice.release(preReservedSlice);
            }
            sealedPacket.release();
            if (kind == WireKind.PARITY_OR_COPY) {
                shedParityDrops++;
            } else {
                budgetRejectedDrops++;
                if (kind == WireKind.BULK_DATA) {
                    reliableRejectedDrops++;
                }
            }
            return false;
        } else if (deltaSlice < 0 && memorySlice != null) {
            memorySlice.release(-deltaSlice);
        }
        pacedBulkEnqueues++;
        bulkQueue.addLast(new QueuedPacket(sealedPacket, kind, nowMillis, ttlMillis, wireBytes, false, false));
        bulkQueuedBytes += wireBytes;
        if (kind == WireKind.PARITY_OR_COPY) {
            bulkParityQueuedBytes += wireBytes;
        }
        return true;
    }

    public boolean isDraining() {
        return draining;
    }

    /**
     * Drains due packets strictly in priority order: {@code CONTROL} -> {@code INTERACTIVE} -> {@code BULK}.
     * Pauses cleanly when {@link UdpPath#isWritable()} is false (resumed on writability callback).
     */
    public void drain(long nowMillis) {
        if (closed) {
            return;
        }
        drainCalls++;
        sendBudget.refill(nowMillis);
        // Expire stale datagrams and optional bulk packets even while the carrier is unwritable.
        pruneExpired(interactiveQueue, true, nowMillis);
        pruneExpired(bulkQueue, false, nowMillis);

        if (!udpPath.isActive() || !udpPath.isWritable()) {
            return;
        }

        long before = sentWireBytes;
        boolean prevDraining = draining;
        draining = true;
        try {
            // 1. Give control frames first use of their dedicated allowance.
            drainLane(Lane.CONTROL, controlQueue, nowMillis);
            // 2. Send interactive traffic ahead of bulk. Only originals may borrow up to one MTU of bulk tokens.
            drainLane(Lane.INTERACTIVE, interactiveQueue, nowMillis);
            // 3. Pace bulk packets with the remaining SendBudget tokens, charging the full sealed wire size.
            drainLane(Lane.BULK, bulkQueue, nowMillis);
        } finally {
            draining = prevDraining;
            if (sentWireBytes != before && !draining) {
                udpPath.flushUdp();
            }
        }
    }

    private void drainLane(Lane lane, Deque<QueuedPacket> queue, long nowMillis) {
        while (!queue.isEmpty() && udpPath.isActive() && udpPath.isWritable()) {
            QueuedPacket head = queue.peekFirst();
            int len = head.sealed.readableBytes();
            if (lane == Lane.CONTROL) {
                if (!sendBudget.canSendControl(len, nowMillis)) {
                    break;
                }
                controlQueuedBytes -= len;
            } else if (lane == Lane.INTERACTIVE) {
                if (interactiveDelay(head.kind, len, nowMillis) > 0L) {
                    break;
                }
                interactiveQueuedBytes -= len;
            } else {
                if (sendBudget.availableBulkBytes(nowMillis) < len) {
                    break;
                }
                bulkQueuedBytes -= len;
                if (head.kind == WireKind.PARITY_OR_COPY) {
                    bulkParityQueuedBytes -= len;
                }
                long dwell = Math.max(0L, nowMillis - head.enqueuedMillis);
                bulkQueueDwellSamples++;
                bulkQueueDwellSumMillis += dwell;
                maxBulkQueueDwellMillis = Math.max(maxBulkQueueDwellMillis, dwell);
            }
            queue.pollFirst();
            releaseReservationOnly(head);
            if (!sendNow(lane, head.kind, head.sealed, len, nowMillis)) {
                sendNowRejectedDrops++;
                if (head.kind == WireKind.BULK_DATA) {
                    reliableRejectedDrops++;
                }
            }
            if (lane != Lane.CONTROL) {
                // A newly exposed head may already be past its TTL. Reliable bulk packets have no expiry.
                pruneExpired(queue, lane == Lane.INTERACTIVE, nowMillis);
            }
        }
    }

    private boolean evictOldestNonCriticalControl() {
        Iterator<QueuedPacket> it = controlQueue.iterator();
        while (it.hasNext()) {
            QueuedPacket q = it.next();
            if (!q.criticalControl) {
                it.remove();
                controlQueuedBytes -= q.sealed.readableBytes();
                releaseQueuedPacket(q);
                return true;
            }
        }
        return false;
    }

    private boolean reserveBulkBytes(int bytes, boolean droppable) {
        if (memorySlice == null || memorySlice.tryReserve(bytes)) {
            return true;
        }
        // The parent slice can change concurrently. Reclaim just the deficit, then retry atomically.
        return !droppable && shedQueuedOptionalBulk(bytes - memorySlice.remainingBytes())
                && memorySlice.tryReserve(bytes);
    }

    private boolean shedQueuedOptionalBulk(long neededBytes) {
        int reclaimed = 0;
        Iterator<QueuedPacket> it = bulkQueue.iterator();
        while (it.hasNext() && reclaimed < neededBytes) {
            QueuedPacket q = it.next();
            if (q.kind == WireKind.PARITY_OR_COPY || q.ttlMillis > 0) {
                it.remove();
                int len = q.sealed.readableBytes();
                bulkQueuedBytes -= len;
                if (q.kind == WireKind.PARITY_OR_COPY) {
                    bulkParityQueuedBytes -= len;
                }
                reclaimed += len;
                releaseQueuedPacket(q);
                if (q.kind == WireKind.PARITY_OR_COPY) {
                    shedParityDrops++;
                } else {
                    expiredInteractiveDrops++;
                }
            }
        }
        return reclaimed >= neededBytes;
    }

    private boolean reserveQueueBytes(int bytes, boolean control) {
        if (memorySlice == null || bytes <= 0) {
            return true;
        }
        return control ? memorySlice.tryReserveControl(bytes) : memorySlice.tryReserve(bytes);
    }

    private void releaseReservationOnly(QueuedPacket q) {
        if (memorySlice == null || q.reservedBytes <= 0) {
            return;
        }
        if (q.controlReserved) {
            memorySlice.releaseControl(q.reservedBytes);
        } else {
            memorySlice.release(q.reservedBytes);
        }
    }

    private void releaseQueuedPacket(QueuedPacket q) {
        releaseReservationOnly(q);
        q.sealed.release();
    }

    private long interactiveDelay(WireKind kind, int wireBytes, long nowMillis) {
        int credit = kind == WireKind.INTERACTIVE ? udpPath.wireMtu() : 0;
        return sendBudget.millisUntilBytesAvailable(wireBytes, nowMillis, credit);
    }

    private void pruneExpired(Deque<QueuedPacket> queue, boolean interactive, long nowMillis) {
        while (!queue.isEmpty()) {
            QueuedPacket head = queue.peekFirst();
            if (head.ttlMillis > 0 && (nowMillis - head.enqueuedMillis) > head.ttlMillis) {
                queue.pollFirst();
                int len = head.sealed.readableBytes();
                if (interactive) {
                    interactiveQueuedBytes -= len;
                } else {
                    bulkQueuedBytes -= len;
                    if (head.kind == WireKind.PARITY_OR_COPY) {
                        bulkParityQueuedBytes -= len;
                    }
                }
                releaseQueuedPacket(head);
                expiredInteractiveDrops++;
            } else {
                break;
            }
        }
    }

    private boolean sendNow(Lane lane, WireKind kind, ByteBuf sealed, int wireBytes, long nowMillis) {
        boolean accepted = udpPath.sendUdp(sealed);
        if (!accepted) {
            return false;
        }
        switch (kind) {
            case CONTROL:
                sendBudget.chargeControl(wireBytes, nowMillis);
                break;
            case INTERACTIVE:
                sendBudget.chargeInteractive(wireBytes, nowMillis);
                break;
            case PARITY_OR_COPY:
                sendBudget.chargeParityOrCopy(wireBytes, nowMillis);
                break;
            case BULK_DATA:
            default:
                sendBudget.chargeBulk(wireBytes, nowMillis);
                break;
        }
        if (lane == Lane.CONTROL) {
            sentControlPackets++;
        } else if (lane == Lane.INTERACTIVE) {
            sentInteractivePackets++;
        } else {
            sentBulkPackets++;
        }
        sentWireBytes += wireBytes;
        if (burstCounts != null) {
            if (nowMillis != burstMillis) {
                if (burstBytes > 0) {
                    burstCounts[burstBucket(burstBytes)]++;
                }
                burstMillis = nowMillis;
                burstBytes = 0;
            }
            burstBytes += wireBytes;
        }
        return true;
    }

    private static int burstBucket(long bytes) {
        return bytes <= 8192 ? 0 : bytes <= 16384 ? 1 : bytes <= 32768 ? 2 : bytes <= 65536 ? 3 : 4;
    }

    /** Counts nonempty scheduler milliseconds only, before carrier-specific framing. */
    public void recordDiagnostics(String tags) {
        if (!DiagnosticMetrics.isEnabled()) {
            return;
        }
        DiagnosticMetrics.record("rx.core.udp.control.bytes", sendBudget.totalControlChargedBytes(), tags);
        DiagnosticMetrics.record("rx.core.udp.parity_or_copy.bytes", sendBudget.totalParityChargedBytes(), tags);
        DiagnosticMetrics.record("rx.core.udp.bulk.bytes", sendBudget.totalBulkChargedBytes(), tags);
        DiagnosticMetrics.record("rx.core.udp.interactive.bytes", sendBudget.totalInteractiveChargedBytes(), tags);
        DiagnosticMetrics.record("rx.core.udp.fast_path.count", fastPathSends, tags);
        DiagnosticMetrics.record("rx.core.udp.max_bulk_dwell.ms", maxBulkQueueDwellMillis, tags);
        DiagnosticMetrics.record("rx.core.udp.queued.bytes", queuedBytes(), tags);
        if (burstCounts != null) {
            int current = burstBytes > 0 ? burstBucket(burstBytes) : -1;
            for (int i = 0; i < burstCounts.length; i++) {
                DiagnosticMetrics.record("rx.core.udp.burst.ms", burstCounts[i] + (i == current ? 1 : 0),
                        tags + ",bucket=" + i);
            }
        }
    }

    /**
     * Exact milliseconds until next queued packet can be sent, or {@code -1} when queues are empty
     * (zero idle timer wakeups).
     */
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        if (!udpPath.isWritable()) {
            // Wait for channelWritabilityChanged wakeup, with bounded safety poll only if expired TTL packets exist.
            return (!interactiveQueue.isEmpty() || !bulkQueue.isEmpty()) ? 25L : -1L;
        }
        long min = Long.MAX_VALUE;
        if (!controlQueue.isEmpty()) {
            int len = controlQueue.peekFirst().sealed.readableBytes();
            min = Math.min(min, sendBudget.millisUntilControlAvailable(len, nowMillis));
        }
        if (!interactiveQueue.isEmpty()) {
            QueuedPacket head = interactiveQueue.peekFirst();
            min = Math.min(min, interactiveDelay(head.kind, head.sealed.readableBytes(), nowMillis));
        }
        if (!bulkQueue.isEmpty()) {
            int len = bulkQueue.peekFirst().sealed.readableBytes();
            min = Math.min(min, sendBudget.millisUntilBytesAvailable(len, nowMillis));
        }
        return min == Long.MAX_VALUE ? -1L : Math.max(0L, min);
    }

    public boolean isBulkBackpressured() {
        if (!udpPath.isWritable()) {
            return true;
        }
        double softBytes = Math.max(64.0 * 1024.0, sendBudget.maxBurstBytes() * 4.0);
        if (bulkQueue.size() >= MAX_BULK_SOFT_PACKETS || bulkQueuedBytes >= softBytes) {
            return true;
        }
        return memorySlice != null && memorySlice.remainingBytes() < 8192L;
    }

    public int queuedPacketCount() {
        return controlQueue.size() + interactiveQueue.size() + bulkQueue.size();
    }

    public int queuedBytes() {
        return controlQueuedBytes + interactiveQueuedBytes + bulkQueuedBytes;
    }

    public long sentControlPackets() {
        return sentControlPackets;
    }

    public long sentInteractivePackets() {
        return sentInteractivePackets;
    }

    public long sentBulkPackets() {
        return sentBulkPackets;
    }

    public long sentWireBytes() {
        return sentWireBytes;
    }

    public long expiredInteractiveDrops() {
        return expiredInteractiveDrops;
    }

    public long shedParityDrops() {
        return shedParityDrops;
    }

    public long budgetRejectedDrops() {
        return budgetRejectedDrops;
    }

    public long pacedBulkEnqueues() {
        return pacedBulkEnqueues;
    }

    public long reliableRejectedDrops() {
        return reliableRejectedDrops;
    }

    public long sendNowRejectedDrops() {
        return sendNowRejectedDrops;
    }

    public long drainCalls() {
        return drainCalls;
    }

    public long fastPathSends() {
        return fastPathSends;
    }

    public long bulkQueueDwellSamples() {
        return bulkQueueDwellSamples;
    }

    public long maxBulkQueueDwellMillis() {
        return maxBulkQueueDwellMillis;
    }

    public double avgBulkQueueDwellMillis() {
        return bulkQueueDwellSamples > 0L ? (double) bulkQueueDwellSumMillis / bulkQueueDwellSamples : 0.0;
    }

    public int reservedReliablePackets() {
        return reservedReliablePackets;
    }

    /** Releases all queued packets and refunds reserved budget on epoch switch so stale-epoch packets are never emitted later. */
    public void clear() {
        releaseUnspentReliableReservations();
        releaseQueue(controlQueue);
        releaseQueue(interactiveQueue);
        releaseQueue(bulkQueue);
        controlQueuedBytes = 0;
        interactiveQueuedBytes = 0;
        bulkQueuedBytes = 0;
        bulkParityQueuedBytes = 0;
    }

    private void releaseQueue(Deque<QueuedPacket> q) {
        QueuedPacket p;
        while ((p = q.pollFirst()) != null) {
            releaseQueuedPacket(p);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        clear();
    }
}
