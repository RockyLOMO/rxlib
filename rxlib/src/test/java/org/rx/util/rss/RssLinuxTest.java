package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.rx.net.Sockets;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(10)
class RssLinuxTest {
    @TempDir Path dir;

    private ProcessBuilder shell() {
        File sh = File.separatorChar == '\\'
                ? new File("C:/Program Files/Git/usr/bin/sh.exe") : new File("/bin/sh");
        assumeTrue(sh.isFile(), "POSIX shell unavailable");
        return new ProcessBuilder(sh.getPath()).directory(dir.toFile());
    }

    private String fixture() throws IOException {
        String script = RssLinux.script("/rss-net.sh");
        assertTrue(script.contains("limit=/proc/sys/net/core/rmem_max"));
        script = script.replace("/proc/sys/net/core/rmem_max", "rmem_max");
        assertFalse(script.contains("/proc"));
        assertFalse(script.contains("\r"));
        return script;
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void neverLowersOrRewritesSufficientLimit(int delta) throws Exception {
        Path file = dir.resolve("rmem_max");
        int request = Sockets.UDP_SOCKET_BUF_BYTES;
        Files.write(file, (request + delta + "\n").getBytes(US_ASCII));
        String script = fixture();
        if (delta < 0) {
            assertEquals(0, RssLinux.run(shell(), script, 3000));
        }
        Files.setLastModifiedTime(file, FileTime.fromMillis(946684800000L));
        FileTime before = Files.getLastModifiedTime(file);
        assertEquals(0, RssLinux.run(shell(), script, 3000));
        assertEquals(before, Files.getLastModifiedTime(file));
        assertEquals(Math.max(request, request + delta) + "\n", new String(Files.readAllBytes(file), US_ASCII));
    }

    @Test
    void readsCompleteSysctlValueWithoutWritePath() throws Exception {
        String script = fixture();
        String probe = script.substring(0, script.indexOf("[ \"$current\" -ge"));
        assertTrue(probe.contains("/bin/cat \"$limit\""));
        assertFalse(probe.contains(">"));
        if (System.getProperty("os.name", "").startsWith("Linux")) {
            probe = probe.replace("limit=rmem_max", "limit=/proc/sys/kernel/pid_max");
        } else {
            Files.write(dir.resolve("rmem_max"), "4194304\n".getBytes(US_ASCII));
        }
        assertEquals(0, RssLinux.run(shell(), probe + "[ \"$current\" -gt 9 ] || exit 6\n", 3000));
    }

    @Test
    void unavailableOrMalformedValueIsNeverOverwritten() throws Exception {
        Path file = dir.resolve("rmem_max");
        String script = fixture();
        assertEquals(3, RssLinux.run(shell(), script, 3000));
        assertFalse(Files.exists(file));
        for (String invalid : new String[]{"", "-1\n", "12x\n", "12\n34\n", "9999999999999999999999999\n"}) {
            Files.write(file, invalid.getBytes(US_ASCII));
            assertEquals(3, RssLinux.run(shell(), script, 3000));
            assertEquals(invalid, new String(Files.readAllBytes(file), US_ASCII));
        }
    }

    @Test
    void failedWriteAndFailedVerificationHaveDistinctExitCodes() throws Exception {
        Files.write(dir.resolve("rmem_max"), "1\n".getBytes(US_ASCII));
        String script = fixture();
        assertEquals(4, RssLinux.run(shell(), script.replace("> \"$limit\"", "> ."), 3000));
        assertEquals(5, RssLinux.run(shell(), script.replace("> \"$limit\"", "> other"), 3000));
    }

    @Test
    void startupGuardAndResourceLoading() throws Exception {
        assertTrue(RssLinux.enabled("Linux", "true"));
        assertFalse(RssLinux.enabled("Linux", "false"));
        assertFalse(RssLinux.enabled("Windows 11", "true"));
        assertFalse(RssLinux.script("/rss-udp-hops.sh").contains("\r"));
        assertThrows(IOException.class, () -> RssLinux.script("/nonexistent-rss-resource.sh"));
    }

    @Test
    void timeoutDoesNotBlockStartup() throws Exception {
        assertEquals(-1, RssLinux.run(shell(), "while :; do :; done\n", 30));
    }
}
