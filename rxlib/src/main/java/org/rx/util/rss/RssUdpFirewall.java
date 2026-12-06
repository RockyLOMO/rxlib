package org.rx.util.rss;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** The helper owns its nft table until closed explicitly or the JVM exits abruptly (stdin EOF). */
final class RssUdpFirewall {
    private RssUdpFirewall() { }

    static final class Handle implements AutoCloseable {
        private final Process process;
        private final Thread shutdownHook;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        Handle(Process process) {
            this.process = process;
            this.shutdownHook = new Thread(() -> closeInternal(true), "rss-udp-nft-cleanup");
            try {
                Runtime.getRuntime().addShutdownHook(this.shutdownHook);
            } catch (IllegalStateException | SecurityException ignored) {
            }
        }

        @Override
        public void close() {
            closeInternal(false);
        }

        private void closeInternal(boolean fromShutdownHook) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (!fromShutdownHook) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException | SecurityException ignored) {
                }
            }
            try {
                process.getOutputStream().close();
            } catch (Exception ignored) {
            }
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroy();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
                process.destroy();
            }
        }
    }

    static String buildOwnerTag(String suffix) {
        String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
        String pid = "";
        if (runtimeName != null) {
            int at = runtimeName.indexOf('@');
            String head = at > 0 ? runtimeName.substring(0, at) : runtimeName;
            pid = head.replaceAll("[^0-9]", "");
        }
        String cleanSuffix = suffix == null ? "" : suffix.replaceAll("[^A-Za-z0-9_]", "");
        if (!pid.isEmpty() && !cleanSuffix.isEmpty()) {
            return "pid_" + pid + "_" + cleanSuffix;
        }
        if (!pid.isEmpty()) {
            return "pid_" + pid;
        }
        return cleanSuffix;
    }

    static boolean start(int first, int last) throws Exception {
        Handle h = startHandle(first, last, buildOwnerTag("boot"), "");
        return h != null;
    }

    static Handle startHandle(int first, int last, String ownerTag, String allowedSelfUdpPorts) throws IOException {
        return startHandle(first, last, ownerTag, allowedSelfUdpPorts, first);
    }

    static Handle startHandle(int first, int last, String ownerTag, String allowedSelfUdpPorts, int targetUdpPort) throws IOException {
        String script;
        try (InputStream resource = RssUdpFirewall.class.getResourceAsStream("/rss-udp-hops.sh");
             Scanner scanner = new Scanner(resource, "UTF-8")) {
            script = scanner.useDelimiter("\\A").next().replace("\r", "");
        }
        int effectiveTarget = targetUdpPort >= first && targetUdpPort <= last ? targetUdpPort : first;
        Process process = new ProcessBuilder("sh", "-c", script, "rss-udp-hops",
                Integer.toString(first), Integer.toString(last),
                ownerTag == null ? "" : ownerTag,
                allowedSelfUdpPorts == null ? "" : allowedSelfUdpPorts,
                Integer.toString(effectiveTarget))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        boolean ready = false;
        try (BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.US_ASCII))) {
            ready = "ready".equals(output.readLine());
            if (!ready) {
                return null;
            }
            return new Handle(process);
        } finally {
            if (!ready) {
                process.destroy();
            }
        }
    }
}
