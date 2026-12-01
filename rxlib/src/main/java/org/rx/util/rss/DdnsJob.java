package org.rx.util.rss;

import io.netty.util.NetUtil;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Tasks;
import org.rx.net.Sockets;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Cold worker job: public IPv4 observation (peer observation first, direct HTTPS fallback)
 * and non-reentrant execution of configured local DDNS hook commands.
 */
@Slf4j
final class DdnsJob implements AutoCloseable {
    interface PublicIp { String observe() throws Exception; }
    interface Local { void run(String[] command, RssClientConf conf, Map<String, String> environment) throws Exception; }

    private final PublicIp publicIp;
    private final Local local;
    private final AtomicBoolean running = new AtomicBoolean();
    private String lastObservedIp;
    private ScheduledFuture<?> task;
    private int periodSeconds;

    DdnsJob(PublicIp publicIp, Local local) {
        this.publicIp = publicIp;
        this.local = local;
    }

    static DdnsJob production() {
        return production(RssClient::observedWowPublicIp);
    }

    static DdnsJob production(PublicIp peerObserver) {
        return new DdnsJob(() -> {
            try {
                String peer = peerObserver == null ? null : peerObserver.observe();
                if (peer != null) return peer;
            } catch (Exception ignored) { /* Explicit failover to validated independent HTTPS observers. */ }
            return Sockets.getPublicIp(false);
        }, LocalCommand::run);
    }

    static boolean shouldSchedule(RssClientConf conf) {
        return conf != null && conf.ddnsJobSeconds > 0
                && conf.ddnsLocalCommands != null && !conf.ddnsLocalCommands.isEmpty();
    }

    synchronized boolean configure(RssClientConf conf, Supplier<RssClientConf> liveConfSupplier) {
        boolean enabled = shouldSchedule(conf);
        int nextPeriod = enabled ? conf.ddnsJobSeconds : 0;
        if (task != null && (!enabled || periodSeconds != nextPeriod)) {
            task.cancel(false);
            task = null;
            periodSeconds = 0;
        }
        if (!enabled || task != null) {
            return false;
        }
        periodSeconds = nextPeriod;
        task = Tasks.schedulePeriod(() -> {
            RssClientConf current = liveConfSupplier == null ? conf : liveConfSupplier.get();
            if (shouldSchedule(current)) {
                run(current);
            }
        }, nextPeriod * 1000L);
        return true;
    }

    synchronized void stop() {
        if (task != null) {
            task.cancel(false);
            task = null;
            periodSeconds = 0;
        }
    }

    synchronized boolean isScheduled() {
        return task != null && !task.isCancelled();
    }

    @Override
    public void close() {
        stop();
    }

    void run(RssClientConf conf) {
        if (conf == null || !running.compareAndSet(false, true)) return;
        try {
            String ip = null;
            try {
                String observed = publicIp.observe();
                if (observed != null && NetUtil.isValidIpV4Address(observed)
                        && WowEndpointRegistry.publicIpv4(Sockets.parseIpAddress(observed))) {
                    ip = observed;
                }
            } catch (Exception error) {
                log.warn("ddns public IPv4 observation failed type={}", error.getClass().getSimpleName());
            }
            boolean changed = ip != null && !ip.equals(lastObservedIp);
            if (ip != null) {
                lastObservedIp = ip;
            }
            if (conf.ddnsLocalCommands != null && !conf.ddnsLocalCommands.isEmpty()) {
                Map<String, String> environment = new LinkedHashMap<>();
                environment.put("RSS_DDNS_IPV4", ip == null ? "" : ip);
                environment.put("RSS_DDNS_CHANGED", changed ? "1" : "0");
                environment.put("RSS_DDNS_OBSERVED_SUCCESS", ip != null ? "1" : "0");
                for (int i = 0; i < conf.ddnsLocalCommands.size(); i++) {
                    String[] cmd = conf.ddnsLocalCommands.get(i);
                    if (cmd == null || cmd.length == 0) {
                        continue;
                    }
                    try {
                        local.run(cmd, conf, environment);
                    } catch (Exception error) {
                        log.warn("ddns local hook[{}] failed type={}", i, error.getClass().getSimpleName());
                    }
                }
            }
        } finally {
            running.set(false);
        }
    }

    /** Only owns its own process and (on Linux) its newly isolated process group. */
    static final class LocalCommand {
        private LocalCommand() {}

        static void run(String[] rawCommand, RssClientConf conf, Map<String, String> environment) throws Exception {
            boolean windows = File.separatorChar == '\\';
            List<String> command = new ArrayList<>();
            if (!windows) {
                File setsid = new File("/usr/bin/setsid");
                if (!setsid.canExecute()) throw new UnsupportedOperationException("isolated process groups unavailable");
                command.add(setsid.getPath());
                command.add("--");
            } else if (!modernPidAvailable()) {
                // Java 8 Windows has no supported child PID API. Do not launch an unkillable process tree.
                throw new UnsupportedOperationException("Windows process-tree supervision requires Java 9+");
            }
            command.addAll(Arrays.asList(rawCommand.clone()));
            for (String argument : command) {
                if (argument == null || argument.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("invalid local command argument");
                }
            }
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().putAll(environment);
            File nullFile = new File(windows ? "NUL" : "/dev/null");
            builder.redirectOutput(nullFile);
            builder.redirectError(nullFile);
            builder.redirectInput(nullFile);
            int timeout = Math.max(1, Math.min(60, conf.ddnsLocalCommandTimeoutSeconds));
            Process process = builder.start();
            try {
                if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                    terminate(process, windows);
                    throw new TimeoutException("local hook exceeded configured deadline");
                }
                if (process.exitValue() != 0) {
                    log.warn("ddns local hook exited code={}", process.exitValue());
                }
            } finally {
                if (process.isAlive()) {
                    terminate(process, windows);
                }
            }
        }

        private static boolean modernPidAvailable() {
            try { Process.class.getMethod("pid"); return true; } catch (NoSuchMethodException ignored) { return false; }
        }

        private static long pid(Process process) throws Exception {
            try {
                Method pid = Process.class.getMethod("pid");
                return ((Number) pid.invoke(process)).longValue();
            } catch (NoSuchMethodException ignored) {
                Field pid = process.getClass().getDeclaredField("pid");
                pid.setAccessible(true);
                return pid.getLong(process);
            }
        }

        private static void terminate(Process process, boolean windows) throws Exception {
            // Require the original Process handle still alive before using its PID; no saved PID reuse.
            if (!process.isAlive()) return;
            try {
                long pid = pid(process);
                List<String> kill;
                if (windows) {
                    kill = Arrays.asList("taskkill.exe", "/PID", Long.toString(pid), "/T", "/F");
                } else {
                    String stat = new String(Files.readAllBytes(Paths.get("/proc/" + pid + "/stat")), StandardCharsets.US_ASCII);
                    String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                    if (fields.length < 4 || !Long.toString(pid).equals(fields[2]) || !Long.toString(pid).equals(fields[3])) {
                        process.destroyForcibly();
                        throw new IllegalStateException("child process group isolation not confirmed");
                    }
                    kill = Arrays.asList("/bin/kill", "-KILL", "--", "-" + pid);
                }
                if (!process.isAlive()) return;
                Process killer = new ProcessBuilder(kill)
                        .redirectOutput(new File(windows ? "NUL" : "/dev/null"))
                        .redirectError(new File(windows ? "NUL" : "/dev/null"))
                        .start();
                try { killer.waitFor(3, TimeUnit.SECONDS); }
                finally { if (killer.isAlive()) killer.destroyForcibly(); }
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                process.waitFor(3, TimeUnit.SECONDS);
            }
        }
    }
}
