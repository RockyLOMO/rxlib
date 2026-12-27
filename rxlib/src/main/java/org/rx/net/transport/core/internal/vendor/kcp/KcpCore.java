/*
 * Derived from skywind3000/kcp (ikcp.h / ikcp.c)
 * Upstream commit: b1a7a2101dcbb96017681a500d6b82bbe5a88766
 * Upstream license: MIT License
 * Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
 *
 * Modifications for rxlib:
 * - Direct Java 8 port using Netty ByteBuf and Recycler-pooled KcpSegment.
 * - Intrusive circular doubly-linked queues (no wrapper node allocations).
 * - Zero-copy read in input() using indexed ByteBuf getters and optional wire headroom on flush().
 * - Pacing budget check performed before mutating segment xmit/resendts so paced segments
 *   are not prematurely counted as sent.
 * - Exact queue/buffer byte counters and lightweight primitive diagnostic counters for
 *   RecoveryMemoryBudget and DiagnosticMetrics integration.
 * - Optional strict RTT sampling (ignore duplicate ACKs) and immediate/coalesced ACK flush helpers.
 */
package org.rx.net.transport.core.internal.vendor.kcp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;

/**
 * Minimal, zero-allocation-oriented Java 8 port of KCP ({@code ikcpcb}).
 * Not thread-safe; intended to be owned by a single Netty {@code EventLoop}.
 */
public final class KcpCore {
    /**
     * Optional atomic memory budget hook for strict inbound pre-reservation and exact segment release accounting.
     */
    public interface MemoryBudgetHook {
        boolean tryReserveInbound(int bytes);

        void releaseBytes(int bytes);
    }

    public static final int IKCP_RTO_NDL = 30;        // no delay min rto
    public static final int IKCP_RTO_MIN = 100;       // normal min rto
    public static final int IKCP_RTO_DEF = 200;
    public static final int IKCP_RTO_MAX = 60000;
    public static final int IKCP_CMD_PUSH = 81;       // cmd: push data
    public static final int IKCP_CMD_ACK = 82;        // cmd: ack
    public static final int IKCP_CMD_WASK = 83;       // cmd: window probe (ask)
    public static final int IKCP_CMD_WINS = 84;       // cmd: window size (tell)
    public static final int IKCP_ASK_SEND = 1;        // need to send IKCP_CMD_WASK
    public static final int IKCP_ASK_TELL = 2;        // need to send IKCP_CMD_WINS
    public static final int IKCP_WND_SND = 32;
    public static final int IKCP_WND_RCV = 128;       // must >= max fragment size
    public static final int IKCP_MTU_DEF = 1400;
    public static final int IKCP_ACK_FAST = 3;
    public static final int IKCP_INTERVAL = 100;
    public static final int IKCP_OVERHEAD = 24;
    public static final int IKCP_DEADLINK = 20;
    public static final int IKCP_THRESH_INIT = 2;
    public static final int IKCP_THRESH_MIN = 2;
    public static final int IKCP_PROBE_INIT = 5000;   // 5 secs to probe window size
    public static final int IKCP_PROBE_LIMIT = 120000;// up to 120 secs to probe window
    public static final int IKCP_FASTACK_LIMIT = 5;   // max times to trigger fastack

    private final ByteBufAllocator alloc;
    private final int conv;
    private final KcpOutput output;

    private int mtu = IKCP_MTU_DEF;
    private int mss = IKCP_MTU_DEF - IKCP_OVERHEAD;
    private int state;

    private int sndUna;
    private int sndNxt;
    private int rcvNxt;

    private int ssthresh = IKCP_THRESH_INIT;
    private int rxRttval;
    private int rxSrtt;
    private int rxRto = IKCP_RTO_DEF;
    private int rxMinrto = IKCP_RTO_MIN;
    /** Optional extra RTO headroom (analogous to QUIC max_ack_delay) to prevent spurious timeouts under ACK coalescing + RS FEC. */
    private int rtoMarginMillis;
    private int rtoSrttDivisor;

    private int sndWnd = IKCP_WND_SND;
    private int rcvWnd = IKCP_WND_RCV;
    private int rmtWnd = IKCP_WND_RCV;
    private int cwnd;
    private int probe;

    private int current;
    private int interval = IKCP_INTERVAL;
    private int tsFlush = IKCP_INTERVAL;
    private int xmit;

    private int nrcvBuf;
    private int nsndBuf;
    private int nrcvQue;
    private int nsndQue;

    private int nodelay;
    private boolean updated;

    private int tsProbe;
    private int probeWait;
    private int deadLink = IKCP_DEADLINK;
    private int incr;

    private final KcpSegment sndQueue = KcpSegment.newSentinel();
    private final KcpSegment rcvQueue = KcpSegment.newSentinel();
    private final KcpSegment sndBuf = KcpSegment.newSentinel();
    private final KcpSegment rcvBuf = KcpSegment.newSentinel();
    // O(1) flush hot-path cursors (avoid scanning up to 2048 in-flight segments on every 2ms paced tick)
    private KcpSegment firstUnsent;
    private int minResendTs;
    private boolean hasMinResendTs;
    private boolean hasFastRetransmitPending;
    private boolean lastInputAckedAny;

    private int[] acklist;
    private int ackcount;
    private int ackblock;
    private int ackedlen;

    private int fastresend;
    private int fastlimit = IKCP_FASTACK_LIMIT;
    private int nocwnd;
    private boolean stream;
    private boolean fastAckConserve = true;
    private boolean strictRttSampling;
    private boolean pacedOut;
    private int wireHeadroom;

    public interface SendGate {
        /**
         * Returns {@code true} if the outer transport scheduler/memory budget can accept
         * a KCP segment of {@code kcpBytes} wire bytes right now. Checked strictly BEFORE
         * advancing {@code segment.xmit / ts / resendts} so blocked sends never inflate RTO
         * or drop reliable segments (T06 / P01b).
         */
        boolean canEmit(int kcpBytes);

        /** Called only when this gate gains or loses a stream with queued or in-flight data. */
        default void onBacklogChanged(boolean active) {
        }

        /**
         * Invoked in {@code finally} after {@link #flush()} finishes so any unused atomic
         * pre-reservations (e.g. due to segment coalescing) are refunded cleanly.
         */
        default void onFlushComplete() {
        }
    }

    private KcpCongestionControl cc;
    private MemoryBudgetHook memoryHook;
    private SendGate sendGate;
    private int advertisedWndCap = -1;
    private boolean released;

    // Exact byte accounting for memory budgets.
    private int sndQueueBytes;
    private int sndBufBytes;
    private int rcvBufBytes;
    private int rcvQueueBytes;

    // Lightweight diagnostic counters.
    private long txDataSegments;
    private long txDataBytes;
    private long txRetransmitSegments;
    private long txFastRetransmitSegments;
    private long txRetransmitBytes;
    private long txFastRetransmitBytes;
    private long deliveredBytes;
    private long txAckCount;
    private long rxDataSegments;
    private long rxDupSegments;
    private long rxBudgetDrops;
    private long zeroWindowProbes;
    private boolean lastOutputHasInitial;
    private boolean lastOutputHasRetransmit;
    private int minRtt = Integer.MAX_VALUE;
    private int lastAckedDelay;

    public KcpCore(int conv, KcpOutput output, ByteBufAllocator alloc) {
        if (output == null) {
            throw new NullPointerException("output");
        }
        this.conv = conv;
        this.output = output;
        this.alloc = alloc == null ? ByteBufAllocator.DEFAULT : alloc;
    }

    public static int itimediff(int later, int earlier) {
        return later - earlier;
    }

    private static int ibound(int lower, int middle, int upper) {
        return Math.min(Math.max(lower, middle), upper);
    }

    public static int getConv(ByteBuf buf) {
        if (buf == null || buf.readableBytes() < 4) {
            throw new IllegalArgumentException("buffer too short for conv");
        }
        return buf.getIntLE(buf.readerIndex());
    }

    public int conv() {
        return conv;
    }

    public int mtu() {
        return mtu;
    }

    public int mss() {
        return mss;
    }

    public int state() {
        return state;
    }

    public boolean isDeadLink() {
        return state == -1;
    }

    public int sndUna() {
        return sndUna;
    }

    public int sndNxt() {
        return sndNxt;
    }

    public int rcvNxt() {
        return rcvNxt;
    }

    public int sndWnd() {
        return sndWnd;
    }

    public int rcvWnd() {
        return rcvWnd;
    }

    public int rmtWnd() {
        return rmtWnd;
    }

    public int cwnd() {
        return cwnd;
    }

    public void setCwnd(int cwnd) {
        this.cwnd = Math.max(1, cwnd);
    }

    public int ssthresh() {
        return ssthresh;
    }

    public void setSsthresh(int ssthresh) {
        this.ssthresh = Math.max(IKCP_THRESH_MIN, ssthresh);
    }

    public int incr() {
        return incr;
    }

    public void setIncr(int incr) {
        this.incr = Math.max(0, incr);
    }

    public int srtt() {
        return rxSrtt;
    }

    /** Seeds initial SRTT/RTO from an authenticated probe or session RTT before first KCP flight (avoids spurious 200ms initial RTO). */
    public void seedInitialRtt(int rttMillis) {
        if (!released && rxSrtt == 0 && rttMillis > 0) {
            rxSrtt = rttMillis;
            rxRttval = Math.max(10, rttMillis / 4);
            if (rttMillis < minRtt) {
                minRtt = rttMillis;
            }
            int baseMargin = Math.max(interval, 4 * rxRttval);
            int extra = rtoMarginMillis;
            if (rtoSrttDivisor > 0) {
                extra = Math.max(extra, rxSrtt / rtoSrttDivisor);
            }
            rxRto = ibound(rxMinrto, rxSrtt + baseMargin + extra, IKCP_RTO_MAX);
        }
    }

    /** Sets conservative initial RTO while {@code rxSrtt == 0} (before first ACK), keeping first real ACK bootstrap intact. */
    public void setInitialRto(int rtoMillis) {
        if (!released && rxSrtt == 0 && rtoMillis > 0) {
            rxRto = ibound(rxMinrto, rtoMillis, IKCP_RTO_MAX);
        }
    }

    public int rttVar() {
        return rxRttval;
    }

    public int rto() {
        return rxRto;
    }

    public int minRto() {
        return rxMinrto;
    }

    public void setMinRto(int minRto) {
        if (minRto > 0) {
            this.rxMinrto = minRto;
        }
    }

    public int minRtt() {
        return minRtt == Integer.MAX_VALUE ? 0 : minRtt;
    }

    public int current() {
        return current;
    }

    /**
     * Updates the current millisecond timestamp prior to {@link #input(ByteBuf)} so RTT and
     * congestion-control timing stay accurate between periodic {@link #update(int)} ticks.
     */
    public void setCurrent(int current) {
        if (!updated || itimediff(current, this.current) >= 0) {
            this.current = current;
        }
    }

    public int interval() {
        return interval;
    }

    public int fastResend() {
        return fastresend;
    }

    public int fastLimit() {
        return fastlimit;
    }

    public void setFastLimit(int fastLimit) {
        this.fastlimit = fastLimit;
    }

    public int deadLink() {
        return deadLink;
    }

    public void setDeadLink(int deadLink) {
        if (deadLink > 0) {
            this.deadLink = deadLink;
        }
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public void setFastAckConserve(boolean fastAckConserve) {
        this.fastAckConserve = fastAckConserve;
    }

    public void setStrictRttSampling(boolean strictRttSampling) {
        this.strictRttSampling = strictRttSampling;
    }

    public int wireHeadroom() {
        return wireHeadroom;
    }

    public void setWireHeadroom(int wireHeadroom) {
        if (wireHeadroom < 0) {
            throw new IllegalArgumentException("wireHeadroom < 0");
        }
        this.wireHeadroom = wireHeadroom;
    }

    public int nsndQue() {
        return nsndQue;
    }

    public int nsndBuf() {
        return nsndBuf;
    }

    public int nrcvBuf() {
        return nrcvBuf;
    }

    public int nrcvQue() {
        return nrcvQue;
    }

    public int waitSnd() {
        return nsndBuf + nsndQue;
    }

    public int ackCount() {
        return ackcount;
    }

    public int sndQueueBytes() {
        return sndQueueBytes;
    }

    public int sndBufBytes() {
        return sndBufBytes;
    }

    public int rcvBufBytes() {
        return rcvBufBytes;
    }

    public int rcvQueueBytes() {
        return rcvQueueBytes;
    }

    public int inflightBytes() {
        return sndBufBytes;
    }

    public int totalBufferedBytes() {
        return sndQueueBytes + sndBufBytes + rcvBufBytes + rcvQueueBytes;
    }

    public boolean hasOutOfOrderGap() {
        return nrcvBuf > 0;
    }

    public boolean hasFastRetransmitPending() {
        return hasFastRetransmitPending;
    }

    public boolean hasUnsentInSndBuf() {
        return firstUnsent != null;
    }

    public boolean lastInputAckedAny() {
        return lastInputAckedAny;
    }

    public boolean hasPendingWork() {
        return nsndQue > 0 || nsndBuf > 0 || ackcount > 0 || probe != 0 || (rmtWnd == 0 && probeWait > 0);
    }

    public long txDataSegments() {
        return txDataSegments;
    }

    public long txDataBytes() {
        return txDataBytes;
    }

    public long txRetransmitSegments() {
        return txRetransmitSegments;
    }

    public long txFastRetransmitSegments() {
        return txFastRetransmitSegments;
    }

    public long txRetransmitBytes() {
        return txRetransmitBytes;
    }

    public long txFastRetransmitBytes() {
        return txFastRetransmitBytes;
    }

    public long deliveredBytes() {
        return deliveredBytes;
    }

    public long txAckCount() {
        return txAckCount;
    }

    public long rxDataSegments() {
        return rxDataSegments;
    }

    public long rxDupSegments() {
        return rxDupSegments;
    }

    public long rxBudgetDrops() {
        return rxBudgetDrops;
    }

    public long zeroWindowProbes() {
        return zeroWindowProbes;
    }

    /**
     * P03: Returns {@code true} when the KCP packet currently being emitted contains ONLY
     * retransmitted segments (no first-transmitted segments), allowing reliable stream FEC
     * to bypass redundant parity while conservatively keeping FEC on initial or mixed packets.
     */
    public boolean isLastOutputRetransmitOnly() {
        return lastOutputHasRetransmit && !lastOutputHasInitial;
    }

    public void setMemoryBudgetHook(MemoryBudgetHook hook) {
        this.memoryHook = hook;
    }

    public void setSendGate(SendGate gate) {
        if (sendGate != gate && waitSnd() != 0) {
            if (sendGate != null) {
                sendGate.onBacklogChanged(false);
            }
            if (gate != null) {
                gate.onBacklogChanged(true);
            }
        }
        this.sendGate = gate;
    }

    public int advertisedWnd() {
        return wndUnused();
    }

    public void setAdvertisedWndCap(int cap) {
        int prev = wndUnused();
        this.advertisedWndCap = cap < 0 ? -1 : Math.min(cap, 65535);
        int next = wndUnused();
        if ((prev == 0 && next > 0) || (prev > 0 && next == 0)) {
            probe |= IKCP_ASK_TELL;
        }
    }

    public int lastAckedDelay() {
        return lastAckedDelay;
    }

    public int setMtu(int mtu) {
        if (mtu < 50 || mtu < IKCP_OVERHEAD) {
            return -1;
        }
        this.mtu = mtu;
        this.mss = mtu - IKCP_OVERHEAD;
        return 0;
    }

    public int setInterval(int interval) {
        if (interval > 5000) {
            interval = 5000;
        } else if (interval < 10) {
            interval = 10;
        }
        this.interval = interval;
        return 0;
    }

    public int nodelay(int nodelay, int interval, int resend, int nc) {
        if (nodelay >= 0) {
            this.nodelay = nodelay;
            this.rxMinrto = nodelay != 0 ? IKCP_RTO_NDL : IKCP_RTO_MIN;
        }
        if (interval >= 0) {
            setInterval(interval);
        }
        if (resend >= 0) {
            this.fastresend = resend;
        }
        if (nc >= 0) {
            this.nocwnd = nc;
        }
        return 0;
    }

    public int wndSize(int sndWnd, int rcvWnd) {
        if (sndWnd > 0) {
            this.sndWnd = Math.min(sndWnd, 65535);
        }
        if (rcvWnd > 0) {
            this.rcvWnd = Math.min(Math.max(rcvWnd, IKCP_WND_RCV), 65535);
        }
        return 0;
    }

    public boolean setCongestionControl(KcpCongestionControl ops) {
        if (this.cc != null) {
            this.cc.release(this);
        }
        this.cc = ops;
        if (ops != null) {
            if (!ops.init(this)) {
                this.cc = null;
                if (cwnd < 1) {
                    cwnd = 1;
                }
                incr = cwnd * mss;
                return false;
            }
            return true;
        }
        if (cwnd < 1) {
            cwnd = 1;
        }
        incr = cwnd * mss;
        if (incr < mss) {
            incr = mss;
        }
        return true;
    }

    public KcpCongestionControl congestionControl() {
        return cc;
    }

    /**
     * Configures additional RTO headroom above {@code rxSrtt} ({@code max(minMarginMillis, rxSrtt / srttDivisor)})
     * to prevent spurious timeouts when ACK coalescing, pacing dwell, and RS FEC recovery add bounded jitter on
     * low-variance WAN links (analogous to QUIC RFC 9002 {@code max_ack_delay}). Default (0, 0) preserves strict C-KCP parity.
     */
    public void setRtoHeadroom(int minMarginMillis, int srttDivisor) {
        this.rtoMarginMillis = Math.max(0, minMarginMillis);
        this.rtoSrttDivisor = Math.max(0, srttDivisor);
    }

    public int peekSize() {
        if (KcpSegment.isEmpty(rcvQueue)) {
            return -1;
        }
        KcpSegment seg = rcvQueue.next;
        if (seg.frg == 0) {
            return seg.dataLength();
        }
        if (nrcvQue < seg.frg + 1) {
            return -1;
        }
        int length = 0;
        for (KcpSegment p = rcvQueue.next; p != rcvQueue; p = p.next) {
            length += p.dataLength();
            if (p.frg == 0) {
                break;
            }
        }
        return length;
    }

    /**
     * Upper-level recv into {@code dst}. Returns bytes written, or negative on EAGAIN / insufficient capacity.
     */
    public int recv(ByteBuf dst) {
        return recv(dst, false);
    }

    /**
     * Upper-level recv or peek into {@code dst}.
     */
    public int recv(ByteBuf dst, boolean peek) {
        if (KcpSegment.isEmpty(rcvQueue)) {
            return -1;
        }
        int peeksize = peekSize();
        if (peeksize < 0) {
            return -2;
        }
        if (dst != null && peeksize > dst.writableBytes()) {
            return -3;
        }

        boolean recover = wndUnused() == 0;
        int len = 0;
        for (KcpSegment p = rcvQueue.next; p != rcvQueue; ) {
            KcpSegment next = p.next;
            int segLen = p.dataLength();
            int fragment = p.frg;
            if (dst != null && segLen > 0) {
                dst.writeBytes(p.data, p.data.readerIndex(), segLen);
            }
            len += segLen;
            if (!peek) {
                p.unlink();
                nrcvQue--;
                rcvQueueBytes -= segLen;
                p.recycle();
                if (memoryHook != null && segLen > 0) {
                    memoryHook.releaseBytes(segLen);
                }
            }
            if (fragment == 0) {
                break;
            }
            p = next;
        }

        if (!peek) {
            moveRcvBufToQueue();
            if (wndUnused() > 0 && recover) {
                probe |= IKCP_ASK_TELL;
            }
        }
        return len;
    }

    /**
     * Zero-copy dequeue of the next ready stream segment (for {@code stream == true} mode).
     * Caller takes ownership of the returned {@link ByteBuf} and must release it.
     * Returns {@code null} when no segment is ready.
     */
    public ByteBuf pollRecvBuf() {
        if (KcpSegment.isEmpty(rcvQueue)) {
            return null;
        }
        KcpSegment seg = rcvQueue.next;
        if (seg.frg != 0) {
            int size = peekSize();
            if (size < 0) {
                return null;
            }
            ByteBuf merged = alloc.ioBuffer(size);
            int read = recv(merged, false);
            if (read < 0) {
                merged.release();
                return null;
            }
            return merged;
        }
        boolean recover = wndUnused() == 0;
        seg.unlink();
        nrcvQue--;
        int segLen = seg.dataLength();
        rcvQueueBytes -= segLen;
        ByteBuf payload = seg.data;
        seg.data = null;
        seg.recycle();
        if (memoryHook != null && segLen > 0) {
            memoryHook.releaseBytes(segLen);
        }

        moveRcvBufToQueue();
        if (wndUnused() > 0 && recover) {
            probe |= IKCP_ASK_TELL;
        }
        return payload == null ? Unpooled.EMPTY_BUFFER : payload;
    }

    private void moveRcvBufToQueue() {
        while (!KcpSegment.isEmpty(rcvBuf)) {
            KcpSegment seg = rcvBuf.next;
            if (seg.sn == rcvNxt && nrcvQue < rcvWnd) {
                seg.unlink();
                int segLen = seg.dataLength();
                nrcvBuf--;
                rcvBufBytes -= segLen;
                KcpSegment.addTail(seg, rcvQueue);
                nrcvQue++;
                rcvQueueBytes += segLen;
                rcvNxt++;
            } else {
                break;
            }
        }
    }

    /**
     * Upper-level send from a {@link ByteBuf}. Advances {@code src.readerIndex()} by the number of bytes
     * accepted (does not release {@code src}).
     *
     * @return bytes accepted (>= 0), or negative on error.
     */
    public int send(ByteBuf src) {
        if (src == null) {
            return -1;
        }
        return send(src, src.readableBytes());
    }

    public int send(ByteBuf src, int len) {
        if (released || mss <= 0 || len < 0 || (src != null && len > src.readableBytes())) {
            return -1;
        }
        int sent = 0;

        // Append to previous segment in streaming mode (matches ikcp_send).
        if (stream) {
            if (!KcpSegment.isEmpty(sndQueue)) {
                KcpSegment old = sndQueue.prev;
                int oldLen = old.dataLength();
                if (oldLen < mss) {
                    int capacity = mss - oldLen;
                    int extend = Math.min(len, capacity);
                    if (extend > 0) {
                        if (old.data == null) {
                            old.data = alloc.ioBuffer(Math.max(extend, Math.min(mss, oldLen + extend)));
                        }
                        if (src != null) {
                            old.data.writeBytes(src, extend);
                        } else {
                            old.data.writeZero(extend);
                        }
                        old.frg = 0;
                        sndQueueBytes += extend;
                        len -= extend;
                        sent += extend;
                    }
                }
            }
            if (len <= 0) {
                return sent;
            }
        }

        int count = len <= mss ? 1 : (len + mss - 1) / mss;
        if (!stream && count >= IKCP_WND_RCV) {
            return -2;
        }
        if (stream && count >= IKCP_WND_RCV) {
            // In stream mode, cap single call cleanly at (IKCP_WND_RCV - 1) * mss or process all?
            // Keep exact ikcp_send behavior for C differential parity when len is huge in one call:
            // caller in KcpEngine chunks writes to mss / window anyway.
            if (sent > 0) {
                return sent;
            }
            return -2;
        }
        if (count == 0) {
            count = 1;
        }

        boolean wasIdle = waitSnd() == 0;
        for (int i = 0; i < count; i++) {
            int size = Math.min(len, mss);
            ByteBuf segBuf = alloc.ioBuffer(size);
            if (size > 0) {
                if (src != null) {
                    segBuf.writeBytes(src, size);
                } else {
                    segBuf.writeZero(size);
                }
            }
            KcpSegment seg = KcpSegment.newSegment(segBuf);
            seg.frg = stream ? 0 : (count - i - 1);
            KcpSegment.addTail(seg, sndQueue);
            nsndQue++;
            sndQueueBytes += size;
            len -= size;
            sent += size;
        }
        if (wasIdle && sendGate != null) {
            sendGate.onBacklogChanged(true);
        }
        return sent;
    }

    /**
     * Convenience overload for byte arrays (useful for golden-vector & unit tests).
     */
    public int send(byte[] data, int offset, int len) {
        if (data == null || offset < 0 || len < 0 || offset + len > data.length) {
            return -1;
        }
        ByteBuf wrapped = Unpooled.wrappedBuffer(data, offset, len);
        try {
            return send(wrapped, len);
        } finally {
            wrapped.release();
        }
    }

    private void updateAck(int rtt) {
        if (rtt < 0) {
            return;
        }
        if (rtt > 0 && rtt < minRtt) {
            minRtt = rtt;
        }
        lastAckedDelay = rtt;
        if (rxSrtt == 0) {
            rxSrtt = rtt;
            rxRttval = rtt / 2;
        } else {
            int delta = rtt - rxSrtt;
            if (delta < 0) {
                delta = -delta;
            }
            rxRttval = (3 * rxRttval + delta) / 4;
            rxSrtt = (7 * rxSrtt + rtt) / 8;
            if (rxSrtt < 1) {
                rxSrtt = 1;
            }
        }
        int baseMargin = Math.max(interval, 4 * rxRttval);
        int extra = 0;
        if (rtoMarginMillis > 0 || rtoSrttDivisor > 0) {
            extra = rtoMarginMillis;
            if (rtoSrttDivisor > 0) {
                extra = Math.max(extra, rxSrtt / rtoSrttDivisor);
            }
        }
        int rto = rxSrtt + baseMargin + extra;
        rxRto = ibound(rxMinrto, rto, IKCP_RTO_MAX);
        if (cc != null) {
            cc.onRtt(this, rtt);
        }
    }

    private void shrinkBuf() {
        if (!KcpSegment.isEmpty(sndBuf)) {
            sndUna = sndBuf.next.sn;
        } else {
            sndUna = sndNxt;
        }
    }

    private void onRemoveFromSndBuf(KcpSegment p) {
        if (p == firstUnsent) {
            firstUnsent = (p.next != sndBuf && p.next.xmit == 0) ? p.next : null;
        }
        p.unlink();
        nsndBuf--;
        if (nsndBuf == 0) {
            if (nsndQue == 0 && sendGate != null) {
                sendGate.onBacklogChanged(false);
            }
            firstUnsent = null;
            hasMinResendTs = false;
            hasFastRetransmitPending = false;
        }
    }

    private int parseAck(int sn) {
        if (itimediff(sn, sndUna) < 0 || itimediff(sn, sndNxt) >= 0) {
            return 0;
        }
        for (KcpSegment p = sndBuf.next; p != sndBuf; ) {
            KcpSegment next = p.next;
            if (sn == p.sn) {
                int segLen = p.dataLength();
                int segXmit = Math.max(1, p.xmit);
                ackedlen += segLen;
                if (cc != null) {
                    int pktRtt = -1;
                    if (itimediff(current, p.ts) >= 0) {
                        pktRtt = itimediff(current, p.ts);
                    }
                    cc.onPacketAcked(this, p.sn, p.ts, segLen, pktRtt, p.xmit);
                }
                onRemoveFromSndBuf(p);
                sndBufBytes -= segLen;
                p.recycle();
                if (memoryHook != null && segLen > 0) {
                    memoryHook.releaseBytes(segLen);
                }
                return segXmit;
            }
            if (itimediff(sn, p.sn) < 0) {
                break;
            }
            p = next;
        }
        return 0;
    }

    private int parseUna(int una) {
        int removed = 0;
        for (KcpSegment p = sndBuf.next; p != sndBuf; ) {
            KcpSegment next = p.next;
            if (itimediff(una, p.sn) > 0) {
                int segLen = p.dataLength();
                ackedlen += segLen;
                removed++;
                if (cc != null) {
                    cc.onPacketAcked(this, p.sn, p.ts, segLen, -1, p.xmit);
                }
                onRemoveFromSndBuf(p);
                sndBufBytes -= segLen;
                p.recycle();
                if (memoryHook != null && segLen > 0) {
                    memoryHook.releaseBytes(segLen);
                }
            } else {
                break;
            }
            p = next;
        }
        return removed;
    }

    private void parseFastack(int sn, int ts, int ackBatchCount) {
        if (itimediff(sn, sndUna) < 0 || itimediff(sn, sndNxt) >= 0) {
            return;
        }
        int resent = fastresend > 0 ? fastresend : Integer.MAX_VALUE;
        for (KcpSegment p = sndBuf.next; p != sndBuf; p = p.next) {
            int gap = itimediff(sn, p.sn);
            if (gap < 0) {
                break;
            } else if (gap > 0) {
                if (!fastAckConserve || itimediff(ts, p.ts) >= 0) {
                    int step;
                    if (ackBatchCount >= 4 && gap >= 22) {
                        // Past any maxK=20 RS FEC group: skipped segment is definitely unrecovered; fast-retransmit now.
                        step = fastresend > 0 ? fastresend : 2;
                    } else {
                        step = 1;
                    }
                    p.fastack += step;
                    if (p.xmit > 0 && p.fastack >= resent && (p.xmit <= fastlimit || fastlimit <= 0)) {
                        hasFastRetransmitPending = true;
                    }
                }
            }
        }
    }

    private void ackPush(int sn, int ts) {
        int newSize = ackcount + 1;
        if (newSize > ackblock) {
            int newBlock = 8;
            while (newBlock < newSize) {
                newBlock <<= 1;
            }
            int[] next = new int[newBlock * 2];
            if (acklist != null) {
                System.arraycopy(acklist, 0, next, 0, ackcount * 2);
            }
            acklist = next;
            ackblock = newBlock;
        }
        int base = ackcount * 2;
        acklist[base] = sn;
        acklist[base + 1] = ts;
        ackcount++;
    }

    private boolean hasRcvBufSn(int sn) {
        for (KcpSegment p = rcvBuf.prev; p != rcvBuf; p = p.prev) {
            if (p.sn == sn) {
                return true;
            }
            if (itimediff(sn, p.sn) > 0) {
                break;
            }
        }
        return false;
    }

    private void parseData(KcpSegment newseg) {
        int sn = newseg.sn;
        int segLen = newseg.dataLength();
        if (itimediff(sn, rcvNxt + rcvWnd) >= 0 || itimediff(sn, rcvNxt) < 0) {
            rxDupSegments++;
            newseg.recycle();
            if (memoryHook != null && segLen > 0) {
                memoryHook.releaseBytes(segLen);
            }
            return;
        }

        boolean repeat = false;
        KcpSegment p;
        for (p = rcvBuf.prev; p != rcvBuf; p = p.prev) {
            if (p.sn == sn) {
                repeat = true;
                break;
            }
            if (itimediff(sn, p.sn) > 0) {
                break;
            }
        }

        if (!repeat) {
            KcpSegment.addAfter(newseg, p);
            nrcvBuf++;
            rcvBufBytes += segLen;
        } else {
            rxDupSegments++;
            newseg.recycle();
            if (memoryHook != null && segLen > 0) {
                memoryHook.releaseBytes(segLen);
            }
        }

        moveRcvBufToQueue();
    }

    /**
     * Feeds a raw KCP wire packet into the ARQ state machine.
     * Does not release or mutate {@code packet.readerIndex()}.
     *
     * @return {@code 0} on success, negative error code on malformed packet.
     */
    public int input(ByteBuf packet) {
        if (released || packet == null) {
            return -1;
        }
        int remaining = packet.readableBytes();
        if (remaining < IKCP_OVERHEAD) {
            return -1;
        }
        int pos = packet.readerIndex();

        int prevUna = sndUna;
        int prevNsndBuf = nsndBuf;
        int newlyAckedSegs = 0;
        int ackCmdCount = 0;
        int maxack = 0;
        int latestTs = 0;
        boolean flag = false;
        boolean hasDeferredUna = false;
        int deferredUna = 0;
        ackedlen = 0;
        lastInputAckedAny = false;

        while (remaining >= IKCP_OVERHEAD) {
            int segConv = packet.getIntLE(pos);
            if (segConv != conv) {
                return -1;
            }
            int cmd = packet.getUnsignedByte(pos + 4);
            int frg = packet.getUnsignedByte(pos + 5);
            int wnd = packet.getUnsignedShortLE(pos + 6);
            int ts = packet.getIntLE(pos + 8);
            int sn = packet.getIntLE(pos + 12);
            int una = packet.getIntLE(pos + 16);
            int len = packet.getIntLE(pos + 20);

            pos += IKCP_OVERHEAD;
            remaining -= IKCP_OVERHEAD;

            if (len < 0 || remaining < len) {
                return -2;
            }
            if (cmd != IKCP_CMD_PUSH && cmd != IKCP_CMD_ACK
                    && cmd != IKCP_CMD_WASK && cmd != IKCP_CMD_WINS) {
                return -3;
            }

            rmtWnd = wnd;

            if (cmd == IKCP_CMD_ACK) {
                // Run parseAck(sn) BEFORE parseUna(una) so in-order ACKs preserve exact segment xmit & RTT!
                int ackedXmit = parseAck(sn);
                if (ackedXmit > 0) {
                    newlyAckedSegs++;
                    ackCmdCount++;
                }
                shrinkBuf();
                if (!hasDeferredUna || itimediff(una, deferredUna) > 0) {
                    hasDeferredUna = true;
                    deferredUna = una;
                }
                // Karn's algorithm when strictRttSampling is enabled: sample only first-transmission ACKs (xmit==1),
                // except when rxSrtt==0 (first RTT bootstrap on links where RTT > initial 200ms RTO, since KCP echoes exact ts).
                if ((!strictRttSampling || ackedXmit == 1 || (ackedXmit > 0 && rxSrtt == 0)) && itimediff(current, ts) >= 0) {
                    updateAck(itimediff(current, ts));
                }
                if (!flag) {
                    flag = true;
                    maxack = sn;
                    latestTs = ts;
                } else if (itimediff(sn, maxack) > 0) {
                    if (!fastAckConserve || itimediff(ts, latestTs) >= 0) {
                        maxack = sn;
                        latestTs = ts;
                    }
                }
            } else {
                newlyAckedSegs += parseUna(una);
                shrinkBuf();
                if (cmd == IKCP_CMD_PUSH) {
                rxDataSegments++;
                if (itimediff(sn, rcvNxt + rcvWnd) < 0) {
                    if (itimediff(sn, rcvNxt) >= 0) {
                        if (hasRcvBufSn(sn)) {
                            ackPush(sn, ts);
                            rxDupSegments++;
                        } else if (len > 0 && memoryHook != null && !memoryHook.tryReserveInbound(len)) {
                            // Atomic budget exhausted: do NOT ACK and do NOT allocate; peer ARQ will retransmit.
                            rxBudgetDrops++;
                            probe |= IKCP_ASK_TELL;
                        } else {
                            ackPush(sn, ts);
                            ByteBuf segBuf = alloc.ioBuffer(len);
                            if (len > 0) {
                                segBuf.writeBytes(packet, pos, len);
                            }
                            KcpSegment seg = KcpSegment.newSegment(segBuf);
                            seg.conv = segConv;
                            seg.cmd = cmd;
                            seg.frg = frg;
                            seg.wnd = wnd;
                            seg.ts = ts;
                            seg.sn = sn;
                            seg.una = una;
                            parseData(seg);
                        }
                    } else {
                        ackPush(sn, ts);
                        rxDupSegments++;
                    }
                }
                } else if (cmd == IKCP_CMD_WASK) {
                    probe |= IKCP_ASK_TELL;
                }
                // IKCP_CMD_WINS: rmtWnd already updated above.
            }

            pos += len;
            remaining -= len;
        }

        if (hasDeferredUna) {
            newlyAckedSegs += parseUna(deferredUna);
            shrinkBuf();
        }

        if (flag && newlyAckedSegs > 0) {
            parseFastack(maxack, latestTs, Math.max(ackCmdCount, newlyAckedSegs));
        }

        int unaAdvance = itimediff(sndUna, prevUna);
        deliveredBytes += ackedlen;
        lastInputAckedAny = ackedlen > 0 || unaAdvance > 0 || newlyAckedSegs > 0;
        if (cc != null) {
            // Closing a gap advances UNA across previously credited SACKs. Only removed segments are new.
            if (newlyAckedSegs > 0) {
                cc.onAck(this, newlyAckedSegs, ackedlen, prevNsndBuf);
            }
        } else if (unaAdvance > 0 && cwnd < rmtWnd) {
            int localMss = mss;
            if (cwnd < ssthresh) {
                cwnd++;
                incr += localMss;
            } else {
                if (incr < localMss) {
                    incr = localMss;
                }
                incr += (localMss * localMss) / incr + (localMss / 16);
                if ((cwnd + 1) * localMss <= incr) {
                    cwnd = (incr + localMss - 1) / (localMss > 0 ? localMss : 1);
                }
            }
            if (cwnd > rmtWnd) {
                cwnd = rmtWnd;
                incr = rmtWnd * localMss;
            }
        }

        return 0;
    }

    private int wndUnused() {
        int avail = nrcvQue < rcvWnd ? (rcvWnd - nrcvQue) : 0;
        if (advertisedWndCap >= 0 && advertisedWndCap < avail) {
            return advertisedWndCap;
        }
        return avail;
    }

    /**
     * Immediately emits a standalone {@code IKCP_CMD_WINS} control packet when a window update
     * is pending (e.g., receive backpressure engaged or released), waking the remote sender in 0.5 RTT.
     */
    public void flushWindowUpdateNow() {
        if (released || (probe & IKCP_ASK_TELL) == 0) {
            return;
        }
        probe &= ~IKCP_ASK_TELL;
        ByteBuf out = allocPacketBuf();
        try {
            encodeHeader(out, conv, IKCP_CMD_WINS, 0, wndUnused(), 0, 0, rcvNxt, 0);
            out = flushPacket(out);
        } finally {
            lastOutputHasInitial = false;
            lastOutputHasRetransmit = false;
            if (out != null) {
                out.release();
            }
            if (sendGate != null) {
                sendGate.onFlushComplete();
            }
        }
    }

    private ByteBuf allocPacketBuf() {
        ByteBuf buf = alloc.ioBuffer(wireHeadroom + mtu);
        if (wireHeadroom > 0) {
            buf.writerIndex(wireHeadroom);
            buf.readerIndex(wireHeadroom);
        }
        return buf;
    }

    private static void encodeHeader(ByteBuf out, int conv, int cmd, int frg, int wnd, int ts, int sn, int una, int len) {
        out.writeIntLE(conv);
        out.writeByte(cmd);
        out.writeByte(frg);
        out.writeShortLE(wnd);
        out.writeIntLE(ts);
        out.writeIntLE(sn);
        out.writeIntLE(una);
        out.writeIntLE(len);
    }

    private ByteBuf flushPacket(ByteBuf out) {
        if (out != null && out.readableBytes() > 0) {
            output.output(out, this);
            return null;
        }
        return out;
    }

    /**
     * Flushes only pending ACKs immediately (for low-latency game profiles on first packet / gap).
     */
    public void flushAcksNow() {
        if (released || ackcount == 0) {
            return;
        }
        int wnd = wndUnused();
        int una = rcvNxt;
        ByteBuf out = null;
        try {
            int count = ackcount;
            for (int i = 0; i < count; i++) {
                if (out != null && out.readableBytes() + IKCP_OVERHEAD > mtu) {
                    out = flushPacket(out);
                }
                if (out == null) {
                    out = allocPacketBuf();
                }
                int base = i * 2;
                encodeHeader(out, conv, IKCP_CMD_ACK, 0, wnd, acklist[base + 1], acklist[base], una, 0);
                txAckCount++;
            }
            ackcount = 0;
            out = flushPacket(out);
        } finally {
            lastOutputHasInitial = false;
            lastOutputHasRetransmit = false;
            if (out != null) {
                out.release();
            }
            if (sendGate != null) {
                sendGate.onFlushComplete();
            }
        }
    }

    /**
     * Flushes pending ACKs, window probes, and data/retransmit segments (matches {@code ikcp_flush}).
     */
    public void flush() {
        if (released || !updated) {
            return;
        }

        if (cc != null) {
            cc.onTick(this);
        }

        pacedOut = false;
        int pacingBudget = cc != null ? cc.pacingBudget(this) : -1;
        int priorCwnd = cwnd;
        int wnd = wndUnused();
        int una = rcvNxt;
        int now = current;
        int change = 0;
        boolean lost = false;
        int resent = fastresend > 0 ? fastresend : Integer.MAX_VALUE;

        ByteBuf out = null;
        try {
            // 1-3. Flush ACKs & window probe commands (extracted to keep hot flush() small for C2 JIT)
            out = flushControlCommands(out, now, wnd, una);

            // 4-5. Calculate effective window & move segments from sndQueue -> sndBuf
            // R4.10: When a pacing/BDP CC is installed (cc != null), separate receiver flow-control window
            // (sndNxt - sndUna < min(sndWnd, rmtWnd)) from SACK-aware in-flight congestion window (nsndBuf < cwnd),
            // matching RFC 6675 / QUIC so a single lost sndUna never stalls the entire pipe while subsequent segments are SACKed.
            int flowWnd = Math.min(sndWnd, rmtWnd);
            if (cc != null) {
                int flightLimit = Math.min(cwnd, flowWnd);
                moveSendQueueToBuf(now, wnd, flowWnd, flightLimit, true);
            } else {
                int effCwnd = nocwnd == 0 ? Math.min(cwnd, flowWnd) : flowWnd;
                moveSendQueueToBuf(now, wnd, effCwnd, effCwnd, false);
            }

            // 6. Notify app-limited
            if (cc != null && KcpSegment.isEmpty(sndQueue)) {
                int ccEff = Math.min(Math.min(sndWnd, rmtWnd), cwnd);
                if (nsndBuf < ccEff) {
                    cc.onAppLimited(this, nsndBuf);
                }
            }

            // 7-8. Flush data & retransmit segments
            int rtomin = nodelay == 0 ? (rxRto >> 3) : 0;
            boolean outHasInitial = false;
            boolean outHasRetransmit = false;

            boolean needFullScan = hasFastRetransmitPending || (hasMinResendTs && itimediff(now, minResendTs) >= 0);
            KcpSegment startSeg = needFullScan ? sndBuf.next : (firstUnsent != null ? firstUnsent : sndBuf);
            boolean recomputeMinResend = needFullScan;
            boolean nextHasMinResend = false;
            int nextMinResend = 0;
            boolean nextHasFastPending = false;

            for (KcpSegment segment = startSeg; segment != sndBuf; segment = segment.next) {
                int sendKind = 0; // 1 = initial, 2 = timeout retransmit, 3 = fast retransmit
                if (segment.xmit == 0) {
                    sendKind = 1;
                } else if (itimediff(now, segment.resendts) >= 0) {
                    sendKind = 2;
                } else if (segment.fastack >= resent && (segment.xmit <= fastlimit || fastlimit <= 0)) {
                    sendKind = 3;
                }

                if (sendKind != 0) {
                    int segLen = segment.dataLength();
                    int need = IKCP_OVERHEAD + segLen;
                    if ((pacingBudget >= 0 && pacingBudget < segLen)
                            || (sendGate != null && !sendGate.canEmit(need))) {
                        pacedOut = true;
                        recomputeMinResend = false; // stopped early; keep existing conservative bounds
                        if (sendKind == 3) {
                            nextHasFastPending = true;
                        }
                        break;
                    }

                    if (sendKind == 1) {
                        segment.xmit++;
                        segment.rto = rxRto;
                        segment.resendts = now + segment.rto + rtomin;
                        if (segment == firstUnsent) {
                            firstUnsent = (segment.next != sndBuf && segment.next.xmit == 0) ? segment.next : null;
                        }
                    } else if (sendKind == 2) {
                        segment.xmit++;
                        xmit++;
                        txRetransmitSegments++;
                        txRetransmitBytes += segLen;
                        if (nodelay == 0) {
                            segment.rto += Math.max(segment.rto, rxRto);
                        } else {
                            int step = nodelay < 2 ? segment.rto : rxRto;
                            segment.rto += step / 2;
                        }
                        if (segment.rto > IKCP_RTO_MAX) {
                            segment.rto = IKCP_RTO_MAX;
                        }
                        segment.resendts = now + segment.rto;
                        lost = true;
                    } else {
                        segment.xmit++;
                        segment.fastack = 0;
                        segment.resendts = now + segment.rto;
                        txFastRetransmitSegments++;
                        txFastRetransmitBytes += segLen;
                        change++;
                    }

                    if (!hasMinResendTs || itimediff(segment.resendts, minResendTs) < 0) {
                        minResendTs = segment.resendts;
                        hasMinResendTs = true;
                    }

                    segment.ts = now;
                    segment.wnd = wnd;
                    segment.una = rcvNxt;

                    if (cc != null) {
                        cc.onPacketSent(this, segment.sn, now, segLen, nsndBuf, segment.xmit);
                    }

                    if (out != null && out.readableBytes() + need > mtu) {
                        lastOutputHasInitial = outHasInitial;
                        lastOutputHasRetransmit = outHasRetransmit;
                        out = flushPacket(out);
                        outHasInitial = false;
                        outHasRetransmit = false;
                    }
                    if (out == null) {
                        out = allocPacketBuf();
                    }
                    if (sendKind == 1) {
                        outHasInitial = true;
                    } else {
                        outHasRetransmit = true;
                    }

                    encodeHeader(out, segment.conv, segment.cmd, segment.frg,
                            segment.wnd, segment.ts, segment.sn, segment.una, segLen);
                    if (segLen > 0) {
                        out.writeBytes(segment.data, segment.data.readerIndex(), segLen);
                    }
                    txDataSegments++;
                    txDataBytes += segLen;

                    if (pacingBudget >= 0) {
                        pacingBudget -= segLen;
                    }

                    if (segment.xmit >= deadLink) {
                        state = -1;
                    }
                }
                if (recomputeMinResend && segment.xmit > 0) {
                    if (!nextHasMinResend || itimediff(segment.resendts, nextMinResend) < 0) {
                        nextMinResend = segment.resendts;
                        nextHasMinResend = true;
                    }
                    if (segment.fastack >= resent && (segment.xmit <= fastlimit || fastlimit <= 0)) {
                        nextHasFastPending = true;
                    }
                }
            }
            if (recomputeMinResend) {
                hasMinResendTs = nextHasMinResend;
                minResendTs = nextMinResend;
                hasFastRetransmitPending = nextHasFastPending;
            } else if (nextHasFastPending) {
                hasFastRetransmitPending = true;
            }

            // 8. Flush remaining buffer
            lastOutputHasInitial = outHasInitial;
            lastOutputHasRetransmit = outHasRetransmit;
            out = flushPacket(out);
            lastOutputHasInitial = false;
            lastOutputHasRetransmit = false;
        } finally {
            lastOutputHasInitial = false;
            lastOutputHasRetransmit = false;
            if (out != null) {
                out.release();
            }
            if (sendGate != null) {
                sendGate.onFlushComplete();
            }
        }

        // 9. Update congestion window on fast retransmit / timeout
        if (change != 0 || lost || cwnd < 1) {
            applyFlushCongestionFeedback(change, lost, priorCwnd, resent);
        }
    }

    private ByteBuf flushControlCommands(ByteBuf out, int now, int wnd, int una) {
        int count = ackcount;
        if (count > 0) {
            for (int i = 0; i < count; i++) {
                if (out != null && out.readableBytes() + IKCP_OVERHEAD > mtu) {
                    out = flushPacket(out);
                }
                if (out == null) {
                    out = allocPacketBuf();
                }
                int base = i * 2;
                encodeHeader(out, conv, IKCP_CMD_ACK, 0, wnd, acklist[base + 1], acklist[base], una, 0);
                txAckCount++;
            }
            ackcount = 0;
        }
        if (rmtWnd == 0) {
            if (probeWait == 0) {
                probeWait = IKCP_PROBE_INIT;
                tsProbe = now + probeWait;
            } else if (itimediff(now, tsProbe) >= 0) {
                if (probeWait < IKCP_PROBE_INIT) {
                    probeWait = IKCP_PROBE_INIT;
                }
                probeWait += probeWait / 2;
                if (probeWait > IKCP_PROBE_LIMIT) {
                    probeWait = IKCP_PROBE_LIMIT;
                }
                tsProbe = now + probeWait;
                probe |= IKCP_ASK_SEND;
                zeroWindowProbes++;
            }
        } else {
            tsProbe = 0;
            probeWait = 0;
        }
        if (probe != 0) {
            if ((probe & IKCP_ASK_SEND) != 0) {
                if (out != null && out.readableBytes() + IKCP_OVERHEAD > mtu) {
                    out = flushPacket(out);
                }
                if (out == null) {
                    out = allocPacketBuf();
                }
                encodeHeader(out, conv, IKCP_CMD_WASK, 0, wnd, 0, 0, una, 0);
            }
            if ((probe & IKCP_ASK_TELL) != 0) {
                if (out != null && out.readableBytes() + IKCP_OVERHEAD > mtu) {
                    out = flushPacket(out);
                }
                if (out == null) {
                    out = allocPacketBuf();
                }
                encodeHeader(out, conv, IKCP_CMD_WINS, 0, wnd, 0, 0, una, 0);
            }
            probe = 0;
        }
        return out;
    }

    private void moveSendQueueToBuf(int now, int wnd, int flowWnd, int flightLimit, boolean sackFlight) {
        while (itimediff(sndNxt, sndUna + flowWnd) < 0 && (!sackFlight || nsndBuf < flightLimit)) {
            if (KcpSegment.isEmpty(sndQueue)) {
                break;
            }
            KcpSegment newseg = sndQueue.next;
            int segLen = newseg.dataLength();
            newseg.unlink();
            nsndQue--;
            sndQueueBytes -= segLen;
            KcpSegment.addTail(newseg, sndBuf);
            nsndBuf++;
            sndBufBytes += segLen;

            newseg.conv = conv;
            newseg.cmd = IKCP_CMD_PUSH;
            newseg.wnd = wnd;
            newseg.ts = now;
            newseg.sn = sndNxt++;
            newseg.una = rcvNxt;
            newseg.resendts = now;
            newseg.rto = rxRto;
            newseg.fastack = 0;
            newseg.xmit = 0;
            if (firstUnsent == null) {
                firstUnsent = newseg;
            }
        }
    }

    private void applyFlushCongestionFeedback(int change, boolean lost, int priorCwnd, int resent) {
        if (change != 0) {
            if (cc != null) {
                cc.onFastRetransmit(this, change, nsndBuf, priorCwnd);
            } else {
                int inflight = sndNxt - sndUna;
                ssthresh = inflight / 2;
                if (ssthresh < IKCP_THRESH_MIN) {
                    ssthresh = IKCP_THRESH_MIN;
                }
                cwnd = ssthresh + resent;
                incr = cwnd * mss;
            }
        }
        if (lost) {
            if (cc != null) {
                cc.onTimeout(this, priorCwnd);
            } else {
                ssthresh = priorCwnd / 2;
                if (ssthresh < IKCP_THRESH_MIN) {
                    ssthresh = IKCP_THRESH_MIN;
                }
                cwnd = 1;
                incr = mss;
            }
        }
        if (cwnd < 1) {
            cwnd = 1;
            incr = mss;
        }
    }

    /**
     * Updates KCP state and flushes if the flush deadline has been reached (matches {@code ikcp_update}).
     */
    public void update(int current) {
        if (released) {
            return;
        }
        this.current = current;
        if (!updated) {
            updated = true;
            tsFlush = current;
        }
        int slap = itimediff(current, tsFlush);
        if (slap >= 10000 || slap < -10000) {
            tsFlush = current;
            slap = 0;
        }
        if (slap >= 0) {
            tsFlush += interval;
            if (itimediff(current, tsFlush) >= 0) {
                tsFlush = current + interval;
            }
            flush();
            if (pacedOut && cc != null) {
                int paceDelay = Math.max(1, cc.nextPacingDelayMillis(this));
                if (paceDelay < interval) {
                    tsFlush = current + paceDelay;
                }
            }
        }
    }

    /**
     * Forces an immediate event-driven flush (updating {@code current} and advancing {@code tsFlush}),
     * used for low-latency first packets without relying on 1ms polling.
     */
    public void flushNow(int current) {
        if (released) {
            return;
        }
        this.current = current;
        if (!updated) {
            updated = true;
        }
        tsFlush = current + interval;
        flush();
        if (pacedOut && cc != null) {
            int paceDelay = Math.max(2, cc.nextPacingDelayMillis(this));
            if (paceDelay < interval) {
                tsFlush = current + paceDelay;
            }
        }
    }

    public boolean isPacedOut() {
        return pacedOut;
    }

    /**
     * Returns the timestamp (ms) when {@link #update(int)} should next be called (matches {@code ikcp_check}),
     * honoring pacing refill delay when throttled so EventLoop timers never busy-spin at {@code 0ms}.
     */
    public int check(int current) {
        if (!updated) {
            return current;
        }
        int localTsFlush = tsFlush;
        if (itimediff(current, localTsFlush) >= 10000 || itimediff(current, localTsFlush) < -10000) {
            localTsFlush = current;
        }
        int paceMinDelay = 0;
        if (pacedOut && cc != null) {
            paceMinDelay = Math.max(1, cc.nextPacingDelayMillis(this));
        }
        if (itimediff(current, localTsFlush) >= 0) {
            return paceMinDelay > 0 ? current + Math.min(interval, paceMinDelay) : current;
        }
        int tmFlush = itimediff(localTsFlush, current);
        // P02/P04: update(current) will NOT invoke flush() until current >= tsFlush; returning < tsFlush
        // only causes 1ms no-op wakeups when a segment's resendts falls inside the current flush interval.
        int minimal = Math.min(tmFlush, interval);
        if (paceMinDelay > 0 && minimal < paceMinDelay && paceMinDelay <= interval) {
            minimal = paceMinDelay;
        }
        return current + minimal;
    }

    /**
     * Releases all queued segments, ByteBufs, and congestion-control state.
     */
    public void release() {
        if (released) {
            return;
        }
        released = true;
        if (sendGate != null && waitSnd() != 0) {
            sendGate.onBacklogChanged(false);
        }
        if (cc != null) {
            cc.release(this);
            cc = null;
        }
        int totalFreed = sndQueueBytes + sndBufBytes + rcvBufBytes + rcvQueueBytes;
        releaseQueue(sndBuf);
        releaseQueue(rcvBuf);
        releaseQueue(sndQueue);
        releaseQueue(rcvQueue);
        firstUnsent = null;
        hasMinResendTs = false;
        hasFastRetransmitPending = false;
        lastInputAckedAny = false;
        nrcvBuf = 0;
        nsndBuf = 0;
        nrcvQue = 0;
        nsndQue = 0;
        sndQueueBytes = 0;
        sndBufBytes = 0;
        rcvBufBytes = 0;
        rcvQueueBytes = 0;
        if (memoryHook != null && totalFreed > 0) {
            memoryHook.releaseBytes(totalFreed);
        }
        ackcount = 0;
        ackblock = 0;
        acklist = null;
    }

    private static void releaseQueue(KcpSegment head) {
        while (!KcpSegment.isEmpty(head)) {
            KcpSegment seg = head.next;
            seg.unlink();
            seg.recycle();
        }
    }
}
