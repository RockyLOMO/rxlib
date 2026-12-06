package org.rx.net.transport.core.carrier;

import lombok.extern.slf4j.Slf4j;
import org.rx.core.ShellCommand;
import org.rx.core.Sys;
import org.rx.core.Tasks;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Single lifecycle owner for managed Transport Core UDP carriers (C1–C5):
 * <ul>
 *   <li>{@link CarrierType#DIRECT} — default direct UDP path.</li>
 *   <li>{@link CarrierType#PORT_HOPPING} — server global shared 512-port hop pool ({@code 20000-20511} default)
 *       with TCP+UDP pre-activation port conflict check and bounded socket count independent of range size.</li>
 *   <li>{@link CarrierType#EXTERNAL_UDP2RAW} — server single shared {@code wangyu-/udp2raw} process and client
 *       shared per-remote process, ALWAYS enforcing {@code --cipher-mode none}, lease-based lifecycle
 *       (180s TTL / 30s renew / 60s idle grace), owner-only {@code 0600} secret config file, and
 *       {@link ShellCommand} stdin-EOF parent-death supervision.</li>
 * </ul>
 *
 * <p>All process spawning and lease renewal run strictly off Netty EventLoops.</p>
 */
@Slf4j
public final class TransportCarrierManager implements AutoCloseable {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long REAPER_INTERVAL_MILLIS = 5_000L;

    /**
     * Pluggable child-process handle returned by {@link ProcessLauncher}.
     * Production uses {@link ShellCommandProcessLauncher}; unit tests can inject an in-process
     * byte-transparent UDP forwarder to test real end-to-end carrier behavior on any OS.
     */
    public interface ManagedProcess extends AutoCloseable {
        boolean isAlive();

        int localBindPort();

        @Override
        void close();
    }

    public static final class LaunchSpec {
        public final boolean serverRole;
        public final String binaryPath;
        public final String listenHost;
        public final int listenPort;
        public final String remoteHost;
        public final int remotePort;
        public final String rawMode;
        public final String cipherMode;
        public final String authMode;
        public final boolean autoRule;
        public final Path secretConfFile;
        public final List<String> argv;

        public LaunchSpec(boolean serverRole, String binaryPath, String listenHost, int listenPort,
                          String remoteHost, int remotePort, String rawMode, String cipherMode,
                          String authMode, boolean autoRule, Path secretConfFile, List<String> argv) {
            this.serverRole = serverRole;
            this.binaryPath = binaryPath;
            this.listenHost = listenHost;
            this.listenPort = listenPort;
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.rawMode = rawMode;
            this.cipherMode = cipherMode;
            this.authMode = authMode;
            this.autoRule = autoRule;
            this.secretConfFile = secretConfFile;
            this.argv = Collections.unmodifiableList(argv);
        }
    }

    @FunctionalInterface
    public interface ProcessLauncher {
        ManagedProcess launch(LaunchSpec spec) throws IOException;
    }

    /**
     * S04: Pluggable controller for on-demand Linux 512-port UDP hop redirect firewall lifecycle
     * (starts on 0 -> 1 hop owner/lease, stops after idle grace on 1 -> 0).
     */
    @FunctionalInterface
    public interface HopFirewallController {
        AutoCloseable activate(int firstPort, int lastPort, String ownerTag) throws IOException;
    }

    /**
     * Default production launcher using {@link ShellCommand} safe argv + POSIX stdin-EOF parent-death supervisor.
     * Secrets are NEVER placed in argv; they are read exclusively from the {@code 0600} temp config file.
     */
    public static final ProcessLauncher SHELL_LAUNCHER = spec -> {
        String label = "udp2raw-" + (spec.serverRole ? "server" : "client") + "-" + spec.listenPort;
        ShellCommand cmd = new ShellCommand(spec.argv, null, true)
                .withRedactedLog(label)
                .withParentDeathSupervisor()
                .withCleanupFileOnExit(spec.secretConfFile);
        cmd.onPrintOut.add((s, e) -> {
            if (log.isDebugEnabled() && e.getLine() != null) {
                log.debug("[{}] {}", label, e.getLine());
            }
        });
        cmd.start();
        return new ManagedProcess() {
            @Override
            public boolean isAlive() {
                return cmd.isRunning();
            }

            @Override
            public int localBindPort() {
                return spec.listenPort;
            }

            @Override
            public void close() {
                try {
                    cmd.close();
                } catch (Throwable ignored) {
                }
            }
        };
    };

    // S07: Bounded lease quotas & per-principal acquire rate limit (fail-closed)
    public static final int MAX_GLOBAL_LEASES = 256;
    public static final int MAX_PER_CARRIER_LEASES = 128;
    public static final int MAX_PER_PRINCIPAL_LEASES = 16;
    public static final int MAX_ACQUIRES_PER_MINUTE_PER_PRINCIPAL = 60;
    private static final long ACQUIRE_RATE_WINDOW_MILLIS = 60_000L;

    // ---- Shared state ----

    private final boolean serverRole;
    private final ManagedUdp2rawConfig udp2rawConfig;
    private final int serverTargetUdpPort;
    private final int hopPortFirst;
    private final int hopPortLast;
    private final long serverInstanceId;
    private final AtomicInteger generation = new AtomicInteger(1);
    private final ProcessLauncher processLauncher;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<String, java.util.Deque<Long>> acquireRateWindows = new ConcurrentHashMap<>();

    // Server-side single shared external udp2raw carrier state
    private final Object serverCarrierLock = new Object();
    private volatile CarrierLifecycleState serverUdp2rawState = CarrierLifecycleState.DISABLED;
    private ManagedProcess serverUdp2rawProcess;
    private Path serverSecretFile;
    private String serverCarrierSecret;
    private int serverUdp2rawBoundPort;
    private long serverZeroLeaseSinceMillis = -1L;
    private final AtomicInteger serverProcessStarts = new AtomicInteger();
    private volatile String lastServerError;
    private final ConcurrentHashMap<String, LeaseEntry> serverLeases = new ConcurrentHashMap<>();

    // Server-side on-demand 512-port hop firewall lifecycle (S04)
    private volatile HopFirewallController hopFirewallController;
    private AutoCloseable hopFirewallHandle;
    private final AtomicInteger staticHopCompatRefs = new AtomicInteger();
    private final AtomicInteger hopFirewallStarts = new AtomicInteger();
    private long hopZeroLeaseSinceMillis = -1L;
    private volatile CarrierLifecycleState serverHopState = CarrierLifecycleState.DISABLED;

    // Client-side shared per-remote external udp2raw carriers
    private final ConcurrentHashMap<ClientCarrierKey, ClientCarrierSlot> clientCarriers = new ConcurrentHashMap<>();

    private final ScheduledFuture<?> reaperFuture;
    private final Thread shutdownHook;
    private volatile boolean closed;

    private static final class LeaseEntry {
        final String leaseId;
        final String peerId;
        final CarrierType type;
        volatile long expiresAtEpochSec;
        final int generation;

        LeaseEntry(String leaseId, String peerId, CarrierType type, long expiresAtEpochSec, int generation) {
            this.leaseId = leaseId;
            this.peerId = peerId;
            this.type = type;
            this.expiresAtEpochSec = expiresAtEpochSec;
            this.generation = generation;
        }
    }

    public static final class ClientCarrierKey {
        public final String remoteHost;
        public final int remotePort;
        public final String rawMode;
        public final String authMode;
        public final String cipherMode;
        public final long serverInstanceId;
        public final int serverGeneration;
        public final String secretFingerprint;

        public ClientCarrierKey(String remoteHost, int remotePort, String rawMode, String authMode) {
            this(remoteHost, remotePort, rawMode, authMode, 0L, 0, "");
        }

        public ClientCarrierKey(String remoteHost, int remotePort, String rawMode, String authMode,
                                long serverInstanceId, int serverGeneration, String secretFingerprint) {
            this.remoteHost = remoteHost == null ? "" : remoteHost;
            this.remotePort = remotePort;
            this.rawMode = rawMode == null ? "faketcp" : rawMode;
            this.authMode = authMode == null ? "hmac_sha1" : authMode;
            this.cipherMode = CarrierLease.FORCED_CIPHER_MODE;
            this.serverInstanceId = serverInstanceId;
            this.serverGeneration = serverGeneration;
            this.secretFingerprint = secretFingerprint == null ? "" : secretFingerprint;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ClientCarrierKey)) return false;
            ClientCarrierKey that = (ClientCarrierKey) o;
            return remotePort == that.remotePort
                    && serverInstanceId == that.serverInstanceId
                    && serverGeneration == that.serverGeneration
                    && Objects.equals(remoteHost, that.remoteHost)
                    && Objects.equals(rawMode, that.rawMode)
                    && Objects.equals(authMode, that.authMode)
                    && Objects.equals(cipherMode, that.cipherMode)
                    && Objects.equals(secretFingerprint, that.secretFingerprint);
        }

        @Override
        public int hashCode() {
            return Objects.hash(remoteHost, remotePort, rawMode, authMode, cipherMode,
                    serverInstanceId, serverGeneration, secretFingerprint);
        }
    }

    public static final class ClientCarrierHandle implements AutoCloseable {
        private final TransportCarrierManager owner;
        private final ClientCarrierSlot slot;
        private final InetSocketAddress localUdpEndpoint;
        private volatile String leaseId;
        private final boolean reusedExisting;
        private volatile boolean released;

        ClientCarrierHandle(TransportCarrierManager owner, ClientCarrierSlot slot,
                            InetSocketAddress localUdpEndpoint, String leaseId, boolean reusedExisting) {
            this.owner = owner;
            this.slot = slot;
            this.localUdpEndpoint = localUdpEndpoint;
            this.leaseId = leaseId;
            this.reusedExisting = reusedExisting;
        }

        public InetSocketAddress localUdpEndpoint() {
            return localUdpEndpoint;
        }

        public String leaseId() {
            return leaseId;
        }

        /** Updates the active server leaseId tracked by this handle and its shared local carrier slot (S1). */
        public void adoptLeaseId(String newLeaseId) {
            if (newLeaseId == null || newLeaseId.isEmpty()) {
                return;
            }
            this.leaseId = newLeaseId;
            if (slot != null) {
                slot.leaseId = newLeaseId;
            }
        }

        /** True when this handle attached to an already-running client carrier slot rather than launching a new one. */
        public boolean isReusedExisting() {
            return reusedExisting;
        }

        public CarrierLifecycleState state() {
            return slot == null ? CarrierLifecycleState.CLOSED : slot.state;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                owner.releaseClientCarrier(slot);
            }
        }
    }

    private static final class ClientCarrierSlot {
        final ClientCarrierKey key;
        volatile String leaseId;
        volatile ManagedProcess process;
        volatile Path secretFile;
        volatile String carrierSecret;
        final InetSocketAddress localEndpoint;
        final AtomicInteger refCount = new AtomicInteger(0);
        volatile long zeroRefSinceMillis = -1L;
        volatile CarrierLifecycleState state = CarrierLifecycleState.READY;
        volatile int consecutiveRecoveryAttempts;
        volatile long nextRecoveryAllowedMillis;
        volatile String lastError;
        volatile boolean destroyed;

        ClientCarrierSlot(ClientCarrierKey key, String leaseId, ManagedProcess process,
                          Path secretFile, String carrierSecret, InetSocketAddress localEndpoint) {
            this.key = key;
            this.leaseId = leaseId;
            this.process = process;
            this.secretFile = secretFile;
            this.carrierSecret = carrierSecret;
            this.localEndpoint = localEndpoint;
        }

        void destroy() {
            destroyed = true;
            state = CarrierLifecycleState.CLOSED;
            carrierSecret = null;
            ManagedProcess p = process;
            process = null;
            Path sf = secretFile;
            secretFile = null;
            try {
                if (p != null) {
                    p.close();
                }
            } catch (Throwable ignored) {
            }
            deleteQuietly(sf);
        }
    }

    public static TransportCarrierManager createServer(ManagedUdp2rawConfig udp2rawConfig,
                                                       int serverTargetUdpPort,
                                                       int hopPortFirst,
                                                       int hopPortLast,
                                                       long serverInstanceId) {
        return createServer(udp2rawConfig, serverTargetUdpPort, hopPortFirst, hopPortLast,
                serverInstanceId, SHELL_LAUNCHER, System::currentTimeMillis);
    }

    public static TransportCarrierManager createServer(ManagedUdp2rawConfig udp2rawConfig,
                                                       int serverTargetUdpPort,
                                                       int hopPortFirst,
                                                       int hopPortLast,
                                                       long serverInstanceId,
                                                       ProcessLauncher launcher,
                                                       LongSupplier clockMillis) {
        return new TransportCarrierManager(true, udp2rawConfig, serverTargetUdpPort,
                hopPortFirst, hopPortLast, serverInstanceId, launcher, clockMillis);
    }

    public static TransportCarrierManager createClient(ManagedUdp2rawConfig udp2rawConfig) {
        return createClient(udp2rawConfig, SHELL_LAUNCHER, System::currentTimeMillis);
    }

    public static TransportCarrierManager createClient(ManagedUdp2rawConfig udp2rawConfig,
                                                       ProcessLauncher launcher,
                                                       LongSupplier clockMillis) {
        return new TransportCarrierManager(false, udp2rawConfig, 0, 0, 0, 0L, launcher, clockMillis);
    }

    private TransportCarrierManager(boolean serverRole,
                                    ManagedUdp2rawConfig udp2rawConfig,
                                    int serverTargetUdpPort,
                                    int hopPortFirst,
                                    int hopPortLast,
                                    long serverInstanceId,
                                    ProcessLauncher processLauncher,
                                    LongSupplier clockMillis) {
        this.serverRole = serverRole;
        this.udp2rawConfig = udp2rawConfig == null ? new ManagedUdp2rawConfig() : udp2rawConfig.copy();
        this.serverTargetUdpPort = serverTargetUdpPort;
        this.hopPortFirst = hopPortFirst;
        this.hopPortLast = hopPortLast;
        this.serverInstanceId = serverInstanceId;
        this.processLauncher = processLauncher == null ? SHELL_LAUNCHER : processLauncher;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.reaperFuture = Tasks.schedulePeriod(this::reapExpiredAndIdle, REAPER_INTERVAL_MILLIS);
        this.shutdownHook = new Thread(this::closeFromShutdownHook,
                "rx-carrier-shutdown-" + (serverRole ? "svr" : "cli") + "-" + Long.toUnsignedString(serverInstanceId));
        try {
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        } catch (IllegalStateException | SecurityException ignored) {
        }
    }

    public void setHopFirewallController(HopFirewallController controller) {
        this.hopFirewallController = controller;
    }

    /** S04: Retains explicit compatibility owner ref so legacy static hop peers keep hop redirect active. */
    public boolean retainStaticHopCompatibility() {
        if (closed || !serverRole || hopPortFirst <= 0 || hopPortLast <= hopPortFirst) {
            return false;
        }
        synchronized (serverCarrierLock) {
            if (closed) {
                return false;
            }
            try {
                ensureServerHopFirewallRunningLocked();
                staticHopCompatRefs.incrementAndGet();
                hopZeroLeaseSinceMillis = -1L;
                return true;
            } catch (Exception e) {
                lastServerError = e.toString();
                log.warn("Failed to activate static hop compatibility firewall {}-{}", hopPortFirst, hopPortLast, e);
                return false;
            }
        }
    }

    /** S04: Releases one legacy static-hop compatibility owner ref; teardown happens after idle grace if 0 owners remain. */
    public void releaseStaticHopCompatibility() {
        synchronized (serverCarrierLock) {
            int rem = staticHopCompatRefs.updateAndGet(v -> v > 0 ? v - 1 : 0);
            if (rem == 0 && !hasActiveServerHopLease()) {
                hopZeroLeaseSinceMillis = clockMillis.getAsLong();
            }
        }
    }

    public boolean isHopFirewallActive() {
        synchronized (serverCarrierLock) {
            return hopFirewallHandle != null && serverHopState == CarrierLifecycleState.READY;
        }
    }

    public int hopFirewallStartCount() {
        return hopFirewallStarts.get();
    }

    public int activeHopLeaseCount() {
        int count = 0;
        for (LeaseEntry e : serverLeases.values()) {
            if (e.type == CarrierType.PORT_HOPPING) {
                count++;
            }
        }
        return count;
    }

    public boolean isExternalUdp2rawEnabled() {
        return !closed && udp2rawConfig.isEnabled();
    }

    public CarrierLifecycleState serverUdp2rawState() {
        return serverUdp2rawState;
    }

    public int serverProcessStartCount() {
        return serverProcessStarts.get();
    }

    public int activeServerLeaseCount() {
        return serverLeases.size();
    }

    public int activeClientCarrierCount() {
        return clientCarriers.size();
    }

    // ---- Server-side Authenticated Lease RPC Implementation (C2/C5) ----

    public CarrierLease acquireLease(String rawCarrierType, String peerId) {
        if (closed || !serverRole) {
            throw new IllegalStateException("Server carrier manager unavailable");
        }
        CarrierType type = CarrierType.parse(rawCarrierType);
        String owner = peerId == null ? "" : peerId.trim();
        long nowMillis = clockMillis.getAsLong();
        enforceAcquireQuotasAndRateLimit(owner, type, nowMillis);
        long nowSec = nowMillis / 1000L;
        long expSec = nowSec + udp2rawConfig.getLeaseTtlSeconds();

        if (type == CarrierType.PORT_HOPPING) {
            if (hopPortFirst <= 0 || hopPortLast <= hopPortFirst) {
                throw new IllegalStateException("Server UDP port hopping pool is not configured");
            }
            synchronized (serverCarrierLock) {
                if (closed) {
                    throw new IllegalStateException("Carrier manager closed");
                }
                enforceServerLeaseCapacityLocked(owner, type);
                ensureServerHopFirewallRunningLocked();
                String leaseId = randomToken(16);
                int gen = generation.get();
                serverLeases.put(leaseId, new LeaseEntry(leaseId, owner, type, expSec, gen));
                hopZeroLeaseSinceMillis = -1L;
                return new CarrierLease(leaseId, type.wireName, null, hopPortFirst,
                        hopPortFirst, hopPortLast, "udp", CarrierLease.FORCED_CIPHER_MODE, "none",
                        nowSec, expSec, gen, serverInstanceId, null);
            }
        }

        if (type == CarrierType.EXTERNAL_UDP2RAW) {
            if (!udp2rawConfig.isEnabled()) {
                throw new IllegalStateException("Managed external udp2raw carrier is disabled on server");
            }
            if (serverTargetUdpPort <= 0) {
                throw new IllegalStateException("Server target UDP port unavailable for external udp2raw carrier");
            }
            synchronized (serverCarrierLock) {
                if (closed) {
                    throw new IllegalStateException("Carrier manager closed");
                }
                enforceServerLeaseCapacityLocked(owner, type);
                ensureServerUdp2rawRunningLocked();
                String leaseId = randomToken(16);
                int gen = generation.get();
                serverLeases.put(leaseId, new LeaseEntry(leaseId, owner, type, expSec, gen));
                serverZeroLeaseSinceMillis = -1L;
                return new CarrierLease(
                        leaseId,
                        CarrierType.EXTERNAL_UDP2RAW.wireName,
                        null,
                        serverUdp2rawBoundPort,
                        0, 0,
                        udp2rawConfig.getRawMode(),
                        CarrierLease.FORCED_CIPHER_MODE,
                        udp2rawConfig.getAuthMode(),
                        nowSec,
                        expSec,
                        gen,
                        serverInstanceId,
                        serverCarrierSecret);
            }
        }

        // DIRECT
        String leaseId = randomToken(16);
        int gen = generation.get();
        return new CarrierLease(leaseId, CarrierType.DIRECT.wireName, null, serverTargetUdpPort,
                0, 0, "udp", CarrierLease.FORCED_CIPHER_MODE, "none",
                nowSec, expSec, gen, serverInstanceId, null);
    }

    private void enforceAcquireQuotasAndRateLimit(String owner, CarrierType type, long nowMillis) {
        String rateKey = owner.isEmpty() ? "_anon_" : owner;
        java.util.Deque<Long> window = acquireRateWindows.computeIfAbsent(rateKey, k -> new java.util.ArrayDeque<>());
        synchronized (window) {
            long cutoff = nowMillis - ACQUIRE_RATE_WINDOW_MILLIS;
            while (!window.isEmpty() && window.peekFirst() < cutoff) {
                window.pollFirst();
            }
            if (window.size() >= MAX_ACQUIRES_PER_MINUTE_PER_PRINCIPAL) {
                throw new IllegalStateException("Carrier lease acquire rate limit exceeded for principal=" + rateKey);
            }
            window.addLast(nowMillis);
        }
    }

    private void enforceServerLeaseCapacityLocked(String owner, CarrierType type) {
        int total = 0;
        int perCarrier = 0;
        int perPrincipal = 0;
        for (LeaseEntry e : serverLeases.values()) {
            total++;
            if (e.type == type) {
                perCarrier++;
            }
            if (!owner.isEmpty() && owner.equals(e.peerId)) {
                perPrincipal++;
            }
        }
        if (total >= MAX_GLOBAL_LEASES) {
            throw new IllegalStateException("Global carrier lease quota exceeded (" + MAX_GLOBAL_LEASES + ")");
        }
        if (perCarrier >= MAX_PER_CARRIER_LEASES) {
            throw new IllegalStateException("Per-carrier lease quota exceeded for " + type.wireName);
        }
        if (!owner.isEmpty() && perPrincipal >= MAX_PER_PRINCIPAL_LEASES) {
            throw new IllegalStateException("Per-principal carrier lease quota exceeded for " + owner);
        }
    }

    public CarrierLease renewLease(String leaseId) {
        return renewLeaseInternal(leaseId, null, false);
    }

    /** S03/S07: Fail-closed owner-verified lease renewal for authenticated RPC callers. */
    public CarrierLease renewLease(String leaseId, String expectedPeerId) {
        return renewLeaseInternal(leaseId, expectedPeerId, true);
    }

    private CarrierLease renewLeaseInternal(String leaseId, String expectedPeerId, boolean enforceOwner) {
        if (closed || !serverRole || leaseId == null) {
            return null;
        }
        LeaseEntry entry = serverLeases.get(leaseId);
        if (entry == null) {
            return null;
        }
        if (enforceOwner && !matchesLeaseOwnerStrict(entry.peerId, expectedPeerId)) {
            return null;
        }
        long nowMillis = clockMillis.getAsLong();
        long nowSec = nowMillis / 1000L;
        synchronized (serverCarrierLock) {
            if (closed) {
                return null;
            }
            LeaseEntry current = serverLeases.get(leaseId);
            if (current != entry) {
                return null;
            }
            if (nowSec >= entry.expiresAtEpochSec) {
                serverLeases.remove(leaseId, entry);
                markZeroLeaseIfIdle(entry.type, nowMillis);
                return null;
            }
            long nextExp = nowSec + udp2rawConfig.getLeaseTtlSeconds();
            entry.expiresAtEpochSec = nextExp;
            if (entry.type == CarrierType.EXTERNAL_UDP2RAW) {
                if (serverUdp2rawProcess == null || !serverUdp2rawProcess.isAlive()) {
                    ensureServerUdp2rawRunningLocked();
                }
                serverZeroLeaseSinceMillis = -1L;
                int liveGen = generation.get();
                return new CarrierLease(leaseId, entry.type.wireName, null, serverUdp2rawBoundPort,
                        0, 0, udp2rawConfig.getRawMode(), CarrierLease.FORCED_CIPHER_MODE,
                        udp2rawConfig.getAuthMode(), nowSec, nextExp, liveGen,
                        serverInstanceId, serverCarrierSecret);
            }
            if (entry.type == CarrierType.PORT_HOPPING) {
                ensureServerHopFirewallRunningLocked();
                hopZeroLeaseSinceMillis = -1L;
            }
            return new CarrierLease(leaseId, entry.type.wireName, null,
                    entry.type == CarrierType.PORT_HOPPING ? hopPortFirst : serverTargetUdpPort,
                    hopPortFirst, hopPortLast, "udp", CarrierLease.FORCED_CIPHER_MODE, "none",
                    nowSec, nextExp, generation.get(), serverInstanceId, null);
        }
    }

    public boolean releaseLease(String leaseId) {
        return releaseLeaseInternal(leaseId, null, false);
    }

    /** S03/S07: Fail-closed owner-verified lease release for authenticated RPC callers. */
    public boolean releaseLease(String leaseId, String expectedPeerId) {
        return releaseLeaseInternal(leaseId, expectedPeerId, true);
    }

    private boolean releaseLeaseInternal(String leaseId, String expectedPeerId, boolean enforceOwner) {
        if (leaseId == null) {
            return false;
        }
        LeaseEntry existing = serverLeases.get(leaseId);
        if (existing == null || (enforceOwner && !matchesLeaseOwnerStrict(existing.peerId, expectedPeerId))) {
            return false;
        }
        boolean removed = serverLeases.remove(leaseId, existing);
        if (removed) {
            markZeroLeaseIfIdle(existing.type, clockMillis.getAsLong());
        }
        return removed;
    }

    private static boolean matchesLeaseOwnerStrict(String leasePeerId, String expectedPeerId) {
        String lp = leasePeerId == null ? "" : leasePeerId.trim();
        String ep = expectedPeerId == null ? "" : expectedPeerId.trim();
        if (lp.isEmpty() || ep.isEmpty()) {
            return false;
        }
        return lp.equals(ep);
    }

    private void markZeroLeaseIfIdle(CarrierType type, long nowMillis) {
        if (type == CarrierType.EXTERNAL_UDP2RAW) {
            synchronized (serverCarrierLock) {
                if (!hasActiveServerUdp2rawLease()) {
                    serverZeroLeaseSinceMillis = nowMillis;
                }
            }
        } else if (type == CarrierType.PORT_HOPPING) {
            synchronized (serverCarrierLock) {
                if (!hasActiveServerHopLease() && staticHopCompatRefs.get() <= 0) {
                    hopZeroLeaseSinceMillis = nowMillis;
                }
            }
        }
    }

    public CarrierStatusSnapshot statusSnapshot() {
        int activeU2r = 0;
        for (LeaseEntry e : serverLeases.values()) {
            if (e.type == CarrierType.EXTERNAL_UDP2RAW) {
                activeU2r++;
            }
        }
        return new CarrierStatusSnapshot(
                udp2rawConfig.isEnabled() ? CarrierType.EXTERNAL_UDP2RAW.wireName
                        : (hopPortFirst > 0 ? CarrierType.PORT_HOPPING.wireName : CarrierType.DIRECT.wireName),
                serverUdp2rawState.name(),
                activeU2r,
                serverProcessStarts.get(),
                serverUdp2rawBoundPort,
                serverTargetUdpPort,
                hopPortFirst,
                hopPortLast,
                udp2rawConfig.getRawMode(),
                CarrierLease.FORCED_CIPHER_MODE,
                udp2rawConfig.getAuthMode(),
                lastServerError);
    }

    // ---- Client-side Shared Per-Remote Managed udp2raw Carrier ----

    public ClientCarrierHandle acquireClientUdp2raw(String remoteHost, CarrierLease lease) throws IOException {
        if (closed) {
            throw new IllegalStateException("Carrier manager closed");
        }
        if (lease == null || lease.getRemotePort() <= 0) {
            throw new IllegalArgumentException("Valid CarrierLease with remotePort required");
        }
        String secret = lease.getCarrierKey();
        if (secret == null || secret.trim().isEmpty()) {
            throw new IllegalArgumentException("CarrierLease missing carrierKey (fail-closed)");
        }
        String host = (remoteHost != null && !remoteHost.trim().isEmpty())
                ? remoteHost.trim() : lease.getRemoteHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("remoteHost required for client udp2raw carrier");
        }
        String secretFp = sha256Hex(secret);
        ClientCarrierKey key = new ClientCarrierKey(host, lease.getRemotePort(), lease.getRawMode(), lease.getAuthMode(),
                lease.getServerInstanceId(), lease.getGeneration(), secretFp);
        synchronized (clientCarriers) {
            ClientCarrierSlot existing = clientCarriers.get(key);
            if (existing != null && !existing.destroyed && existing.process != null && existing.process.isAlive()
                    && existing.state == CarrierLifecycleState.READY) {
                existing.refCount.incrementAndGet();
                existing.zeroRefSinceMillis = -1L;
                return new ClientCarrierHandle(this, existing, existing.localEndpoint, existing.leaseId, true);
            }
            if (existing != null) {
                existing.destroy();
                clientCarriers.remove(key, existing);
            }
            int localPort = allocateFreeLocalUdpPort();
            Path secretFile = writeUdp2rawSecretConf(secret);
            List<String> argv = buildUdp2rawArgv(
                    false, udp2rawConfig.getBinaryPath(),
                    "127.0.0.1", localPort,
                    host, lease.getRemotePort(),
                    lease.getRawMode(), lease.getAuthMode(),
                    udp2rawConfig.isAutoRule(), secretFile);
            LaunchSpec spec = new LaunchSpec(
                    false, udp2rawConfig.getBinaryPath(),
                    "127.0.0.1", localPort,
                    host, lease.getRemotePort(),
                    lease.getRawMode(), CarrierLease.FORCED_CIPHER_MODE, lease.getAuthMode(),
                    udp2rawConfig.isAutoRule(), secretFile, argv);
            ManagedProcess proc = null;
            try {
                proc = processLauncher.launch(spec);
                int bound = proc.localBindPort() > 0 ? proc.localBindPort() : localPort;
                InetSocketAddress localEp = new InetSocketAddress("127.0.0.1", bound);
                ClientCarrierSlot slot = new ClientCarrierSlot(key, lease.getLeaseId(), proc, secretFile, secret, localEp);
                slot.refCount.set(1);
                clientCarriers.put(key, slot);
                return new ClientCarrierHandle(this, slot, localEp, lease.getLeaseId(), false);
            } catch (IOException | RuntimeException e) {
                // Atomic rollback: clean up process & secret file on failure!
                if (proc != null) {
                    try {
                        proc.close();
                    } catch (Throwable ignored) {
                    }
                }
                deleteQuietly(secretFile);
                throw e instanceof IOException ? (IOException) e : new IOException("Failed to launch client udp2raw", e);
            }
        }
    }

    private void releaseClientCarrier(ClientCarrierSlot slot) {
        if (slot == null) {
            return;
        }
        synchronized (clientCarriers) {
            if (slot.destroyed) {
                return;
            }
            if (slot.refCount.decrementAndGet() <= 0) {
                slot.refCount.set(0);
                slot.zeroRefSinceMillis = clockMillis.getAsLong();
            }
        }
    }

    // ---- Internal Server Process Lifecycle & Atomic Rollback ----

    private void ensureServerUdp2rawRunningLocked() {
        if (serverUdp2rawProcess != null && serverUdp2rawProcess.isAlive()
                && serverUdp2rawState == CarrierLifecycleState.READY) {
            return;
        }
        stopServerUdp2rawLocked();
        serverUdp2rawState = CarrierLifecycleState.STARTING;
        int listenPort = udp2rawConfig.getListenPort() > 0
                ? udp2rawConfig.getListenPort() : allocateFreeLocalUdpPort();
        String secret = udp2rawConfig.getCarrierSecret() != null && !udp2rawConfig.getCarrierSecret().isEmpty()
                ? udp2rawConfig.getCarrierSecret() : randomToken(24);
        Path secretFile = null;
        ManagedProcess proc = null;
        try {
            secretFile = writeUdp2rawSecretConf(secret);
            List<String> argv = buildUdp2rawArgv(
                    true, udp2rawConfig.getBinaryPath(),
                    udp2rawConfig.getListenHost(), listenPort,
                    "127.0.0.1", serverTargetUdpPort,
                    udp2rawConfig.getRawMode(), udp2rawConfig.getAuthMode(),
                    udp2rawConfig.isAutoRule(), secretFile);
            LaunchSpec spec = new LaunchSpec(
                    true, udp2rawConfig.getBinaryPath(),
                    udp2rawConfig.getListenHost(), listenPort,
                    "127.0.0.1", serverTargetUdpPort,
                    udp2rawConfig.getRawMode(), CarrierLease.FORCED_CIPHER_MODE, udp2rawConfig.getAuthMode(),
                    udp2rawConfig.isAutoRule(), secretFile, argv);
            proc = processLauncher.launch(spec);
            if (proc == null || !proc.isAlive()) {
                throw new IllegalStateException("udp2raw server process exited immediately before becoming ready");
            }
            int startCount = this.serverProcessStarts.incrementAndGet();
            if (startCount > 1) {
                // S06: Bump generation on restart so renewing clients detect port/key rotation and reconcile.
                this.generation.incrementAndGet();
            }
            this.serverUdp2rawProcess = proc;
            this.serverSecretFile = secretFile;
            this.serverCarrierSecret = secret;
            this.serverUdp2rawBoundPort = proc.localBindPort() > 0 ? proc.localBindPort() : listenPort;
            this.serverUdp2rawState = CarrierLifecycleState.READY;
            this.lastServerError = null;
            log.info("Started shared server udp2raw carrier listenPort={} targetUdpPort={} rawMode={} cipherMode=none authMode={} gen={}",
                    serverUdp2rawBoundPort, serverTargetUdpPort, udp2rawConfig.getRawMode(), udp2rawConfig.getAuthMode(), generation.get());
        } catch (Throwable err) {
            this.lastServerError = err.toString();
            this.serverUdp2rawState = CarrierLifecycleState.RECOVERING;
            if (proc != null) {
                try {
                    proc.close();
                } catch (Throwable ignored) {
                }
            }
            deleteQuietly(secretFile);
            throw new IllegalStateException("Failed to start managed server udp2raw carrier: " + err.getMessage(), err);
        }
    }

    private void stopServerUdp2rawLocked() {
        ManagedProcess proc = this.serverUdp2rawProcess;
        Path sf = this.serverSecretFile;
        this.serverUdp2rawProcess = null;
        this.serverSecretFile = null;
        this.serverCarrierSecret = null;
        this.serverZeroLeaseSinceMillis = -1L;
        if (proc != null) {
            try {
                proc.close();
            } catch (Throwable ignored) {
            }
        }
        deleteQuietly(sf);
        if (!closed) {
            this.serverUdp2rawState = CarrierLifecycleState.DISABLED;
        }
    }

    private void ensureServerHopFirewallRunningLocked() {
        HopFirewallController controller = this.hopFirewallController;
        if (controller == null) {
            return;
        }
        if (hopFirewallHandle != null && serverHopState == CarrierLifecycleState.READY) {
            return;
        }
        stopServerHopFirewallLocked();
        serverHopState = CarrierLifecycleState.STARTING;
        int gen = generation.get();
        String ownerTag = "inst" + Long.toHexString(serverInstanceId & 0xFFFF_FFFFL) + "_g" + gen;
        try {
            AutoCloseable handle = controller.activate(hopPortFirst, hopPortLast, ownerTag);
            if (handle == null) {
                serverHopState = CarrierLifecycleState.DISABLED;
                throw new IllegalStateException("Hop firewall controller returned null for " + hopPortFirst + "-" + hopPortLast);
            }
            this.hopFirewallHandle = handle;
            this.serverHopState = CarrierLifecycleState.READY;
            this.hopFirewallStarts.incrementAndGet();
            this.lastServerError = null;
            log.info("Activated on-demand 512-port UDP hop redirect {}-{} owner={}", hopPortFirst, hopPortLast, ownerTag);
        } catch (Throwable err) {
            this.lastServerError = err.toString();
            this.serverHopState = CarrierLifecycleState.RECOVERING;
            throw new IllegalStateException("Failed to activate UDP hop firewall " + hopPortFirst + "-" + hopPortLast
                    + ": " + err.getMessage(), err);
        }
    }

    private void stopServerHopFirewallLocked() {
        AutoCloseable handle = this.hopFirewallHandle;
        this.hopFirewallHandle = null;
        this.hopZeroLeaseSinceMillis = -1L;
        if (handle != null) {
            try {
                handle.close();
            } catch (Throwable ignored) {
            }
        }
        if (!closed) {
            this.serverHopState = CarrierLifecycleState.DISABLED;
        }
    }

    private boolean hasActiveServerUdp2rawLease() {
        for (LeaseEntry e : serverLeases.values()) {
            if (e.type == CarrierType.EXTERNAL_UDP2RAW) {
                return true;
            }
        }
        return false;
    }

    private boolean hasActiveServerHopLease() {
        for (LeaseEntry e : serverLeases.values()) {
            if (e.type == CarrierType.PORT_HOPPING) {
                return true;
            }
        }
        return false;
    }

    /** Exposed package/publicly for deterministic time-driven unit tests as well as periodic reaper. */
    public void reapExpiredAndIdle() {
        if (closed) {
            return;
        }
        long nowMillis = clockMillis.getAsLong();
        long nowSec = nowMillis / 1000L;
        long graceMillis = udp2rawConfig.getIdleGraceSeconds() * 1000L;

        // 1. Server leases + idle grace teardown (udp2raw + on-demand 512-port hop firewall)
        if (serverRole) {
            boolean removedAnyU2r = false;
            boolean removedAnyHop = false;
            for (Map.Entry<String, LeaseEntry> kv : serverLeases.entrySet()) {
                LeaseEntry entry = kv.getValue();
                if (nowSec >= entry.expiresAtEpochSec) {
                    if (serverLeases.remove(kv.getKey(), entry)) {
                        if (entry.type == CarrierType.EXTERNAL_UDP2RAW) {
                            removedAnyU2r = true;
                        } else if (entry.type == CarrierType.PORT_HOPPING) {
                            removedAnyHop = true;
                        }
                    }
                }
            }
            synchronized (serverCarrierLock) {
                if (serverUdp2rawProcess != null) {
                    if (!hasActiveServerUdp2rawLease()) {
                        if (serverZeroLeaseSinceMillis < 0L || removedAnyU2r) {
                            if (serverZeroLeaseSinceMillis < 0L) {
                                serverZeroLeaseSinceMillis = nowMillis;
                            }
                        }
                        if ((nowMillis - serverZeroLeaseSinceMillis) >= graceMillis) {
                            log.info("Stopping idle server udp2raw carrier after {}s grace", udp2rawConfig.getIdleGraceSeconds());
                            stopServerUdp2rawLocked();
                        }
                    } else {
                        serverZeroLeaseSinceMillis = -1L;
                    }
                }
                if (hopFirewallHandle != null) {
                    if (!hasActiveServerHopLease() && staticHopCompatRefs.get() <= 0) {
                        if (hopZeroLeaseSinceMillis < 0L || removedAnyHop) {
                            if (hopZeroLeaseSinceMillis < 0L) {
                                hopZeroLeaseSinceMillis = nowMillis;
                            }
                        }
                        if ((nowMillis - hopZeroLeaseSinceMillis) >= graceMillis) {
                            log.info("Stopping idle server UDP hop redirect {}-{} after {}s grace",
                                    hopPortFirst, hopPortLast, udp2rawConfig.getIdleGraceSeconds());
                            stopServerHopFirewallLocked();
                        }
                    } else {
                        hopZeroLeaseSinceMillis = -1L;
                    }
                }
            }
        }

        // 2. Client shared carriers: idle grace teardown + active bounded-backoff recovery on dead process (S03)
        synchronized (clientCarriers) {
            List<ClientCarrierKey> toRemove = new ArrayList<>();
            for (Map.Entry<ClientCarrierKey, ClientCarrierSlot> kv : clientCarriers.entrySet()) {
                ClientCarrierSlot slot = kv.getValue();
                if (slot.refCount.get() <= 0) {
                    if (slot.zeroRefSinceMillis >= 0L && (nowMillis - slot.zeroRefSinceMillis) >= graceMillis) {
                        slot.destroy();
                        toRemove.add(kv.getKey());
                    }
                    continue;
                }
                if (slot.process == null || !slot.process.isAlive()) {
                    recoverDeadClientSlotLocked(slot, nowMillis);
                }
            }
            for (ClientCarrierKey k : toRemove) {
                clientCarriers.remove(k);
            }
        }
    }

    private void recoverDeadClientSlotLocked(ClientCarrierSlot slot, long nowMillis) {
        if (slot.destroyed || slot.carrierSecret == null || slot.carrierSecret.isEmpty()) {
            return;
        }
        slot.state = CarrierLifecycleState.RECOVERING;
        if (nowMillis < slot.nextRecoveryAllowedMillis) {
            return;
        }
        int attempt = slot.consecutiveRecoveryAttempts;
        if (attempt >= 5) {
            slot.lastError = "Exceeded max client udp2raw recovery attempts";
            return;
        }
        ManagedProcess oldProc = slot.process;
        Path oldSecret = slot.secretFile;
        slot.process = null;
        slot.secretFile = null;
        if (oldProc != null) {
            try {
                oldProc.close();
            } catch (Throwable ignored) {
            }
        }
        deleteQuietly(oldSecret);

        Path newSecretFile = null;
        ManagedProcess newProc = null;
        try {
            newSecretFile = writeUdp2rawSecretConf(slot.carrierSecret);
            int localPort = slot.localEndpoint.getPort();
            List<String> argv = buildUdp2rawArgv(
                    false, udp2rawConfig.getBinaryPath(),
                    "127.0.0.1", localPort,
                    slot.key.remoteHost, slot.key.remotePort,
                    slot.key.rawMode, slot.key.authMode,
                    udp2rawConfig.isAutoRule(), newSecretFile);
            LaunchSpec spec = new LaunchSpec(
                    false, udp2rawConfig.getBinaryPath(),
                    "127.0.0.1", localPort,
                    slot.key.remoteHost, slot.key.remotePort,
                    slot.key.rawMode, CarrierLease.FORCED_CIPHER_MODE, slot.key.authMode,
                    udp2rawConfig.isAutoRule(), newSecretFile, argv);
            newProc = processLauncher.launch(spec);
            slot.process = newProc;
            slot.secretFile = newSecretFile;
            slot.state = CarrierLifecycleState.READY;
            slot.consecutiveRecoveryAttempts = 0;
            slot.nextRecoveryAllowedMillis = 0L;
            slot.lastError = null;
            log.info("Recovered dead client udp2raw carrier localPort={} remote={}:{}",
                    localPort, slot.key.remoteHost, slot.key.remotePort);
        } catch (Throwable err) {
            if (newProc != null) {
                try {
                    newProc.close();
                } catch (Throwable ignored) {
                }
            }
            deleteQuietly(newSecretFile);
            slot.consecutiveRecoveryAttempts = attempt + 1;
            long backoff = Math.min(30_000L, 1_000L << Math.min(attempt, 4));
            slot.nextRecoveryAllowedMillis = nowMillis + backoff;
            slot.lastError = err.toString();
            log.warn("Client udp2raw recovery attempt {} failed for {}:{}, next backoff={}ms",
                    attempt + 1, slot.key.remoteHost, slot.key.remotePort, backoff, err);
        }
    }

    // ---- Static Utilities: Safe Argv Builder, Secret Conf File, Pre-Activation TCP+UDP Conflict Check ----

    /**
     * Builds safe argv for {@code wangyu-/udp2raw}. ALWAYS forces {@code --cipher-mode none} and passes
     * the pre-shared key strictly via {@code --conf-file} (NEVER on the process command line!).
     */
    public static List<String> buildUdp2rawArgv(boolean serverRole, String binaryPath,
                                                String listenHost, int listenPort,
                                                String remoteHost, int remotePort,
                                                String rawMode, String authMode,
                                                boolean autoRule, Path secretConfFile) {
        List<String> argv = new ArrayList<>(16);
        argv.add(binaryPath);
        argv.add(serverRole ? "-s" : "-c");
        argv.add("-l");
        argv.add(formatUdp2rawHostPort(listenHost, listenPort));
        argv.add("-r");
        argv.add(formatUdp2rawHostPort(remoteHost, remotePort));
        argv.add("--raw-mode");
        argv.add(rawMode == null ? "faketcp" : rawMode);
        argv.add("--cipher-mode");
        argv.add(CarrierLease.FORCED_CIPHER_MODE); // HARD-FORCED: zero double encryption (C2)!
        argv.add("--auth-mode");
        argv.add(authMode == null ? "hmac_sha1" : authMode);
        if (autoRule && !Sys.IS_OS_WINDOWS) {
            argv.add("-a");
        }
        if (secretConfFile != null) {
            argv.add("--conf-file");
            argv.add(secretConfFile.toAbsolutePath().toString());
        }
        return argv;
    }

    /** udp2raw parses host:port on the last colon, so IPv6 literals must be bracketed. */
    static String formatUdp2rawHostPort(String host, int port) {
        String value = host == null ? "" : host.trim();
        if (value.length() >= 2 && value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
            return value + ":" + port;
        }
        if (value.indexOf(':') >= 0) {
            return "[" + value + "]:" + port;
        }
        return value + ":" + port;
    }

    private static Path writeUdp2rawSecretConf(String secret) throws IOException {
        // S06: Store 0600 temp secret inside private 0700 runtime dir with JVM PID prefix for dead-PID sweep.
        String user = System.getProperty("user.name", "rx").replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = ShellCommand.ensurePrivateRuntimeDir("rx-carrier-" + user, "rx-udp2raw-");
        String runtimeName = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        String pid = "";
        if (runtimeName != null) {
            int at = runtimeName.indexOf('@');
            pid = (at > 0 ? runtimeName.substring(0, at) : runtimeName).replaceAll("[^0-9]", "");
        }
        String prefix = pid.isEmpty() ? "rx-udp2raw-" : ("rx-udp2raw-pid" + pid + "-");
        // wangyu-/udp2raw --conf-file reads "-k <secret>" cleanly without exposing it in ps/proc argv!
        return ShellCommand.writeRestrictedSecretFile(dir, prefix, "-k " + secret + "\n");
    }

    /**
     * Pre-activation TCP+UDP port conflict check across a candidate port range (C3).
     * Returns the first conflicting port in {@code [firstPort..lastPort]}, or {@code -1} if all ports are free.
     * Note: probing tests non-exclusive bindability on loopback/wildcard cleanly and immediately closes sockets.
     */
    public static int findFirstConflictingPort(int firstPort, int lastPort, InetAddress bindAddress) {
        if (firstPort < 1 || lastPort > 65535 || firstPort > lastPort) {
            throw new IllegalArgumentException("Invalid port range: " + firstPort + "-" + lastPort);
        }
        for (int port = firstPort; port <= lastPort; port++) {
            if (!isUdpPortFree(bindAddress, port) || !isTcpPortFree(bindAddress, port)) {
                return port;
            }
        }
        return -1;
    }

    private static boolean isUdpPortFree(InetAddress addr, int port) {
        try (DatagramSocket s = new DatagramSocket(null)) {
            s.setReuseAddress(false);
            s.bind(addr == null ? new InetSocketAddress(port) : new InetSocketAddress(addr, port));
            return true;
        } catch (IOException busy) {
            return false;
        }
    }

    private static boolean isTcpPortFree(InetAddress addr, int port) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(false);
            s.bind(addr == null ? new InetSocketAddress(port) : new InetSocketAddress(addr, port));
            return true;
        } catch (IOException busy) {
            return false;
        }
    }

    private static int allocateFreeLocalUdpPort() {
        try (DatagramSocket s = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot allocate ephemeral local UDP port", e);
        }
    }

    private static String randomToken(int byteLen) {
        byte[] b = new byte[byteLen];
        SECURE_RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0x0F, 16));
                sb.append(Character.forDigit(b & 0x0F, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeFromShutdownHook() {
        closeInternal(true);
    }

    @Override
    public void close() {
        closeInternal(false);
    }

    private void closeInternal(boolean fromShutdownHook) {
        if (closed) {
            return;
        }
        closed = true;
        if (!fromShutdownHook && shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException | SecurityException ignored) {
            }
        }
        if (reaperFuture != null) {
            reaperFuture.cancel(false);
        }
        serverLeases.clear();
        staticHopCompatRefs.set(0);
        synchronized (serverCarrierLock) {
            serverUdp2rawState = CarrierLifecycleState.CLOSED;
            serverHopState = CarrierLifecycleState.CLOSED;
            stopServerUdp2rawLocked();
            stopServerHopFirewallLocked();
        }
        synchronized (clientCarriers) {
            for (ClientCarrierSlot slot : clientCarriers.values()) {
                slot.destroy();
            }
            clientCarriers.clear();
        }
    }
}
