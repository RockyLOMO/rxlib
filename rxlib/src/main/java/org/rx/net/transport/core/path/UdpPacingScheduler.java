package org.rx.net.transport.core.path;

import io.netty.buffer.ByteBuf;
import org.rx.net.transport.core.stream.SendBudget;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Unified single-EventLoop carrier wire pacing scheduler at the final UDP exit (Item 07).
 *
 * <p>All sealed outer UDP packets — KCP data/retransmits, RS/XOR parity, replication copies,
 * native UDP datagrams, and control/ACK/probe/switch frames — pass through one scheduler so actual
 * sealed outer wire bytes are paced and accounted cleanly without double-charging:</p>
 * <ul>
 *   <li>{@link Lane#CONTROL}: ACK, WASK/WINS, probes, switch control, NAT rebind, FEC control, health advisories.
 *       Uses dedicated rate-bounded control allowance so control is never starved by bulk bursts.</li>
 *   <li>{@link Lane#INTERACTIVE}: game first copies / low-latency datagrams. Sent ahead of bulk; bounded TTL
 *       expires stale unreliable packets cleanly.</li>
 *   <li>{@link Lane#BULK}: KCP stream data, retransmits, RS/XOR parity, non-game datagrams. Smoothly paced
 *       by {@link SendBudget}. Reliable KCP data is NEVER dropped silently; queue pressure propagates upward
 *       as backpressure via {@link #isBulkBackpressured()}.</li>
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
        PARITY_OR_COPY
    }

    private static final int MAX_CONTROL_QUEUE = 256;
    private static final int MAX_INTERACTIVE_QUEUE = 256;
    private static final int MAX_BULK_SOFT_PACKETS = 512;
    private static final int MAX_BULK_HARD_PACKETS = 1024;

    private static final class QueuedPacket {
        final ByteBuf sealed;
        final WireKind kind;
        final long enqueuedMillis;
        final int ttlMillis; // <= 0 means reliable (NEVER TTL-expired or silently dropped!)

        QueuedPacket(ByteBuf sealed, WireKind kind, long enqueuedMillis, int ttlMillis) {
            this.sealed = sealed;
            this.kind = kind;
            this.enqueuedMillis = enqueuedMillis;
            this.ttlMillis = ttlMillis;
        }
    }

    private final UdpPath udpPath;
    private final SendBudget sendBudget;

    private final Deque<QueuedPacket> controlQueue = new ArrayDeque<>();
    private final Deque<QueuedPacket> interactiveQueue = new ArrayDeque<>();
    private final Deque<QueuedPacket> bulkQueue = new ArrayDeque<>();

    private int controlQueuedBytes;
    private int interactiveQueuedBytes;
    private int bulkQueuedBytes;

    private long sentControlPackets;
    private long sentInteractivePackets;
    private long sentBulkPackets;
    private long sentWireBytes;
    private long expiredInteractiveDrops;
    private long shedParityDrops;
    private long pacedBulkEnqueues;
    private boolean closed;

    public UdpPacingScheduler(UdpPath udpPath, SendBudget sendBudget) {
        this.udpPath = udpPath;
        this.sendBudget = sendBudget;
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    /**
     * Submits a sealed outer UDP packet (ownership of {@code sealedPacket} transfers to this scheduler).
     *
     * @param lane         priority lane
     * @param kind         outer wire accounting kind
     * @param sealedPacket already-sealed wire packet (always released or forwarded to {@link UdpPath#sendUdp})
     * @param ttlMillis    expiry for unreliable datagrams/copies ({@code <= 0} for reliable KCP/control frames)
     * @param nowMillis    monotonic 64-bit clock in ms
     */
    public void submit(Lane lane, WireKind kind, ByteBuf sealedPacket, int ttlMillis, long nowMillis) {
        if (closed || sealedPacket == null) {
            if (sealedPacket != null) {
                sealedPacket.release();
            }
            return;
        }
        int wireBytes = sealedPacket.readableBytes();
        if (lane == Lane.CONTROL) {
            // Fast path: send control immediately when control queue is empty and control allowance permits.
            if (controlQueue.isEmpty() && sendBudget.canSendControl(wireBytes, nowMillis)) {
                sendNow(Lane.CONTROL, WireKind.CONTROL, sealedPacket, wireBytes, nowMillis);
                return;
            }
            if (controlQueue.size() >= MAX_CONTROL_QUEUE) {
                QueuedPacket oldest = controlQueue.pollFirst();
                if (oldest != null) {
                    controlQueuedBytes -= oldest.sealed.readableBytes();
                    oldest.sealed.release();
                }
            }
            controlQueue.addLast(new QueuedPacket(sealedPacket, WireKind.CONTROL, nowMillis, 0));
            controlQueuedBytes += wireBytes;
            return;
        }

        if (lane == Lane.INTERACTIVE) {
            // Fast path: send interactive immediately ahead of bulk when within interactive burst allowance.
            if (controlQueue.isEmpty() && interactiveQueue.isEmpty() && canSendInteractiveNow(wireBytes, nowMillis)) {
                sendNow(Lane.INTERACTIVE, kind, sealedPacket, wireBytes, nowMillis);
                return;
            }
            pruneExpired(interactiveQueue, true, nowMillis);
            if (interactiveQueue.size() >= MAX_INTERACTIVE_QUEUE) {
                QueuedPacket oldest = interactiveQueue.pollFirst();
                if (oldest != null) {
                    interactiveQueuedBytes -= oldest.sealed.readableBytes();
                    oldest.sealed.release();
                    expiredInteractiveDrops++;
                }
            }
            interactiveQueue.addLast(new QueuedPacket(sealedPacket, kind, nowMillis, ttlMillis));
            interactiveQueuedBytes += wireBytes;
            return;
        }

        // Lane.BULK: fast path when all queues empty AND tokens available right now (zero allocation!)
        if (controlQueue.isEmpty() && interactiveQueue.isEmpty() && bulkQueue.isEmpty()) {
            int avail = sendBudget.availableBulkBytes(nowMillis);
            if (avail >= wireBytes) {
                sendNow(Lane.BULK, kind, sealedPacket, wireBytes, nowMillis);
                return;
            }
        }

        // Only optional parity or TTL-bounded unreliable packets may be shed if bulk queue is deeply saturated;
        // reliable KCP bulk data (ttlMillis <= 0 && kind == BULK_DATA) is NEVER dropped silently!
        if (bulkQueue.size() >= MAX_BULK_HARD_PACKETS) {
            if (kind == WireKind.PARITY_OR_COPY || ttlMillis > 0) {
                sealedPacket.release();
                if (kind == WireKind.PARITY_OR_COPY) {
                    shedParityDrops++;
                } else {
                    expiredInteractiveDrops++;
                }
                return;
            }
        }
        pacedBulkEnqueues++;
        bulkQueue.addLast(new QueuedPacket(sealedPacket, kind, nowMillis, ttlMillis));
        bulkQueuedBytes += wireBytes;
    }

    /**
     * Drains due packets strictly in priority order: {@code CONTROL} -> {@code INTERACTIVE} -> {@code BULK}.
     */
    public void drain(long nowMillis) {
        if (closed) {
            return;
        }
        sendBudget.refill(nowMillis);

        // 1. Drain CONTROL first
        while (!controlQueue.isEmpty()) {
            QueuedPacket head = controlQueue.peekFirst();
            int len = head.sealed.readableBytes();
            if (!sendBudget.canSendControl(len, nowMillis)) {
                break;
            }
            controlQueue.pollFirst();
            controlQueuedBytes -= len;
            sendNow(Lane.CONTROL, head.kind, head.sealed, len, nowMillis);
        }

        // 2. Drain INTERACTIVE second (ahead of bulk, respecting hard rate floor & TTL expiry)
        while (!interactiveQueue.isEmpty()) {
            QueuedPacket head = interactiveQueue.peekFirst();
            if (head.ttlMillis > 0 && (nowMillis - head.enqueuedMillis) > head.ttlMillis) {
                interactiveQueue.pollFirst();
                interactiveQueuedBytes -= head.sealed.readableBytes();
                head.sealed.release();
                expiredInteractiveDrops++;
                continue;
            }
            int len = head.sealed.readableBytes();
            if (!canSendInteractiveNow(len, nowMillis)) {
                break;
            }
            interactiveQueue.pollFirst();
            interactiveQueuedBytes -= len;
            sendNow(Lane.INTERACTIVE, head.kind, head.sealed, len, nowMillis);
        }

        // 3. Drain BULK smoothly within SendBudget line-rate tokens (pruning expired optional/TTL packets inline)
        while (!bulkQueue.isEmpty()) {
            QueuedPacket head = bulkQueue.peekFirst();
            if (head.ttlMillis > 0 && (nowMillis - head.enqueuedMillis) > head.ttlMillis) {
                bulkQueue.pollFirst();
                bulkQueuedBytes -= head.sealed.readableBytes();
                head.sealed.release();
                expiredInteractiveDrops++;
                continue;
            }
            int len = head.sealed.readableBytes();
            int avail = sendBudget.availableBulkBytes(nowMillis);
            if (avail < len) {
                break;
            }
            bulkQueue.pollFirst();
            bulkQueuedBytes -= len;
            sendNow(Lane.BULK, head.kind, head.sealed, len, nowMillis);
        }
    }

    private boolean canSendInteractiveNow(int wireBytes, long nowMillis) {
        // Interactive jumps ahead of bulk when tokens are available OR when bulk backlog is causing deficit,
        // while still obeying SendBudget under sustained pure-UDP floods.
        if (sendBudget.availableBulkBytes(nowMillis) >= wireBytes) {
            return true;
        }
        return !bulkQueue.isEmpty() && sendBudget.canSendControl(wireBytes, nowMillis);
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
                }
                head.sealed.release();
                expiredInteractiveDrops++;
            } else {
                break;
            }
        }
    }

    private void sendNow(Lane lane, WireKind kind, ByteBuf sealed, int wireBytes, long nowMillis) {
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
        udpPath.sendUdp(sealed);
    }

    /**
     * Exact milliseconds until next queued packet can be sent, or {@code -1} when queues are empty
     * (zero idle timer wakeups).
     */
    public long nextDelayMillis(long nowMillis) {
        if (closed) {
            return -1L;
        }
        long min = Long.MAX_VALUE;
        if (!controlQueue.isEmpty()) {
            int len = controlQueue.peekFirst().sealed.readableBytes();
            min = Math.min(min, sendBudget.millisUntilControlAvailable(len, nowMillis));
        }
        if (!interactiveQueue.isEmpty()) {
            int len = interactiveQueue.peekFirst().sealed.readableBytes();
            long d = canSendInteractiveNow(len, nowMillis) ? 0L : sendBudget.millisUntilBytesAvailable(len, nowMillis);
            min = Math.min(min, d);
        }
        if (!bulkQueue.isEmpty()) {
            int len = bulkQueue.peekFirst().sealed.readableBytes();
            min = Math.min(min, sendBudget.millisUntilBytesAvailable(len, nowMillis));
        }
        return min == Long.MAX_VALUE ? -1L : Math.max(0L, min);
    }

    public boolean isBulkBackpressured() {
        double softBytes = Math.max(64.0 * 1024.0, sendBudget.maxBurstBytes() * 4.0);
        return bulkQueue.size() >= MAX_BULK_SOFT_PACKETS || bulkQueuedBytes >= softBytes;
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

    public long pacedBulkEnqueues() {
        return pacedBulkEnqueues;
    }

    /** Releases all queued packets on epoch switch so stale-epoch packets are never emitted later. */
    public void clear() {
        releaseQueue(controlQueue);
        releaseQueue(interactiveQueue);
        releaseQueue(bulkQueue);
        controlQueuedBytes = 0;
        interactiveQueuedBytes = 0;
        bulkQueuedBytes = 0;
    }

    private static void releaseQueue(Deque<QueuedPacket> q) {
        QueuedPacket p;
        while ((p = q.pollFirst()) != null) {
            p.sealed.release();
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
