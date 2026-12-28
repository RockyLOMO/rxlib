package org.rx.util.rss;

import lombok.extern.slf4j.Slf4j;
import org.rx.net.Sockets;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;
import java.util.concurrent.TimeUnit;

@Slf4j
final class RssLinux {
    private RssLinux() { }

    static String script(String name) throws IOException {
        try (InputStream resource = RssLinux.class.getResourceAsStream(name)) {
            if (resource == null) {
                throw new IOException("Missing RSS resource " + name);
            }
            try (Scanner scanner = new Scanner(resource, "UTF-8")) {
                return scanner.useDelimiter("\\A").next().replace("\r", "");
            }
        }
    }

    static boolean enabled(String osName, String setting) {
        return osName.startsWith("Linux") && Boolean.parseBoolean(setting);
    }

    static void tuneRmem() {
        try {
            if (!enabled(System.getProperty("os.name", ""), System.getProperty("app.rss.tuneRmem", "true"))) {
                return;
            }
            if (Sockets.isEventLoopThread()) {
                log.warn("RSS skips net.core.rmem_max check on EventLoop");
                return;
            }
            run(new ProcessBuilder("/bin/sh"), script("/rss-net.sh"), 1000);
        } catch (IOException | RuntimeException e) {
            log.warn("RSS net.core.rmem_max check unavailable, continuing: {}", e.toString());
        }
    }

    static int run(ProcessBuilder shell, String script, long timeoutMillis) throws IOException {
        shell.command(shell.command().get(0), "-s", "--", Integer.toString(Sockets.UDP_SOCKET_BUF_BYTES));
        shell.environment().clear();
        Process process = shell.redirectErrorStream(true).start();
        try {
            try (OutputStream input = process.getOutputStream()) {
                input.write(script.getBytes(StandardCharsets.UTF_8));
            }
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                log.warn("RSS net.core.rmem_max check timed out, continuing");
                return -1;
            }
            int code = process.exitValue();
            if (code != 0) {
                log.warn("RSS net.core.rmem_max check failed (exit {}), continuing", code);
            } else {
                log.info("RSS net.core.rmem_max >= {} bytes", Sockets.UDP_SOCKET_BUF_BYTES);
            }
            return code;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("RSS net.core.rmem_max check interrupted, continuing");
            return -1;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            process.getInputStream().close();
        }
    }
}
