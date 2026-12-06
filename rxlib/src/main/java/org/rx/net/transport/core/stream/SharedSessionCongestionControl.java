package org.rx.net.transport.core.stream;

import org.rx.net.transport.core.internal.vendor.kcp.KcpCongestionControl;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Shared peer/session-level BDP pacing congestion controller for Scheme B multiplexed streams (T08).
 *
 * <p>Rather than instantiating N independent BDP controllers (which would sum to N*capacity and cause
 * severe self-congestion/retransmit amplification on {@code weak} links), all sibling streams on one
 * {@code MultiplexTransportSession} feed ACK/RTT observations into ONE shared {@link SharedSessionCongestionControl}
 * owning the session's single {@link SendBudget}:
 * <ul>
 *   <li>Aggregates delivered bytes across all sibling streams over matched RTT windows to measure the true
 *       peer/carrier delivery rate.</li>
 *   <li>Drives ONE shared {@link SendBudget} pacing rate so 4–32 concurrent streams stay within carrier capacity.</li>
 *   <li>Assigns each stream a fair share of session BDP cwnd ({@code totalBdp / activeStreams}, with smooth
 *       elasticity so a lone active stream gets 100% of session BDP!).</li>
 * </ul>
 * Event-loop confined to the owning session's EventLoop.</p>
 */
public final class SharedSessionCongestionControl {
    private static final int MIN_RTT_WINDOW_MILLIS = 10_000;
    private static final int RATE_WINDOW_SLOTS = 8;
    // Balanced BBR probe/drain/cruise cycle: +35%/+15% probe, 0.92x drain, 1.05x cruise headroom under loss.
    private static final double[] PROBE_GAINS = {1.35, 1.15, 0.92, 1.05, 1.05, 1.0};
    private static final double MAX_EFFECTIVE_WIRE_OVERHEAD = 2.35;
    private static final double MAX_CONGESTED_WIRE_OVERHEAD = 1.50;
    private static final int STARTUP_STALL_ROUNDS_TO_EXIT = 5;
    private static final long SHARED_PACING_FLOOR_BYTES_PER_SEC = 256L * 1024L;
    private static final double IDLE_REENTER_STARTUP_THRESHOLD_BPS = 2.0 * 1024.0 * 1024.0;

    private final SendBudget sendBudget;
    private final double bdpGain;
    private final int minStreamCwnd;
    private final int maxStreamCwnd;
    private final boolean lowLatencyMode;
    private final LongSupplier clockMillis;
    private final IntSupplier activeBulkStreamCountSupplier;

    private final double[] rateSamples = new double[RATE_WINDOW_SLOTS];
    private int rateSampleCursor;
    private int rateSampleCount;

    private int minRttMillis = Integer.MAX_VALUE;
    private long minRttObservedMillis = -1L;
    private int latestSrttMillis;
    private int latestQueueDelayMillis;
    // R4.12: 2-slot sliding recent-min RTT window (~1 RTT, >=200ms per slot) isolates true standing
    // router queue buildup (which shifts ALL packets up) from 20-30% random WAN loss + RS FEC recovery
    // tail RTT spikes (which only delay recovered shards while directly-arrived packets stay near minRtt).
    private int curWindowMinRtt = Integer.MAX_VALUE;
    private int prevWindowMinRtt = Integer.MAX_VALUE;
    private long curWindowStartMillis = -1L;

    private long roundDeliveredBytes;
    private long roundStartMillis = -1L;
    private long lastBulkAckMillis = -1L;
    private boolean hasSeenFirstAck;
    private boolean roundAppLimited;
    private boolean roundHadFullFlight;
    private double maxDeliveryRateBytesPerSec;

    private int probeCycleIndex;
    private long lastCycleAdvanceMillis = -1L;
    private long lastTimeoutBackoffMillis = -1L;
    private boolean inStartup = true;
    private int startupStallRounds;
    private double startupBestRate;

    public SharedSessionCongestionControl(SendBudget sendBudget, double bdpGain,
                                          int minStreamCwnd, int maxStreamCwnd, boolean lowLatencyMode,
                                          LongSupplier clockMillis, IntSupplier activeBulkStreamCountSupplier) {
        this.sendBudget = sendBudget;
        this.bdpGain = Math.max(1.1, Math.min(3.0, bdpGain));
        this.minStreamCwnd = Math.max(8, minStreamCwnd);
        this.maxStreamCwnd = Math.max(this.minStreamCwnd, maxStreamCwnd);
        this.lowLatencyMode = lowLatencyMode;
        this.clockMillis = clockMillis == null ? () -> System.nanoTime() / 1_000_000L : clockMillis;
        this.activeBulkStreamCountSupplier = activeBulkStreamCountSupplier == null ? () -> 1 : activeBulkStreamCountSupplier;
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    public double deliveryRateBytesPerSec() {
        return maxDeliveryRateBytesPerSec;
    }

    public int minRttMillis() {
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    public int effectiveSrttMillis() {
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return minRttMillis == Integer.MAX_VALUE ? 0 : minRttMillis;
    }

    public int queueDelayMillis() {
        return latestQueueDelayMillis;
    }

    public long pacingRateBytesPerSec() {
        return sendBudget.rateBytesPerSec();
    }

    public KcpCongestionControl newStreamAdapter(int streamMaxCwnd) {
        return new StreamAdapter(Math.max(minStreamCwnd, Math.min(maxStreamCwnd, streamMaxCwnd)));
    }

    private int effectiveMinRtt() {
        if (minRttMillis != Integer.MAX_VALUE && minRttMillis > 0) {
            return minRttMillis;
        }
        if (latestSrttMillis > 0) {
            return latestSrttMillis;
        }
        return 50;
    }

    private boolean isQueueCongested() {
        int rtt = effectiveMinRtt();
        int threshold = lowLatencyMode ? Math.max(15, rtt / 4) : Math.max(40, rtt / 2);
        return latestQueueDelayMillis > threshold;
    }

    private void recordRttSample(int rtt, int srtt) {
        if (rtt <= 0) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (latestSrttMillis <= 0) {
            latestSrttMillis = srtt > 0 ? srtt : rtt;
        } else {
            // Shared EWMA across sibling streams so one stream's lossy/RS-recovered sample
            // does not falsely overwrite session SRTT and trigger false queue-congestion collapse.
            latestSrttMillis = (latestSrttMillis * 7 + rtt) / 8;
        }
        boolean expired = minRttObservedMillis < 0L || (now - minRttObservedMillis) >= MIN_RTT_WINDOW_MILLIS;
        if (expired || rtt <= minRttMillis) {
            minRttMillis = rtt;
            minRttObservedMillis = now;
        }
        long winMs = Math.max(200L, Math.min(500L, effectiveMinRtt()));
        if (curWindowStartMillis < 0L) {
            curWindowStartMillis = now;
            curWindowMinRtt = rtt;
            prevWindowMinRtt = Integer.MAX_VALUE;
        } else if ((now - curWindowStartMillis) >= winMs * 2L) {
            curWindowStartMillis = now;
            prevWindowMinRtt = Integer.MAX_VALUE;
            curWindowMinRtt = rtt;
        } else if ((now - curWindowStartMillis) >= winMs) {
            prevWindowMinRtt = curWindowMinRtt;
            curWindowMinRtt = rtt;
            curWindowStartMillis = now;
        } else if (rtt < curWindowMinRtt) {
            curWindowMinRtt = rtt;
        }
        int recentMin = Math.min(curWindowMinRtt, prevWindowMinRtt);
        latestQueueDelayMillis = recentMin == Integer.MAX_VALUE ? 0 : Math.max(0, recentMin - minRttMillis);
    }

    private void recordDeliveredBytes(int ackedBytes, int mss, boolean bulkFlight) {
        if (ackedBytes <= 0) {
            return;
        }
        long now = clockMillis.getAsLong();
        sendBudget.recordDeliveredBytes(ackedBytes, now);
        if (!hasSeenFirstAck) {
            hasSeenFirstAck = true;
            roundStartMillis = now;
            lastCycleAdvanceMillis = now;
            roundDeliveredBytes = ackedBytes;
            roundAppLimited = !bulkFlight;
            roundHadFullFlight = bulkFlight;
            if (bulkFlight) {
                lastBulkAckMillis = now;
            }
            updateSharedPacingRate();
            return;
        }
        int rtt = effectiveMinRtt();
        int sampleWindow = Math.max(40, Math.min(Math.max(rtt, 50), 500));
        long elapsed = now - roundStartMillis;
        long idleGapThreshold = Math.max(2_000L, sampleWindow * 4L);
        boolean bulkResumedAfterTrickle = bulkFlight && lastBulkAckMillis > 0L
                && (now - lastBulkAckMillis) > idleGapThreshold;
        if (bulkFlight) {
            lastBulkAckMillis = now;
            roundHadFullFlight = true;
        }
        // P04/R4.8: Long idle gap OR transition from reverse-direction DELIVERY_ACK trickle back to bulk upload
        // must re-anchor the sample window cleanly without poisoning rateSamples or leaving sendBudget starved!
        if (elapsed > idleGapThreshold || bulkResumedAfterTrickle) {
            roundStartMillis = now;
            roundDeliveredBytes = ackedBytes;
            roundAppLimited = !bulkFlight;
            roundHadFullFlight = bulkFlight;
            if (!isQueueCongested()) {
                probeCycleIndex = 0;
                if (maxDeliveryRateBytesPerSec < IDLE_REENTER_STARTUP_THRESHOLD_BPS) {
                    inStartup = true;
                    startupStallRounds = 0;
                    startupBestRate = 0.0;
                    sendBudget.setRateBytesPerSec(Math.max(sendBudget.rateBytesPerSec(), 2_000L * 1024L));
                }
            }
            updateSharedPacingRate();
            return;
        }
        roundDeliveredBytes += ackedBytes;
        if (elapsed >= sampleWindow) {
            double measuredRate = (roundDeliveredBytes * 1000.0) / Math.max(1L, elapsed);
            // R4.8: Reverse-direction 10B DELIVERY_ACK / tiny control trickle segments (< 4*MSS or never full-flight)
            // are strictly app-limited and MUST NEVER overwrite rateSamples[] or collapse sendBudget to the 256 KiB/s floor!
            boolean effectiveAppLimited = roundAppLimited || !roundHadFullFlight
                    || roundDeliveredBytes < (long) mss * 4L;
            double prevMax = maxDeliveryRateBytesPerSec;
            if (!effectiveAppLimited || measuredRate >= maxDeliveryRateBytesPerSec) {
                recordRateSample(measuredRate);
            }
            if (inStartup) {
                if (maxDeliveryRateBytesPerSec >= startupBestRate * 1.15) {
                    startupBestRate = maxDeliveryRateBytesPerSec;
                    startupStallRounds = 0;
                } else if (!effectiveAppLimited) {
                    startupStallRounds++;
                    if (startupStallRounds >= STARTUP_STALL_ROUNDS_TO_EXIT) {
                        inStartup = false;
                    }
                }
            } else if (!isQueueCongested() && prevMax > 0.0 && measuredRate >= prevMax * 1.25) {
                // Newly discovered headroom during cruise/probe: re-enter startup cleanly to ramp quickly.
                inStartup = true;
                startupBestRate = maxDeliveryRateBytesPerSec;
                startupStallRounds = 0;
            }
            roundDeliveredBytes = 0L;
            roundStartMillis = now;
            roundAppLimited = false;
            roundHadFullFlight = false;
        }
        int cycleStep = Math.max(40, rtt);
        if (lastCycleAdvanceMillis < 0L || (now - lastCycleAdvanceMillis) >= cycleStep) {
            lastCycleAdvanceMillis = now;
            if (!inStartup) {
                probeCycleIndex = (probeCycleIndex + 1) % PROBE_GAINS.length;
            }
        }
        updateSharedPacingRate();
    }

    private void recordRateSample(double rateBytesPerSec) {
        rateSamples[rateSampleCursor] = rateBytesPerSec;
        rateSampleCursor = (rateSampleCursor + 1) % RATE_WINDOW_SLOTS;
        if (rateSampleCount < RATE_WINDOW_SLOTS) {
            rateSampleCount++;
        }
        double max = 0.0;
        for (int i = 0; i < rateSampleCount; i++) {
            if (rateSamples[i] > max) {
                max = rateSamples[i];
            }
        }
        maxDeliveryRateBytesPerSec = max;
    }

    private void updateSharedPacingRate() {
        if (maxDeliveryRateBytesPerSec <= 0.0) {
            return;
        }
        boolean congested = isQueueCongested();
        double pacingGain;
        if (congested) {
            pacingGain = lowLatencyMode ? 0.72 : 0.82;
        } else if (inStartup) {
            pacingGain = Math.min(2.0, bdpGain);
        } else {
            pacingGain = PROBE_GAINS[probeCycleIndex];
        }
        double wireCap = congested ? MAX_CONGESTED_WIRE_OVERHEAD : MAX_EFFECTIVE_WIRE_OVERHEAD;
        double wireMult = Math.min(wireCap, sendBudget.wireOverheadMultiplier());
        long targetRate = Math.round(maxDeliveryRateBytesPerSec * wireMult * pacingGain);
        if (inStartup && !congested) {
            targetRate = Math.max(targetRate, sendBudget.rateBytesPerSec());
        }
        sendBudget.setRateBytesPerSec(Math.max(SHARED_PACING_FLOOR_BYTES_PER_SEC, targetRate));
    }

    private int computeFairStreamCwnd(KcpCore kcp, int streamMaxCap, int ackedSegs) {
        int mss = Math.max(1, kcp.mss());
        int active = Math.max(1, activeBulkStreamCountSupplier.getAsInt());
        int startupGrow = Math.max(2, ackedSegs);
        if (maxDeliveryRateBytesPerSec <= 0.0) {
            int init = Math.max(minStreamCwnd, Math.min(streamMaxCap, kcp.cwnd() + startupGrow));
            return kcp.rmtWnd() > 0 ? Math.min(init, kcp.rmtWnd()) : init;
        }
        double cwndGain = isQueueCongested() ? 1.0
                : ((inStartup || probeCycleIndex == 0) ? Math.min(2.25, bdpGain * 1.125) : bdpGain);
        // Floor BDP RTT at 20ms so 1ms LAN/loopback links with 8-10ms KCP/ACK batching never collapse cwnd to ~14 segs.
        int rtt = Math.max(20, effectiveMinRtt());
        double totalBdpBytes = (maxDeliveryRateBytesPerSec * rtt) / 1000.0;
        double totalBdpSegs = (totalBdpBytes * cwndGain) / mss;
        // Fair share per active stream, with headroom (+8 segs) so light/bursty streams stay snappy
        int fairTarget = (int) Math.ceil(totalBdpSegs / active) + 8;
        if (inStartup && !isQueueCongested()) {
            fairTarget = Math.max(fairTarget, Math.min(kcp.sndWnd(), kcp.cwnd() + startupGrow));
        }
        int bounded = Math.max(minStreamCwnd, Math.min(streamMaxCap, Math.min(kcp.sndWnd(), fairTarget)));
        if (kcp.rmtWnd() > 0) {
            bounded = Math.min(bounded, kcp.rmtWnd());
        }
        return Math.max(1, bounded);
    }

    private final class StreamAdapter implements KcpCongestionControl {
        private int streamMaxCap;
        private boolean initialized;

        StreamAdapter(int streamMaxCap) {
            this.streamMaxCap = streamMaxCap;
        }

        @Override
        public String name() {
            return lowLatencyMode ? "shared-bdp-lowlat" : "shared-bdp";
        }

        @Override
        public void setMaxCwnd(int newMaxCwnd) {
            int next = Math.max(minStreamCwnd, Math.min(maxStreamCwnd, newMaxCwnd));
            if (next > this.streamMaxCap && !isQueueCongested()) {
                startupStallRounds = 0;
                probeCycleIndex = 0;
            }
            this.streamMaxCap = next;
        }

        @Override
        public void resetForNewEpoch() {
            this.initialized = false;
        }

        @Override
        public boolean init(KcpCore kcp) {
            int active = Math.max(1, activeBulkStreamCountSupplier.getAsInt());
            int fairInit = Math.max(minStreamCwnd, 216 / active);
            int desired = Math.min(kcp.cwnd(), fairInit);
            int initCwnd = Math.max(minStreamCwnd, Math.min(streamMaxCap, Math.min(kcp.sndWnd(), Math.max(16, desired))));
            kcp.setCwnd(initCwnd);
            kcp.setIncr(initCwnd * Math.max(1, kcp.mss()));
            this.initialized = true;
            return true;
        }

        @Override
        public void onRtt(KcpCore kcp, int rtt) {
            recordRttSample(rtt, kcp.srtt());
        }

        @Override
        public void onAppLimited(KcpCore kcp, int inflight) {
            // P04: Mark session round app-limited when lone bulk stream (or lightly-loaded session) has no
            // backlog so idle/ping/slow-source samples do not overwrite rateSamples or stall Startup!
            if (activeBulkStreamCountSupplier.getAsInt() <= 1 || inflight < Math.max(4, kcp.cwnd() >>> 2)) {
                roundAppLimited = true;
            }
        }

        @Override
        public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
            // Outer wire bytes are charged exclusively by UdpPacingScheduler at UDP exit.
        }

        @Override
        public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
            if (!initialized) {
                init(kcp);
            }
            int mss = Math.max(1, kcp.mss());
            boolean bulkFlight = priorInFlight >= Math.max(4, kcp.cwnd() >>> 1)
                    || ackedBytes >= mss * 4;
            if (priorInFlight >= Math.max(4, (kcp.cwnd() * 3) / 4)) {
                // At least one active sibling stream is genuinely cwnd-saturated in this window.
                roundAppLimited = false;
            }
            recordDeliveredBytes(ackedBytes, mss, bulkFlight);
            int cwnd = computeFairStreamCwnd(kcp, streamMaxCap, ackedSegs);
            kcp.setCwnd(cwnd);
            kcp.setIncr(cwnd * mss);
        }

        @Override
        public void onFastRetransmit(KcpCore kcp, int fastRetrans, int inflight, int priorCwnd) {
            if (isQueueCongested()) {
                int trimmed = Math.max(minStreamCwnd, (priorCwnd * 7) / 8);
                kcp.setCwnd(trimmed);
                kcp.setIncr(trimmed * Math.max(1, kcp.mss()));
                inStartup = false;
                probeCycleIndex = 2;
            } else {
                int cwnd = computeFairStreamCwnd(kcp, streamMaxCap, 0);
                kcp.setCwnd(cwnd);
                kcp.setIncr(cwnd * Math.max(1, kcp.mss()));
            }
        }

        @Override
        public void onTimeout(KcpCore kcp, int priorCwnd) {
            long now = clockMillis.getAsLong();
            long cooldown = Math.max(200L, effectiveMinRtt());
            if (isQueueCongested()) {
                int backedOff = Math.max(minStreamCwnd, (priorCwnd * 3) / 4);
                kcp.setCwnd(backedOff);
                kcp.setIncr(backedOff * Math.max(1, kcp.mss()));
                // Rate-limit shared SendBudget backoff to at most ONCE per RTT across all sibling streams
                // so 4-32 concurrent streams on a lossy WAN never stack 0.72^N collapse in one RTT!
                if (lastTimeoutBackoffMillis < 0L || (now - lastTimeoutBackoffMillis) >= cooldown) {
                    lastTimeoutBackoffMillis = now;
                    inStartup = false;
                    probeCycleIndex = 1;
                    if (maxDeliveryRateBytesPerSec > 0.0) {
                        double wireMult = Math.min(MAX_EFFECTIVE_WIRE_OVERHEAD, sendBudget.wireOverheadMultiplier());
                        long trimmed = Math.round(maxDeliveryRateBytesPerSec * wireMult * 0.85);
                        sendBudget.setRateBytesPerSec(Math.max(SHARED_PACING_FLOOR_BYTES_PER_SEC, trimmed));
                    }
                }
            } else {
                int gentle = Math.max(minStreamCwnd, (priorCwnd * 7) / 8);
                kcp.setCwnd(gentle);
                kcp.setIncr(gentle * Math.max(1, kcp.mss()));
            }
        }

        @Override
        public void onTick(KcpCore kcp) {
            if (!initialized) {
                init(kcp);
            }
            sendBudget.refill(clockMillis.getAsLong());
        }

        @Override
        public int pacingBudget(KcpCore kcp) {
            return sendBudget.availableBulkBytes(clockMillis.getAsLong());
        }

        @Override
        public int nextPacingDelayMillis(KcpCore kcp) {
            int segBytes = kcp.mss() + KcpCore.IKCP_OVERHEAD;
            int batchBytes = Math.max(segBytes, Math.min(8192, (int) (sendBudget.maxBurstBytes() * 0.5)));
            long ms = sendBudget.millisUntilBytesAvailable(batchBytes, clockMillis.getAsLong());
            return (int) Math.min(Integer.MAX_VALUE, Math.max(2L, ms));
        }
    }
}
