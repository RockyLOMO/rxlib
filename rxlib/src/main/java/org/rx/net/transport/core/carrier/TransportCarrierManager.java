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
import java.nio.file.Files;
import java.nio.file.Path;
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
     * Default production launcher using {@link ShellCommand} safe argv + POSIX stdin-EOF parent-death supervisor.
     * Secrets are NEVER placed in argv; they are read exclusively from the {@code 0600} temp config file.
     */
    public static final ProcessLauncher SHELL_LAUNCHER = spec -> {
        ShellCommand cmd = new ShellCommand(spec.argv, null, true)
                .withRedactedLog("udp2raw-" + (spec.serverRole ? "server" : "client") + "-" + spec.listenPort)
                .withParentDeathSupervisor();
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

    // Client-side shared per-remote external udp2raw carriers
    private final ConcurrentHashMap<ClientCarrierKey, ClientCarrierSlot> clientCarriers = new ConcurrentHashMap<>();

    private final ScheduledFuture<?> reaperFuture;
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

        public ClientCarrierKey(String remoteHost, int remotePort, String rawMode, String authMode) {
            this.remoteHost = remoteHost == null ? "" : remoteHost;
            this.remotePort = remotePort;
            this.rawMode = rawMode == null ? "faketcp" : rawMode;
            this.authMode = authMode == null ? "hmac_sha1" : authMode;
            this.cipherMode = CarrierLease.FORCED_CIPHER_MODE;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ClientCarrierKey)) return false;
            ClientCarrierKey that = (ClientCarrierKey) o;
            return remotePort == that.remotePort
                    && Objects.equals(remoteHost, that.remoteHost)
                    && Objects.equals(rawMode, that.rawMode)
                    && Objects.equals(authMode, that.authMode)
                    && Objects.equals(cipherMode, that.cipherMode);
        }

        @Override
        public int hashCode() {
            return Objects.hash(remoteHost, remotePort, rawMode, authMode, cipherMode);
        }
    }

    public static final class ClientCarrierHandle implements AutoCloseable {
        private final TransportCarrierManager owner;
        private final ClientCarrierKey key;
        private final InetSocketAddress localUdpEndpoint;
        private final String leaseId;
        private volatile boolean released;

        ClientCarrierHandle(TransportCarrierManager owner, ClientCarrierKey key,
                            InetSocketAddress localUdpEndpoint, String leaseId) {
            this.owner = owner;
            this.key = key;
            this.localUdpEndpoint = localUdpEndpoint;
            this.leaseId = leaseId;
        }

        public InetSocketAddress localUdpEndpoint() {
            return localUdpEndpoint;
        }

        public String leaseId() {
            return leaseId;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                owner.releaseClientCarrier(key);
            }
        }
    }

    private static final class ClientCarrierSlot {
        final ClientCarrierKey key;
        final String leaseId;
        final ManagedProcess process;
        final Path secretFile;
        final InetSocketAddress localEndpoint;
        final AtomicInteger refCount = new AtomicInteger(0);
        volatile long zeroRefSinceMillis = -1L;
        volatile CarrierLifecycleState state = CarrierLifecycleState.READY;

        ClientCarrierSlot(ClientCarrierKey key, String leaseId, ManagedProcess process,
                          Path secretFile, InetSocketAddress localEndpoint) {
            this.key = key;
            this.leaseId = leaseId;
            this.process = process;
            this.secretFile = secretFile;
            this.localEndpoint = localEndpoint;
        }

        void destroy() {
            state = CarrierLifecycleState.CLOSED;
            try {
                if (process != null) {
                    process.close();
                }
            } catch (Throwable ignored) {
            }
            deleteQuietly(secretFile);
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
        long nowMillis = clockMillis.getAsLong();
        long nowSec = nowMillis / 1000L;
        long expSec = nowSec + udp2rawConfig.getLeaseTtlSeconds();

        if (type == CarrierType.PORT_HOPPING) {
            if (hopPortFirst <= 0 || hopPortLast <= hopPortFirst) {
                throw new IllegalStateException("Server UDP port hopping pool is not configured");
            }
            String leaseId = randomToken(16);
            int gen = generation.get();
            serverLeases.put(leaseId, new LeaseEntry(leaseId, peerId, type, expSec, gen));
            return new CarrierLease(leaseId, type.wireName, null, hopPortFirst,
                    hopPortFirst, hopPortLast, "udp", CarrierLease.FORCED_CIPHER_MODE, "none",
                    nowSec, expSec, gen, serverInstanceId, null);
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
                ensureServerUdp2rawRunningLocked();
                String leaseId = randomToken(16);
                int gen = generation.get();
                serverLeases.put(leaseId, new LeaseEntry(leaseId, peerId, type, expSec, gen));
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

    public CarrierLease renewLease(String leaseId) {
        if (closed || !serverRole || leaseId == null) {
            return null;
        }
        LeaseEntry entry = serverLeases.get(leaseId);
        if (entry == null) {
            return null;
        }
        long nowSec = clockMillis.getAsLong() / 1000L;
        if (nowSec >= entry.expiresAtEpochSec) {
            serverLeases.remove(leaseId, entry);
            return null;
        }
        long nextExp = nowSec + udp2rawConfig.getLeaseTtlSeconds();
        entry.expiresAtEpochSec = nextExp;
        if (entry.type == CarrierType.EXTERNAL_UDP2RAW) {
            synchronized (serverCarrierLock) {
                if (serverUdp2rawProcess == null || !serverUdp2rawProcess.isAlive()) {
                    ensureServerUdp2rawRunningLocked();
                }
                serverZeroLeaseSinceMillis = -1L;
                return new CarrierLease(leaseId, entry.type.wireName, null, serverUdp2rawBoundPort,
                        0, 0, udp2rawConfig.getRawMode(), CarrierLease.FORCED_CIPHER_MODE,
                        udp2rawConfig.getAuthMode(), nowSec, nextExp, entry.generation,
                        serverInstanceId, serverCarrierSecret);
            }
        }
        return new CarrierLease(leaseId, entry.type.wireName, null,
                entry.type == CarrierType.PORT_HOPPING ? hopPortFirst : serverTargetUdpPort,
                hopPortFirst, hopPortLast, "udp", CarrierLease.FORCED_CIPHER_MODE, "none",
                nowSec, nextExp, entry.generation, serverInstanceId, null);
    }

    public boolean releaseLease(String leaseId) {
        if (leaseId == null) {
            return false;
        }
        LeaseEntry removed = serverLeases.remove(leaseId);
        if (removed != null && removed.type == CarrierType.EXTERNAL_UDP2RAW) {
            synchronized (serverCarrierLock) {
                if (!hasActiveServerUdp2rawLease()) {
                    serverZeroLeaseSinceMillis = clockMillis.getAsLong();
                }
            }
        }
        return removed != null;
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
        String host = (remoteHost != null && !remoteHost.trim().isEmpty())
                ? remoteHost.trim() : lease.getRemoteHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("remoteHost required for client udp2raw carrier");
        }
        ClientCarrierKey key = new ClientCarrierKey(host, lease.getRemotePort(), lease.getRawMode(), lease.getAuthMode());
        synchronized (clientCarriers) {
            ClientCarrierSlot existing = clientCarriers.get(key);
            if (existing != null && existing.process != null && existing.process.isAlive()
                    && existing.state == CarrierLifecycleState.READY) {
                existing.refCount.incrementAndGet();
                existing.zeroRefSinceMillis = -1L;
                return new ClientCarrierHandle(this, key, existing.localEndpoint, existing.leaseId);
            }
            if (existing != null) {
                existing.destroy();
                clientCarriers.remove(key, existing);
            }
            int localPort = allocateFreeLocalUdpPort();
            String secret = lease.getCarrierKey() != null && !lease.getCarrierKey().isEmpty()
                    ? lease.getCarrierKey() : randomToken(24);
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
                ClientCarrierSlot slot = new ClientCarrierSlot(key, lease.getLeaseId(), proc, secretFile, localEp);
                slot.refCount.set(1);
                clientCarriers.put(key, slot);
                return new ClientCarrierHandle(this, key, localEp, lease.getLeaseId());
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

    private void releaseClientCarrier(ClientCarrierKey key) {
        synchronized (clientCarriers) {
            ClientCarrierSlot slot = clientCarriers.get(key);
            if (slot == null) {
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
            this.serverUdp2rawProcess = proc;
            this.serverSecretFile = secretFile;
            this.serverCarrierSecret = secret;
            this.serverUdp2rawBoundPort = proc.localBindPort() > 0 ? proc.localBindPort() : listenPort;
            this.serverUdp2rawState = CarrierLifecycleState.READY;
            this.serverProcessStarts.incrementAndGet();
            this.lastServerError = null;
            log.info("Started shared server udp2raw carrier listenPort={} targetUdpPort={} rawMode={} cipherMode=none authMode={}",
                    serverUdp2rawBoundPort, serverTargetUdpPort, udp2rawConfig.getRawMode(), udp2rawConfig.getAuthMode());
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

    private boolean hasActiveServerUdp2rawLease() {
        for (LeaseEntry e : serverLeases.values()) {
            if (e.type == CarrierType.EXTERNAL_UDP2RAW) {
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

        // 1. Server leases + idle grace teardown
        if (serverRole) {
            boolean removedAnyU2r = false;
            for (Map.Entry<String, LeaseEntry> kv : serverLeases.entrySet()) {
                LeaseEntry entry = kv.getValue();
                if (nowSec >= entry.expiresAtEpochSec) {
                    if (serverLeases.remove(kv.getKey(), entry) && entry.type == CarrierType.EXTERNAL_UDP2RAW) {
                        removedAnyU2r = true;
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
            }
        }

        // 2. Client shared carriers idle grace teardown
        synchronized (clientCarriers) {
            List<ClientCarrierKey> toRemove = new ArrayList<>();
            for (Map.Entry<ClientCarrierKey, ClientCarrierSlot> kv : clientCarriers.entrySet()) {
                ClientCarrierSlot slot = kv.getValue();
                if (slot.refCount.get() <= 0 && slot.zeroRefSinceMillis >= 0L
                        && (nowMillis - slot.zeroRefSinceMillis) >= graceMillis) {
                    slot.destroy();
                    toRemove.add(kv.getKey());
                }
            }
            for (ClientCarrierKey k : toRemove) {
                clientCarriers.remove(k);
            }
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
        argv.add(listenHost + ":" + listenPort);
        argv.add("-r");
        argv.add(remoteHost + ":" + remotePort);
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

    private static Path writeUdp2rawSecretConf(String secret) throws IOException {
        // wangyu-/udp2raw --conf-file reads "-k <secret>" cleanly without exposing it in ps/proc argv!
        return ShellCommand.writeRestrictedSecretFile(null, "rx-udp2raw-", "-k " + secret + "\n");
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

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (reaperFuture != null) {
            reaperFuture.cancel(false);
        }
        serverLeases.clear();
        synchronized (serverCarrierLock) {
            serverUdp2rawState = CarrierLifecycleState.CLOSED;
            stopServerUdp2rawLocked();
        }
        synchronized (clientCarriers) {
            for (ClientCarrierSlot slot : clientCarriers.values()) {
                slot.destroy();
            }
            clientCarriers.clear();
        }
    }
}
