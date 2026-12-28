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
    // Smooth BBR probe/drain/cruise cycle: +25% probe followed by 0.88x drain to clear micro-queues.
    private static final double[] PROBE_GAINS = {1.25, 0.88, 1.06, 1.03, 1.00, 1.00};
    private static final double MAX_EFFECTIVE_WIRE_OVERHEAD = 2.35;
    private static final double MAX_CONGESTED_WIRE_OVERHEAD = 1.50;
    private static final double MAX_HIGH_RATE_PROBE_COMBINED_GAIN = 1.75;
    private static final int STARTUP_STALL_ROUNDS_TO_EXIT = 5;
    private static final long SHARED_PACING_FLOOR_BYTES_PER_SEC = 256L * 1024L;
    private static final long PEAK_CAP_MIN_PACING_BYTES_PER_SEC = 1024L * 1024L;
    private static final double IDLE_REENTER_STARTUP_THRESHOLD_BPS = 2.0 * 1024.0 * 1024.0;

    private final SendBudget sendBudget;
    private final double bdpGain;
    private final int minStreamCwnd;
    private final int maxStreamCwnd;
    private final boolean lowLatencyMode;
    private final LongSupplier clockMillis;
    private final IntSupplier activeBulkStreamCountSupplier;

    private final DeliveryRateWindow deliveryRate = new DeliveryRateWindow();
    private final PathCongestionSignals signals;

    private long roundDeliveredBytes;
    private long roundStartMillis = -1L;
    private long lastBulkAckMillis = -1L;
    private boolean hasSeenFirstAck;
    private boolean roundAppLimited;
    private boolean roundHadFullFlight;
    private int lastKnownMss = 1100;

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
        this.signals = new PathCongestionSignals(lowLatencyMode, true);
    }

    public SendBudget sendBudget() {
        return sendBudget;
    }

    public double deliveryRateBytesPerSec() {
        return deliveryRate.peak();
    }

    public int minRttMillis() {
        return signals.minRttMillis();
    }

    public int effectiveSrttMillis() {
        return signals.effectiveSrttMillis();
    }

    public int queueDelayMillis() {
        return signals.queueDelayMillis();
    }

    public long pacingRateBytesPerSec() {
        return sendBudget.rateBytesPerSec();
    }

    public KcpCongestionControl newStreamAdapter(int streamMaxCwnd) {
        return new StreamAdapter(Math.max(minStreamCwnd, Math.min(maxStreamCwnd, streamMaxCwnd)));
    }

    private int effectiveMinRtt() {
        return signals.effectiveMinRtt();
    }

    private boolean isCongested(int mss) {
        return signals.isCongested(mss);
    }

    private void recordDeliveredBytes(int ackedBytes, int mss, boolean bulkFlight) {
        if (ackedBytes <= 0) {
            return;
        }
        lastKnownMss = mss;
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
            updateSharedPacingRate(mss);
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
        // must re-anchor the sample window cleanly without poisoning the delivery peak or leaving sendBudget starved!
        if (elapsed > idleGapThreshold || bulkResumedAfterTrickle) {
            roundStartMillis = now;
            roundDeliveredBytes = ackedBytes;
            roundAppLimited = !bulkFlight;
            roundHadFullFlight = bulkFlight;
            if (!isCongested(mss)) {
                probeCycleIndex = 0;
                if (deliveryRate.peak() < IDLE_REENTER_STARTUP_THRESHOLD_BPS) {
                    inStartup = true;
                    startupStallRounds = 0;
                    startupBestRate = 0.0;
                    sendBudget.setRateBytesPerSec(Math.max(sendBudget.rateBytesPerSec(), 2_000L * 1024L));
                }
            }
            updateSharedPacingRate(mss);
            return;
        }
        roundDeliveredBytes += ackedBytes;
        if (elapsed >= sampleWindow) {
            double prevMax = deliveryRate.peak();
            double roundRate = roundDeliveredBytes * 1000.0 / elapsed;
            boolean effectiveAppLimited = deliveryRate.recordRound(roundDeliveredBytes, elapsed, mss,
                    roundAppLimited || !roundHadFullFlight);
            boolean congestedNow = isCongested(mss);
            if (signals.isLossCongested(mss) && !effectiveAppLimited
                    && sendBudget.rateBytesPerSec() >= PEAK_CAP_MIN_PACING_BYTES_PER_SEC) {
                deliveryRate.capPeakOnCongestion(roundRate);
            }
            if (inStartup) {
                boolean rateGrowing = deliveryRate.peak() >= startupBestRate * 1.15;
                boolean startupAboveFloor = deliveryRate.peak() >= PEAK_CAP_MIN_PACING_BYTES_PER_SEC;
                if (congestedNow || (startupAboveFloor
                        && signals.isStartupLossExit(mss, !rateGrowing && !effectiveAppLimited))) {
                    inStartup = false;
                    probeCycleIndex = 1; // enter drain immediately after startup overshoot
                } else if (rateGrowing) {
                    startupBestRate = deliveryRate.peak();
                    startupStallRounds = 0;
                } else if (!effectiveAppLimited) {
                    startupStallRounds++;
                    if (startupStallRounds >= STARTUP_STALL_ROUNDS_TO_EXIT) {
                        inStartup = false;
                        probeCycleIndex = 2; // clean stall exit enters cruise (not drain)
                        lastCycleAdvanceMillis = now;
                    }
                }
            } else if (!congestedNow && !signals.isElevatedLoss(mss)
                    && prevMax > 0.0 && prevMax < IDLE_REENTER_STARTUP_THRESHOLD_BPS
                    && deliveryRate.peak() >= prevMax * 1.25) {
                // Only re-enter 2.0x Startup when climbing out of a low-rate floor (< 2 MiB/s);
                // at higher speeds, PROBE_GAINS[0] (+35% per cycle) ramps smoothly without 3x router blasts.
                inStartup = true;
                startupBestRate = deliveryRate.peak();
                startupStallRounds = 0;
            }
            signals.onDeliveryRoundComplete(now);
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
        updateSharedPacingRate(mss);
    }

    private void updateSharedPacingRate(int mss) {
        if (deliveryRate.peak() <= 0.0) {
            return;
        }
        sendBudget.setRateBytesPerSec(sharedPacingTarget(isCongested(mss), mss));
    }

    private long sharedPacingTarget(boolean congested, int mss) {
        double pacingGain;
        if (congested) {
            pacingGain = lowLatencyMode ? 0.72 : 0.82;
        } else if (inStartup) {
            pacingGain = Math.min(2.0, bdpGain);
        } else {
            pacingGain = PROBE_GAINS[probeCycleIndex];
            if (pacingGain > 1.05 && signals.isElevatedLoss(mss)) {
                pacingGain = 1.05;
            }
        }
        double wireCap = congested ? MAX_CONGESTED_WIRE_OVERHEAD : MAX_EFFECTIVE_WIRE_OVERHEAD;
        double rawWireMult = congested
                ? sendBudget.structuralWireOverheadMultiplier()
                : sendBudget.wireOverheadMultiplier();
        double wireMult = Math.min(wireCap, rawWireMult);
        double combinedGain = wireMult * pacingGain;
        if (inStartup && !congested) {
            // Prevent Startup 2.0x * wireMult (up to 2.35x) from blasting 4.7x into a bottleneck router.
            combinedGain = Math.min(2.4, combinedGain);
        } else if (!congested && deliveryRate.peak() >= IDLE_REENTER_STARTUP_THRESHOLD_BPS) {
            // Bound PROBE_BW wire overshoot at high speeds (>= 2 MiB/s) so parity+retx wireMult * probeGain
            // never blasts 2x+ above link capacity and triggers full-flight RTO storms.
            combinedGain = Math.min(MAX_HIGH_RATE_PROBE_COMBINED_GAIN, combinedGain);
        }
        long targetRate = Math.round(deliveryRate.peak() * combinedGain);
        if (inStartup && !congested) {
            targetRate = Math.max(targetRate, sendBudget.rateBytesPerSec());
        }
        return Math.max(SHARED_PACING_FLOOR_BYTES_PER_SEC, targetRate);
    }

    private int computeFairStreamCwnd(KcpCore kcp, int streamMaxCap, int ackedSegs) {
        int mss = Math.max(1, kcp.mss());
        int active = Math.max(1, activeBulkStreamCountSupplier.getAsInt());
        int startupGrow = Math.max(2, ackedSegs);
        if (deliveryRate.peak() <= 0.0) {
            int init = Math.max(minStreamCwnd, Math.min(streamMaxCap, kcp.cwnd() + startupGrow));
            return kcp.rmtWnd() > 0 ? Math.min(init, kcp.rmtWnd()) : init;
        }
        boolean congested = isCongested(mss);
        double cwndGain = congested ? 1.0
                : ((inStartup || probeCycleIndex == 0) ? Math.min(2.25, bdpGain * 1.125) : bdpGain);
        // Floor BDP RTT at 20ms so 1ms LAN/loopback links with 8-10ms KCP/ACK batching never collapse cwnd to ~14 segs.
        int rtt = Math.max(20, effectiveMinRtt());
        double totalBdpBytes = (deliveryRate.peak() * rtt) / 1000.0;
        double totalBdpSegs = (totalBdpBytes * cwndGain) / mss;
        // Fair share per active stream, with headroom (+8 segs) so light/bursty streams stay snappy
        int fairTarget = (int) Math.ceil(totalBdpSegs / active) + 8;
        if (inStartup && !congested) {
            fairTarget = Math.max(fairTarget, Math.min(kcp.sndWnd(), kcp.cwnd() + startupGrow));
        }
        int bounded = Math.max(minStreamCwnd, Math.min(streamMaxCap, Math.min(kcp.sndWnd(), fairTarget)));
        if (kcp.rmtWnd() > 0) {
            bounded = Math.min(bounded, kcp.rmtWnd());
        }
        return Math.max(1, bounded);
    }

    // Track per-segment retransmit ratios without charging SendBudget (only UdpPacingScheduler
    // charges sealed outer wire bytes at UDP exit to prevent double charging).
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
            if (next > this.streamMaxCap && !isCongested(lastKnownMss)) {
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
            int mss = Math.max(1, kcp.mss());
            lastKnownMss = mss;
            signals.recordRtt(rtt, kcp.srtt(), clockMillis.getAsLong(), mss);
        }

        @Override
        public void onPacketSent(KcpCore kcp, int sn, int ts, int len, int inflight, int xmit) {
            signals.recordPacketSent(len, xmit, clockMillis.getAsLong());
        }

        @Override
        public void onAppLimited(KcpCore kcp, int inflight) {
            // P04: Mark session round app-limited when lone bulk stream (or lightly-loaded session) has no
            // backlog so idle/ping/slow-source samples do not overwrite the delivery peak or stall Startup!
            if (activeBulkStreamCountSupplier.getAsInt() <= 1 || inflight < Math.max(4, kcp.cwnd() >>> 2)) {
                roundAppLimited = true;
            }
        }

        @Override
        public void onAck(KcpCore kcp, int ackedSegs, int ackedBytes, int priorInFlight) {
            if (!initialized) {
                init(kcp);
            }
            int mss = Math.max(1, kcp.mss());
            boolean bulkFlight = DeliveryRateWindow.isBulkFlight(priorInFlight, kcp.cwnd(), ackedBytes, mss);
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
            int mss = Math.max(1, kcp.mss());
            boolean lossCongested = signals.isLossCongested(mss) || (inStartup && signals.isStartupLossExit(mss, false));
            if (lossCongested || signals.isQueueCongested()) {
                int trimmed = Math.max(minStreamCwnd, (priorCwnd * 7) / 8);
                kcp.setCwnd(trimmed);
                kcp.setIncr(trimmed * mss);
                inStartup = false;
                if (lossCongested) {
                    long now = clockMillis.getAsLong();
                    long cooldown = Math.max(200L, effectiveMinRtt());
                    probeCycleIndex = 1;
                    if (deliveryRate.peak() > 0.0
                            && (lastTimeoutBackoffMillis < 0L || (now - lastTimeoutBackoffMillis) >= cooldown)) {
                        lastTimeoutBackoffMillis = now;
                        sendBudget.backoffRateBytesPerSec(sharedPacingTarget(true, mss));
                    }
                } else {
                    probeCycleIndex = 2;
                }
            } else {
                int cwnd = computeFairStreamCwnd(kcp, streamMaxCap, 0);
                kcp.setCwnd(cwnd);
                kcp.setIncr(cwnd * mss);
            }
        }

        @Override
        public void onTimeout(KcpCore kcp, int priorCwnd) {
            int mss = Math.max(1, kcp.mss());
            long now = clockMillis.getAsLong();
            long cooldown = Math.max(200L, effectiveMinRtt());
            if (isCongested(mss) || (inStartup && signals.isStartupLossExit(mss, false))) {
                int backedOff = Math.max(minStreamCwnd, (priorCwnd * 3) / 4);
                kcp.setCwnd(backedOff);
                kcp.setIncr(backedOff * mss);
                // Rate-limit shared SendBudget backoff to at most ONCE per RTT across all sibling streams
                // so 4-32 concurrent streams on a lossy WAN never stack 0.72^N collapse in one RTT!
                if (lastTimeoutBackoffMillis < 0L || (now - lastTimeoutBackoffMillis) >= cooldown) {
                    lastTimeoutBackoffMillis = now;
                    inStartup = false;
                    probeCycleIndex = 1;
                    if (deliveryRate.peak() > 0.0) {
                        sendBudget.backoffRateBytesPerSec(sharedPacingTarget(true, mss));
                    }
                }
            } else {
                int gentle = Math.max(minStreamCwnd, (priorCwnd * 7) / 8);
                kcp.setCwnd(gentle);
                kcp.setIncr(gentle * mss);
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
