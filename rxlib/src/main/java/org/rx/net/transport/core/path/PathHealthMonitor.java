package org.rx.net.transport.core.path;

import java.util.Random;

/**
 * Path liveness monitor enforcing the strict UDP-first fallback and recovery policy (§5).
 *
 * <p>Hard invariants:
 * <ul>
 *   <li>{@code udpDeadTimeoutMillis} must be in {@code [10000, 30000]} (default 20000ms).</li>
 *   <li>Idle sessions never trigger TCP fallback.</li>
 *   <li>High loss, high RTT, KCP timeouts, window full, FEC failures, or low throughput never trigger TCP fallback.</li>
 *   <li>Only verified, non-replayed authenticated UDP packets refresh liveness.</li>
 *   <li>Recovery from {@code TCP_ACTIVE} requires 2 consecutive independent challenge-response probes.</li>
 * </ul>
 * </p>
 */
public final class PathHealthMonitor {
    public static final long MIN_UDP_DEAD_TIMEOUT_MILLIS = 10_000L;
    public static final long DEFAULT_UDP_DEAD_TIMEOUT_MILLIS = 20_000L;
    public static final long MAX_UDP_DEAD_TIMEOUT_MILLIS = 30_000L;

    public static final long MIN_ACTIVE_PROBE_INTERVAL_MILLIS = 1_000L;
    public static final long DEFAULT_ACTIVE_PROBE_INTERVAL_MILLIS = 1_500L;
    public static final long MAX_ACTIVE_PROBE_INTERVAL_MILLIS = 2_000L;

    public static final long TCP_RECOVERY_INITIAL_MILLIS = 5_000L;
    public static final long TCP_RECOVERY_MAX_MILLIS = 30_000L;
    public static final int RECOVERY_REQUIRED_CONSECUTIVE = 2;

    private static final int ACTIVE_PROBE_SLOTS = 4;

    private final long udpDeadTimeoutMillis;
    private final long activeProbeIntervalMillis;
    private final int minDeadProbes;
    private final long recoveryInitialMillis;
    private final long recoveryMaxMillis;
    private final Random jitterRng;

    private long lastAuthUdpRxMillis;
    private long activityStartMillis = -1L;
    private long lastActiveProbeSentMillis = -1L;
    private int activeProbesSentInWindow;
    private boolean activeProbeAwaitingResponse;
    // Fixed zero-allocation ring of outstanding active/initial probe challenges, decoupled from RX liveness.
    private final long[] activeProbeChallenges = new long[ACTIVE_PROBE_SLOTS];
    private final long[] activeProbeSentMillis = new long[ACTIVE_PROBE_SLOTS];
    private final boolean[] activeProbePending = new boolean[ACTIVE_PROBE_SLOTS];
    private int activeProbeCursor;
    private long lastProbeRttMillis = -1L;
    private long probeTimeouts;

    // TCP_ACTIVE recovery probe state
    private long tcpRecoveryIntervalMillis = TCP_RECOVERY_INITIAL_MILLIS;
    private long nextTcpRecoveryProbeMillis = -1L;
    private int consecutiveRecoveryAcks;
    private long recoveryChallenge;
    private long recoveryProbeSentMillis = -1L;
    private boolean hasPendingRecoveryProbe;
    private boolean fastInitialPromotion;

    private boolean deterministicLocalUdpFailure;
    private String deterministicFailureReason;

    public PathHealthMonitor(long udpDeadTimeoutMillis, long activeProbeIntervalMillis, Random jitterRng) {
        this(udpDeadTimeoutMillis, activeProbeIntervalMillis, 2,
                TCP_RECOVERY_INITIAL_MILLIS, TCP_RECOVERY_MAX_MILLIS, jitterRng, true);
    }

    /** Creates an isolated control-stream health monitor without changing data-plane bounds or defaults. */
    public static PathHealthMonitor forControlPolicy(ControlTimingPolicy policy, Random jitterRng) {
        if (policy == null) {
            throw new IllegalArgumentException("policy is required");
        }
        return new PathHealthMonitor(policy.udpDeadTimeoutMillis, policy.activeProbeIntervalMillis,
                policy.minDeadProbes, policy.tcpRecoveryInitialMillis, policy.tcpRecoveryMaxMillis,
                jitterRng, false);
    }

    private PathHealthMonitor(long udpDeadTimeoutMillis, long activeProbeIntervalMillis,
                              int minDeadProbes, long recoveryInitialMillis, long recoveryMaxMillis,
                              Random jitterRng, boolean enforceDataBounds) {
        if (enforceDataBounds) {
            if (udpDeadTimeoutMillis < MIN_UDP_DEAD_TIMEOUT_MILLIS || udpDeadTimeoutMillis > MAX_UDP_DEAD_TIMEOUT_MILLIS) {
                throw new IllegalArgumentException("udpDeadTimeoutMillis must be within ["
                        + MIN_UDP_DEAD_TIMEOUT_MILLIS + ", " + MAX_UDP_DEAD_TIMEOUT_MILLIS + "]: " + udpDeadTimeoutMillis);
            }
            if (activeProbeIntervalMillis < MIN_ACTIVE_PROBE_INTERVAL_MILLIS
                    || activeProbeIntervalMillis > MAX_ACTIVE_PROBE_INTERVAL_MILLIS) {
                throw new IllegalArgumentException("activeProbeIntervalMillis must be within ["
                        + MIN_ACTIVE_PROBE_INTERVAL_MILLIS + ", " + MAX_ACTIVE_PROBE_INTERVAL_MILLIS + "]: "
                        + activeProbeIntervalMillis);
            }
        }
        this.udpDeadTimeoutMillis = udpDeadTimeoutMillis;
        this.activeProbeIntervalMillis = activeProbeIntervalMillis;
        this.minDeadProbes = Math.max(1, minDeadProbes);
        this.recoveryInitialMillis = Math.max(100L, recoveryInitialMillis);
        this.recoveryMaxMillis = Math.max(this.recoveryInitialMillis, recoveryMaxMillis);
        this.tcpRecoveryIntervalMillis = this.recoveryInitialMillis;
        this.jitterRng = jitterRng == null ? new Random() : jitterRng;
    }

    public PathHealthMonitor() {
        this(DEFAULT_UDP_DEAD_TIMEOUT_MILLIS, DEFAULT_ACTIVE_PROBE_INTERVAL_MILLIS, null);
    }

    public long udpDeadTimeoutMillis() {
        return udpDeadTimeoutMillis;
    }

    public long activeProbeIntervalMillis() {
        return activeProbeIntervalMillis;
    }

    public long lastAuthUdpRxMillis() {
        return lastAuthUdpRxMillis;
    }

    public long lastAuthUdpRxAgeMillis(long nowMillis) {
        if (lastAuthUdpRxMillis <= 0) {
            return -1L;
        }
        return Math.max(0L, nowMillis - lastAuthUdpRxMillis);
    }

    public long lastProbeRttMillis() {
        return lastProbeRttMillis;
    }

    public long probeTimeouts() {
        return probeTimeouts;
    }

    public boolean isDeterministicLocalUdpFailure() {
        return deterministicLocalUdpFailure;
    }

    public String deterministicFailureReason() {
        return deterministicFailureReason;
    }

    public void markDeterministicLocalUdpFailure(String reason) {
        this.deterministicLocalUdpFailure = true;
        this.deterministicFailureReason = reason == null ? "local-udp-unavailable" : reason;
    }

    public void clearDeterministicLocalUdpFailure() {
        this.deterministicLocalUdpFailure = false;
        this.deterministicFailureReason = null;
    }

    public void initAt(long nowMillis) {
        this.lastAuthUdpRxMillis = nowMillis;
    }

    /**
     * Records verified, non-replayed authenticated UDP reception (liveness only).
     * Intentionally decoupled from outstanding probe challenge tracking so interleaved
     * real data packets and delayed {@code PROBE_ACK} frames do not destroy RTT samples.
     * Unauthenticated or replayed packets MUST NEVER call this method.
     */
    public void onAuthenticatedUdpRx(long nowMillis) {
        this.lastAuthUdpRxMillis = nowMillis;
        this.activityStartMillis = -1L;
        this.activeProbesSentInWindow = 0;
        this.activeProbeAwaitingResponse = false;
    }

    /**
     * Records an authenticated {@code PROBE_ACK} echoing {@code challenge}.
     * Validates outstanding challenge and timestamp BEFORE clearing pending state and updating liveness;
     * unmatched, expired, or replayed challenges never pollute {@link #lastProbeRttMillis()}.
     *
     * @return {@code true} if the challenge matched an outstanding non-expired probe.
     */
    public boolean onAuthenticatedProbeAck(long nowMillis, long challenge, PathState state) {
        if (challenge == 0L) {
            return false;
        }
        if (state == PathState.TCP_ACTIVE) {
            if (hasPendingRecoveryProbe && challenge == recoveryChallenge && recoveryProbeSentMillis >= 0L) {
                long sent = recoveryProbeSentMillis;
                hasPendingRecoveryProbe = false;
                recoveryProbeSentMillis = -1L;
                long rtt = nowMillis - sent;
                if (rtt >= 0L && rtt <= Math.max(udpDeadTimeoutMillis, recoveryMaxMillis)) {
                    lastProbeRttMillis = rtt;
                }
                lastAuthUdpRxMillis = nowMillis;
                consecutiveRecoveryAcks++;
                if (consecutiveRecoveryAcks < RECOVERY_REQUIRED_CONSECUTIVE) {
                    // Promptly verify second independent challenge after a short spacing.
                    long spacing = fastInitialPromotion ? 250L : Math.min(1000L, activeProbeIntervalMillis);
                    nextTcpRecoveryProbeMillis = nowMillis + spacing;
                }
                return true;
            }
            return false;
        }
        long maxSampleAge = Math.max(udpDeadTimeoutMillis, recoveryMaxMillis);
        for (int i = 0; i < ACTIVE_PROBE_SLOTS; i++) {
            if (activeProbePending[i] && activeProbeChallenges[i] == challenge) {
                long sent = activeProbeSentMillis[i];
                activeProbePending[i] = false;
                activeProbeChallenges[i] = 0L;
                activeProbeSentMillis[i] = -1L;
                if (sent >= 0L) {
                    long rtt = nowMillis - sent;
                    if (rtt >= 0L && rtt <= maxSampleAge) {
                        lastProbeRttMillis = rtt;
                        onAuthenticatedUdpRx(nowMillis);
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    /**
     * Marks that the session currently has active outbound traffic or unacknowledged data.
     * Idle sessions reset the blackout tracking window and never time out to TCP.
     */
    public void updateActivity(long nowMillis, boolean hasActiveTrafficOrUnacked) {
        if (!hasActiveTrafficOrUnacked) {
            activityStartMillis = -1L;
            activeProbesSentInWindow = 0;
            activeProbeAwaitingResponse = false;
            return;
        }
        if (activityStartMillis < 0) {
            activityStartMillis = nowMillis;
        }
    }

    /**
     * Returns whether an active UDP liveness probe should be sent now (in {@code UDP_ACTIVE} or {@code UDP_SUSPECT}).
     */
    public boolean shouldSendActiveProbe(long nowMillis, boolean hasActiveTrafficOrUnacked) {
        updateActivity(nowMillis, hasActiveTrafficOrUnacked);
        if (!hasActiveTrafficOrUnacked) {
            return false;
        }
        long silenceSinceRx = nowMillis - Math.max(lastAuthUdpRxMillis, activityStartMillis);
        if (silenceSinceRx < activeProbeIntervalMillis) {
            return false;
        }
        if (lastActiveProbeSentMillis >= 0 && (nowMillis - lastActiveProbeSentMillis) < activeProbeIntervalMillis) {
            return false;
        }
        return true;
    }

    /**
     * Registers an outstanding probe challenge and send timestamp for RTT sampling without
     * advancing the active dead-timeout probe counter (used for initial/spontaneous probes).
     */
    public long recordOutstandingProbe(long nowMillis) {
        long challenge = nextChallenge();
        recordActiveProbeSlot(challenge, nowMillis);
        return challenge;
    }

    public long recordActiveProbeSent(long nowMillis) {
        if (activeProbeAwaitingResponse) {
            probeTimeouts++;
        }
        long challenge = nextChallenge();
        recordActiveProbeSlot(challenge, nowMillis);
        lastActiveProbeSentMillis = nowMillis;
        activeProbeAwaitingResponse = true;
        activeProbesSentInWindow++;
        return challenge;
    }

    private void recordActiveProbeSlot(long challenge, long nowMillis) {
        int slot = activeProbeCursor;
        activeProbeCursor = (activeProbeCursor + 1) & (ACTIVE_PROBE_SLOTS - 1);
        activeProbeChallenges[slot] = challenge;
        activeProbeSentMillis[slot] = nowMillis;
        activeProbePending[slot] = true;
    }

    private void clearActiveProbeSlots() {
        for (int i = 0; i < ACTIVE_PROBE_SLOTS; i++) {
            activeProbePending[i] = false;
            activeProbeChallenges[i] = 0L;
            activeProbeSentMillis[i] = -1L;
        }
        activeProbeAwaitingResponse = false;
    }

    /**
     * Returns whether UDP should enter {@code UDP_SUSPECT} (no auth RX for >= 2 probe intervals while active).
     */
    public boolean shouldEnterSuspect(long nowMillis, boolean hasActiveTrafficOrUnacked) {
        if (!hasActiveTrafficOrUnacked || activityStartMillis < 0) {
            return false;
        }
        long silent = nowMillis - Math.max(lastAuthUdpRxMillis, activityStartMillis);
        return activeProbesSentInWindow >= 1 && silent >= activeProbeIntervalMillis * 2L;
    }

    /**
     * Returns whether UDP is confirmed dead and must initiate {@code TCP_PREPARE}.
     */
    public boolean shouldFallbackToTcp(long nowMillis, boolean hasActiveTrafficOrUnacked) {
        if (deterministicLocalUdpFailure) {
            return true;
        }
        if (!hasActiveTrafficOrUnacked || activityStartMillis < 0) {
            return false;
        }
        if (activeProbesSentInWindow < minDeadProbes) {
            return false;
        }
        long windowStart = Math.max(lastAuthUdpRxMillis, activityStartMillis);
        return (nowMillis - windowStart) >= udpDeadTimeoutMillis;
    }

    /**
     * Initial connection timeout check in {@code UDP_CONNECTING}: never fails over on a single lost packet;
     * waits for full {@code udpDeadTimeoutMillis} (or deterministic local UDP failure).
     */
    public boolean shouldInitialConnectFallback(long nowMillis, long connectStartMillis, int helloAttempts) {
        if (deterministicLocalUdpFailure) {
            return true;
        }
        return helloAttempts >= minDeadProbes && (nowMillis - connectStartMillis) >= udpDeadTimeoutMillis;
    }

    /**
     * Enters {@code TCP_ACTIVE} recovery probe schedule (5s initial, exponential backoff to 30s with jitter).
     */
    public void enterTcpActive(long nowMillis) {
        fastInitialPromotion = false;
        tcpRecoveryIntervalMillis = recoveryInitialMillis;
        consecutiveRecoveryAcks = 0;
        hasPendingRecoveryProbe = false;
        recoveryProbeSentMillis = -1L;
        clearActiveProbeSlots();
        nextTcpRecoveryProbeMillis = nowMillis + withJitter(tcpRecoveryIntervalMillis);
    }

    /**
     * Schedules an immediate UDP recovery probe (used when a verified UDP path is freshly attached
     * to a deferred TCP-only session, while still requiring 2 consecutive authenticated challenges).
     */
    public void scheduleImmediateRecoveryProbe(long nowMillis) {
        deterministicLocalUdpFailure = false;
        deterministicFailureReason = null;
        fastInitialPromotion = true;
        tcpRecoveryIntervalMillis = 500L;
        consecutiveRecoveryAcks = 0;
        hasPendingRecoveryProbe = false;
        recoveryProbeSentMillis = -1L;
        nextTcpRecoveryProbeMillis = nowMillis;
    }

    public long peekFreshChallenge() {
        return nextChallenge();
    }

    public boolean shouldSendTcpRecoveryProbe(long nowMillis) {
        if (deterministicLocalUdpFailure) {
            return false;
        }
        return nextTcpRecoveryProbeMillis >= 0 && nowMillis >= nextTcpRecoveryProbeMillis;
    }

    public long recordTcpRecoveryProbeSent(long nowMillis) {
        if (hasPendingRecoveryProbe) {
            // Prior recovery probe went unanswered -> reset consecutive count and back off.
            probeTimeouts++;
            consecutiveRecoveryAcks = 0;
            tcpRecoveryIntervalMillis = Math.min(recoveryMaxMillis, tcpRecoveryIntervalMillis * 2L);
        }
        long challenge = nextChallenge();
        recoveryChallenge = challenge;
        recoveryProbeSentMillis = nowMillis;
        hasPendingRecoveryProbe = true;
        nextTcpRecoveryProbeMillis = nowMillis + withJitter(tcpRecoveryIntervalMillis);
        return challenge;
    }

    public boolean isUdpRecovered() {
        return consecutiveRecoveryAcks >= RECOVERY_REQUIRED_CONSECUTIVE;
    }

    public int consecutiveRecoveryAcks() {
        return consecutiveRecoveryAcks;
    }

    public void resetOnUdpActive(long nowMillis) {
        lastAuthUdpRxMillis = nowMillis;
        activityStartMillis = -1L;
        lastActiveProbeSentMillis = -1L;
        activeProbesSentInWindow = 0;
        clearActiveProbeSlots();
        hasPendingRecoveryProbe = false;
        recoveryProbeSentMillis = -1L;
        consecutiveRecoveryAcks = 0;
        tcpRecoveryIntervalMillis = recoveryInitialMillis;
        nextTcpRecoveryProbeMillis = -1L;
    }

    public long nextDeadlineMillis(long nowMillis, PathState state, boolean hasActiveTrafficOrUnacked) {
        if (state == PathState.CLOSED) {
            return -1L;
        }
        if (state == PathState.TCP_ACTIVE) {
            if (deterministicLocalUdpFailure || nextTcpRecoveryProbeMillis < 0) {
                return -1L;
            }
            return Math.max(0L, nextTcpRecoveryProbeMillis - nowMillis);
        }
        if (state == PathState.UDP_ACTIVE || state == PathState.UDP_SUSPECT) {
            if (!hasActiveTrafficOrUnacked || activityStartMillis < 0) {
                return -1L;
            }
            long nextProbe = lastActiveProbeSentMillis < 0
                    ? Math.max(lastAuthUdpRxMillis, activityStartMillis) + activeProbeIntervalMillis
                    : lastActiveProbeSentMillis + activeProbeIntervalMillis;
            long deadAt = Math.max(lastAuthUdpRxMillis, activityStartMillis) + udpDeadTimeoutMillis;
            long target = Math.min(nextProbe, deadAt);
            return Math.max(0L, target - nowMillis);
        }
        return -1L;
    }

    private long withJitter(long baseMillis) {
        // ±15% uniform jitter
        double factor = 0.85 + jitterRng.nextDouble() * 0.30;
        long floor = fastInitialPromotion ? 200L : 1000L;
        return Math.max(floor, Math.round(baseMillis * factor));
    }

    private long nextChallenge() {
        long v = jitterRng.nextLong();
        return v == 0L ? 1L : v;
    }
}
