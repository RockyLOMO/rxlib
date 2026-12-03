package org.rx.net.transport.core.stream;

import org.rx.net.rss.profile.RssProfile;
import org.rx.net.transport.core.internal.vendor.kcp.KcpCore;

/**
 * KCP tuning profiles aligned with the RSS UDP-first plan (§6 &amp; R4 Item 08 BDP window coordination).
 * Note: {@code GAME_FEC} and {@code GAME_REPLICATION} intentionally share identical KCP parameters.
 */
public final class KcpProfileParams {
    public static final int MAX_WIRE_WINDOW = 32_768; // safely inside KCP 16-bit unsigned wnd field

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
    public final int minSndWnd;
    public final int maxSndWnd;
    public final int minRcvWnd;
    public final int maxRcvWnd;
    public final boolean usePacingCc;
    public final double bdpGain;

    public KcpProfileParams(String name, int nodelay, int intervalMillis, int fastResend,
                            int minRtoMillis, int ackCoalesceMillis,
                            boolean immediateAckOnFirstOrGap, boolean immediateFlushOnWrite,
                            int initialInflightBytes, int maxInflightBytes, int maxResumeBufferBytes,
                            int sndWnd, int rcvWnd, boolean usePacingCc, double bdpGain) {
        this(name, nodelay, intervalMillis, fastResend, minRtoMillis, ackCoalesceMillis,
                immediateAckOnFirstOrGap, immediateFlushOnWrite, initialInflightBytes, maxInflightBytes,
                maxResumeBufferBytes, sndWnd, rcvWnd, Math.max(32, sndWnd / 2), sndWnd,
                Math.max(64, rcvWnd / 2), rcvWnd, usePacingCc, bdpGain);
    }

    public KcpProfileParams(String name, int nodelay, int intervalMillis, int fastResend,
                            int minRtoMillis, int ackCoalesceMillis,
                            boolean immediateAckOnFirstOrGap, boolean immediateFlushOnWrite,
                            int initialInflightBytes, int maxInflightBytes, int maxResumeBufferBytes,
                            int sndWnd, int rcvWnd, int minSndWnd, int maxSndWnd, int minRcvWnd, int maxRcvWnd,
                            boolean usePacingCc, double bdpGain) {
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
        this.sndWnd = Math.max(16, Math.min(MAX_WIRE_WINDOW, sndWnd));
        this.rcvWnd = Math.max(16, Math.min(MAX_WIRE_WINDOW, rcvWnd));
        this.minSndWnd = Math.max(16, Math.min(this.sndWnd, minSndWnd));
        this.maxSndWnd = Math.max(this.sndWnd, Math.min(MAX_WIRE_WINDOW, maxSndWnd));
        this.minRcvWnd = Math.max(32, Math.min(this.rcvWnd, minRcvWnd));
        this.maxRcvWnd = Math.max(this.rcvWnd, Math.min(MAX_WIRE_WINDOW, maxRcvWnd));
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
                128,
                512,
                256,
                1024,
                false,
                1.5
        );
    }

    public static KcpProfileParams weak() {
        return new KcpProfileParams(
                "weak",
                1,
                10,
                3,
                KcpCore.IKCP_RTO_NDL,
                8,
                false,
                true,
                256 * 1024,
                4 * 1024 * 1024,
                4 * 1024 * 1024,
                1024,
                1024,
                256,
                2048,
                512,
                2048,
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
                128,
                512,
                256,
                1024,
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
                sndWnd, rcvWnd, minSndWnd, maxSndWnd, minRcvWnd, maxRcvWnd, enabled, bdpGain);
    }

    public KcpProfileParams withBudgets(int initInflight, int maxInflight, int maxResume) {
        return new KcpProfileParams(name, nodelay, intervalMillis, fastResend, minRtoMillis,
                ackCoalesceMillis, immediateAckOnFirstOrGap, immediateFlushOnWrite,
                initInflight, maxInflight, maxResume, sndWnd, rcvWnd, minSndWnd, maxSndWnd,
                minRcvWnd, maxRcvWnd, usePacingCc, bdpGain);
    }

    public KcpProfileParams withWindowBounds(int initSndWnd, int maxSndWnd, int initRcvWnd, int maxRcvWnd) {
        return new KcpProfileParams(name, nodelay, intervalMillis, fastResend, minRtoMillis,
                ackCoalesceMillis, immediateAckOnFirstOrGap, immediateFlushOnWrite,
                initialInflightBytes, maxInflightBytes, maxResumeBufferBytes,
                initSndWnd, initRcvWnd, Math.max(32, initSndWnd / 2), maxSndWnd,
                Math.max(64, initRcvWnd / 2), maxRcvWnd, usePacingCc, bdpGain);
    }
}
