package org.rx.net.transport.core.path;

import java.io.Serializable;
import java.util.Objects;

/**
 * Immutable timing policy for latency-sensitive control streams (such as RSS RPC) over Native v4
 * reliable multiplexing. Kept separate from data-plane {@link PathHealthMonitor} defaults so control
 * failover never alters data-plane dead-timeout or probing behavior.
 */
public final class ControlTimingPolicy implements Serializable {
    private static final long serialVersionUID = 1L;

    public static final ControlTimingPolicy RPC_DEFAULT = new ControlTimingPolicy(
            "rpc-control-v1",
            600L,
            3,
            250L,
            750L,
            2,
            5_000L,
            30_000L,
            5_000L,
            200L,
            150L,
            500L
    );

    public final String policyId;
    public final long maxColdUdpWindowMillis;
    public final int coldUdpBudgetDivisor;
    public final long activeProbeIntervalMillis;
    public final long udpDeadTimeoutMillis;
    public final int minDeadProbes;
    public final long tcpRecoveryInitialMillis;
    public final long tcpRecoveryMaxMillis;
    public final long unconfirmedServerSessionTtlMillis;
    public final long hotOpenRetryInitialMillis;
    public final long switchRetryMillis;
    public final long tcpDialCooldownMillis;

    public ControlTimingPolicy(String policyId,
                               long maxColdUdpWindowMillis,
                               int coldUdpBudgetDivisor,
                               long activeProbeIntervalMillis,
                               long udpDeadTimeoutMillis,
                               int minDeadProbes,
                               long tcpRecoveryInitialMillis,
                               long tcpRecoveryMaxMillis,
                               long unconfirmedServerSessionTtlMillis,
                               long hotOpenRetryInitialMillis,
                               long switchRetryMillis,
                               long tcpDialCooldownMillis) {
        if (policyId == null || policyId.trim().isEmpty()) {
            throw new IllegalArgumentException("policyId is required");
        }
        if (maxColdUdpWindowMillis < 0L || coldUdpBudgetDivisor < 1) {
            throw new IllegalArgumentException("Invalid cold UDP window parameters");
        }
        if (activeProbeIntervalMillis < 10L || udpDeadTimeoutMillis < activeProbeIntervalMillis || minDeadProbes < 1) {
            throw new IllegalArgumentException("Invalid active probe / dead timeout parameters");
        }
        if (tcpRecoveryInitialMillis < 100L || tcpRecoveryMaxMillis < tcpRecoveryInitialMillis) {
            throw new IllegalArgumentException("Invalid TCP recovery parameters");
        }
        if (unconfirmedServerSessionTtlMillis < 500L || hotOpenRetryInitialMillis < 10L
                || switchRetryMillis < 20L || tcpDialCooldownMillis < 50L) {
            throw new IllegalArgumentException("Invalid control timing parameters");
        }
        this.policyId = policyId.trim();
        this.maxColdUdpWindowMillis = maxColdUdpWindowMillis;
        this.coldUdpBudgetDivisor = coldUdpBudgetDivisor;
        this.activeProbeIntervalMillis = activeProbeIntervalMillis;
        this.udpDeadTimeoutMillis = udpDeadTimeoutMillis;
        this.minDeadProbes = minDeadProbes;
        this.tcpRecoveryInitialMillis = tcpRecoveryInitialMillis;
        this.tcpRecoveryMaxMillis = tcpRecoveryMaxMillis;
        this.unconfirmedServerSessionTtlMillis = unconfirmedServerSessionTtlMillis;
        this.hotOpenRetryInitialMillis = hotOpenRetryInitialMillis;
        this.switchRetryMillis = switchRetryMillis;
        this.tcpDialCooldownMillis = tcpDialCooldownMillis;
    }

    public long computeColdUdpWindowMillis(long remainingBudgetMillis) {
        if (remainingBudgetMillis <= 0L || maxColdUdpWindowMillis == 0L) {
            return 0L;
        }
        return Math.min(maxColdUdpWindowMillis, remainingBudgetMillis / coldUdpBudgetDivisor);
    }

    @Override
    public int hashCode() {
        return Objects.hash(policyId, maxColdUdpWindowMillis, coldUdpBudgetDivisor,
                activeProbeIntervalMillis, udpDeadTimeoutMillis, minDeadProbes,
                tcpRecoveryInitialMillis, tcpRecoveryMaxMillis, unconfirmedServerSessionTtlMillis,
                hotOpenRetryInitialMillis, switchRetryMillis, tcpDialCooldownMillis);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ControlTimingPolicy)) {
            return false;
        }
        ControlTimingPolicy that = (ControlTimingPolicy) o;
        return maxColdUdpWindowMillis == that.maxColdUdpWindowMillis
                && coldUdpBudgetDivisor == that.coldUdpBudgetDivisor
                && activeProbeIntervalMillis == that.activeProbeIntervalMillis
                && udpDeadTimeoutMillis == that.udpDeadTimeoutMillis
                && minDeadProbes == that.minDeadProbes
                && tcpRecoveryInitialMillis == that.tcpRecoveryInitialMillis
                && tcpRecoveryMaxMillis == that.tcpRecoveryMaxMillis
                && unconfirmedServerSessionTtlMillis == that.unconfirmedServerSessionTtlMillis
                && hotOpenRetryInitialMillis == that.hotOpenRetryInitialMillis
                && switchRetryMillis == that.switchRetryMillis
                && tcpDialCooldownMillis == that.tcpDialCooldownMillis
                && policyId.equals(that.policyId);
    }

    @Override
    public String toString() {
        return "ControlTimingPolicy{" + policyId
                + ", coldMax=" + maxColdUdpWindowMillis
                + ", probe=" + activeProbeIntervalMillis
                + ", dead=" + udpDeadTimeoutMillis + "}";
    }
}
