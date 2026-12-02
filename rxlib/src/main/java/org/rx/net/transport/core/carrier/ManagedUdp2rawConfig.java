package org.rx.net.transport.core.carrier;

import java.io.Serializable;
import java.util.Locale;

/**
 * Admin-controlled configuration for managed external {@code wangyu-/udp2raw} carrier processes (C2/C5).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>{@code cipherMode} is HARD-CODED to {@code "none"} (no double encryption; Native v4 / Transport Core
 *       already runs end-to-end AES-128-GCM!). Any attempt to set another cipher mode throws.</li>
 *   <li>{@code binaryPath}, {@code rawMode}, {@code authMode}, and server {@code listenPort} are fixed by
 *       local administrator configuration and are NEVER controlled by remote clients.</li>
 * </ul>
 * </p>
 */
public final class ManagedUdp2rawConfig implements Serializable {
    private static final long serialVersionUID = 1L;
    public static final String FORCED_CIPHER_MODE = CarrierLease.FORCED_CIPHER_MODE;
    public static final int DEFAULT_LEASE_TTL_SECONDS = 180;
    public static final int DEFAULT_RENEW_INTERVAL_SECONDS = 30;
    public static final int DEFAULT_IDLE_GRACE_SECONDS = 60;

    private boolean enabled;
    private String binaryPath = "/usr/local/bin/udp2raw";
    private String listenHost = "0.0.0.0";
    private int listenPort;
    private String rawMode = "faketcp";
    private String authMode = "hmac_sha1";
    private int leaseTtlSeconds = DEFAULT_LEASE_TTL_SECONDS;
    private int renewIntervalSeconds = DEFAULT_RENEW_INTERVAL_SECONDS;
    private int idleGraceSeconds = DEFAULT_IDLE_GRACE_SECONDS;
    private boolean autoRule = true;
    private String carrierSecret;

    public boolean isEnabled() {
        return enabled;
    }

    public ManagedUdp2rawConfig setEnabled(boolean enabled) {
        this.enabled = enabled;
        return this;
    }

    public String getBinaryPath() {
        return binaryPath;
    }

    public ManagedUdp2rawConfig setBinaryPath(String binaryPath) {
        if (binaryPath == null || binaryPath.trim().isEmpty()) {
            throw new IllegalArgumentException("udp2raw binaryPath must not be empty");
        }
        this.binaryPath = binaryPath.trim();
        return this;
    }

    public String getListenHost() {
        return listenHost;
    }

    public ManagedUdp2rawConfig setListenHost(String listenHost) {
        this.listenHost = (listenHost == null || listenHost.trim().isEmpty()) ? "0.0.0.0" : listenHost.trim();
        return this;
    }

    public int getListenPort() {
        return listenPort;
    }

    public ManagedUdp2rawConfig setListenPort(int listenPort) {
        if (listenPort < 0 || listenPort > 65535) {
            throw new IllegalArgumentException("udp2raw listenPort must be 0..65535");
        }
        this.listenPort = listenPort;
        return this;
    }

    public String getRawMode() {
        return rawMode;
    }

    public ManagedUdp2rawConfig setRawMode(String rawMode) {
        String norm = rawMode == null ? "faketcp" : rawMode.trim().toLowerCase(Locale.ROOT);
        if (!"faketcp".equals(norm) && !"udp".equals(norm) && !"icmp".equals(norm)) {
            throw new IllegalArgumentException("Unsupported udp2raw rawMode: " + rawMode + " (allowed: faketcp, udp, icmp)");
        }
        this.rawMode = norm;
        return this;
    }

    public String getCipherMode() {
        return FORCED_CIPHER_MODE;
    }

    /** Enforces {@code --cipher-mode none} unconditionally (C2). */
    public ManagedUdp2rawConfig setCipherMode(String cipherMode) {
        if (cipherMode != null && !FORCED_CIPHER_MODE.equalsIgnoreCase(cipherMode.trim())) {
            throw new IllegalArgumentException("Managed external udp2raw carrier enforces cipherMode=none (got: " + cipherMode + ")");
        }
        return this;
    }

    public String getAuthMode() {
        return authMode;
    }

    public ManagedUdp2rawConfig setAuthMode(String authMode) {
        String norm = authMode == null ? "hmac_sha1" : authMode.trim().toLowerCase(Locale.ROOT);
        if (!"hmac_sha1".equals(norm) && !"md5".equals(norm) && !"crc32".equals(norm) && !"simple".equals(norm) && !"none".equals(norm)) {
            throw new IllegalArgumentException("Unsupported udp2raw authMode: " + authMode);
        }
        this.authMode = norm;
        return this;
    }

    public int getLeaseTtlSeconds() {
        return leaseTtlSeconds;
    }

    public ManagedUdp2rawConfig setLeaseTtlSeconds(int leaseTtlSeconds) {
        this.leaseTtlSeconds = Math.max(15, leaseTtlSeconds);
        return this;
    }

    public int getRenewIntervalSeconds() {
        return renewIntervalSeconds;
    }

    public ManagedUdp2rawConfig setRenewIntervalSeconds(int renewIntervalSeconds) {
        this.renewIntervalSeconds = Math.max(5, renewIntervalSeconds);
        return this;
    }

    public int getIdleGraceSeconds() {
        return idleGraceSeconds;
    }

    public ManagedUdp2rawConfig setIdleGraceSeconds(int idleGraceSeconds) {
        this.idleGraceSeconds = Math.max(1, idleGraceSeconds);
        return this;
    }

    public boolean isAutoRule() {
        return autoRule;
    }

    public ManagedUdp2rawConfig setAutoRule(boolean autoRule) {
        this.autoRule = autoRule;
        return this;
    }

    public String getCarrierSecret() {
        return carrierSecret;
    }

    public ManagedUdp2rawConfig setCarrierSecret(String carrierSecret) {
        this.carrierSecret = carrierSecret;
        return this;
    }

    public ManagedUdp2rawConfig copy() {
        ManagedUdp2rawConfig c = new ManagedUdp2rawConfig();
        c.enabled = this.enabled;
        c.binaryPath = this.binaryPath;
        c.listenHost = this.listenHost;
        c.listenPort = this.listenPort;
        c.rawMode = this.rawMode;
        c.authMode = this.authMode;
        c.leaseTtlSeconds = this.leaseTtlSeconds;
        c.renewIntervalSeconds = this.renewIntervalSeconds;
        c.idleGraceSeconds = this.idleGraceSeconds;
        c.autoRule = this.autoRule;
        c.carrierSecret = this.carrierSecret;
        return c;
    }
}
