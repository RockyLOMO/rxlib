package org.rx.net.transport.core.stream;

import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;

/**
 * KCP tuning profiles aligned with the RSS UDP-first plan (§6).
 * Note: {@code GAME_FEC} and {@code GAME_REPLICATION} intentionally share identical KCP parameters.
 */
public final class KcpProfileParams {
    public final String name;
    public final int nodelay;
    public final int intervalMillis;
    public final int fastResend;
    public final int minRtoMillis;
    public final int ackCoalesceMillis;
    public final boolean immediateAckOnFirstOrGap;
    public final boolean immediateFlushOnWrite;
    public final int initialInflightBytes;
    public final int maxInflightBytes;
    public final int maxResumeBufferBytes;
    public final int sndWnd;
    public final int rcvWnd;
    public final boolean usePacingCc;
    public final double bdpGain;

    public KcpProfileParams(String name, int nodelay, int intervalMillis, int fastResend,
                            int minRtoMillis, int ackCoalesceMillis,
                            boolean immediateAckOnFirstOrGap, boolean immediateFlushOnWrite,
                            int initialInflightBytes, int maxInflightBytes, int maxResumeBufferBytes,
                            int sndWnd, int rcvWnd, boolean usePacingCc, double bdpGain) {
        this.name = name;
        this.nodelay = nodelay;
        this.intervalMillis = intervalMillis;
        this.fastResend = fastResend;
        this.minRtoMillis = minRtoMillis;
        this.ackCoalesceMillis = ackCoalesceMillis;
        this.immediateAckOnFirstOrGap = immediateAckOnFirstOrGap;
        this.immediateFlushOnWrite = immediateFlushOnWrite;
        this.initialInflightBytes = initialInflightBytes;
        this.maxInflightBytes = maxInflightBytes;
        this.maxResumeBufferBytes = maxResumeBufferBytes;
        this.sndWnd = sndWnd;
        this.rcvWnd = rcvWnd;
        this.usePacingCc = usePacingCc;
        this.bdpGain = bdpGain;
    }

    public static KcpProfileParams daily() {
        return new KcpProfileParams(
                "daily",
                0,
                20,
                2,
                KcpCore.IKCP_RTO_MIN,
                10,
                false,
                false,
                64 * 1024,
                512 * 1024,
                512 * 1024,
                256,
                512,
                false,
                1.5
        );
    }

    public static KcpProfileParams weak() {
        return new KcpProfileParams(
                "weak",
                1,
                10,
                2,
                KcpCore.IKCP_RTO_NDL,
                8,
                false,
                true,
                128 * 1024,
                2 * 1024 * 1024,
                2 * 1024 * 1024,
                512,
                1024,
                true,
                2.0
        );
    }

    public static KcpProfileParams game() {
        return new KcpProfileParams(
                "game",
                1,
                10,
                1,
                KcpCore.IKCP_RTO_NDL,
                2,
                true,
                true,
                64 * 1024,
                512 * 1024,
                512 * 1024,
                256,
                512,
                true,
                1.5
        );
    }

    public static KcpProfileParams forProfile(RssProfile profile) {
        if (profile == null) {
            throw new IllegalArgumentException("profile is null");
        }
        switch (profile) {
            case DAILY:
                return daily();
            case WEAK:
                return weak();
            case GAME_FEC:
            case GAME_REPLICATION:
                return game();
            default:
                throw new IllegalArgumentException("Profile does not use KCP reliable UDP: " + profile);
        }
    }

    public KcpProfileParams withUsePacingCc(boolean enabled) {
        return new KcpProfileParams(name, nodelay, intervalMillis, fastResend, minRtoMillis,
                ackCoalesceMillis, immediateAckOnFirstOrGap, immediateFlushOnWrite,
                initialInflightBytes, maxInflightBytes, maxResumeBufferBytes,
                sndWnd, rcvWnd, enabled, bdpGain);
    }

    public KcpProfileParams withBudgets(int initInflight, int maxInflight, int maxResume) {
        return new KcpProfileParams(name, nodelay, intervalMillis, fastResend, minRtoMillis,
                ackCoalesceMillis, immediateAckOnFirstOrGap, immediateFlushOnWrite,
                initInflight, maxInflight, maxResume, sndWnd, rcvWnd, usePacingCc, bdpGain);
    }
}
