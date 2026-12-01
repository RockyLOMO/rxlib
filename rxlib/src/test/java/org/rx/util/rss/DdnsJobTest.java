package org.rx.util.rss;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rx.core.config.YamlConfigSource;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DdnsJobTest {
    static RssClientConf conf() {
        RssClientConf conf = new RssClientConf();
        conf.ddnsJobSeconds = 15;
        conf.ddnsLocalCommands = Collections.singletonList(new String[]{"fixture-program", "fixture-argument"});
        return conf;
    }

    @Test
    void localCommandsRunSequentiallyWithFailureIsolationAndChangeTracking() {
        AtomicReference<String> ip = new AtomicReference<>("58.209.44.49");
        List<String> invoked = new ArrayList<>();
        List<Map<String, String>> envs = new ArrayList<>();
        DdnsJob job = new DdnsJob(ip::get, (cmd, c, e) -> {
            invoked.add(cmd[0]);
            envs.add(e);
            if ("failing-hook".equals(cmd[0])) {
                throw new IllegalStateException("hook failed");
            }
        });
        RssClientConf conf = new RssClientConf();
        conf.ddnsJobSeconds = 15;
        conf.ddnsLocalCommands = Arrays.asList(
                new String[]{"failing-hook", "arg1"},
                new String[]{"second-hook", "arg2"});

        job.run(conf);
        assertEquals(Arrays.asList("failing-hook", "second-hook"), invoked);
        assertEquals("58.209.44.49", envs.get(0).get("RSS_DDNS_IPV4"));
        assertEquals("1", envs.get(0).get("RSS_DDNS_CHANGED"));
        assertEquals("1", envs.get(0).get("RSS_DDNS_OBSERVED_SUCCESS"));
        assertEquals("58.209.44.49", envs.get(1).get("RSS_DDNS_IPV4"));
        assertEquals("1", envs.get(1).get("RSS_DDNS_CHANGED"));
        assertEquals("1", envs.get(1).get("RSS_DDNS_OBSERVED_SUCCESS"));
        assertNull(envs.get(0).get("RSS_DDNS_PROVIDER_UPDATED"));
        assertNull(envs.get(0).get("RSS_DDNS_PROVIDER_SUCCESS"));

        job.run(conf);
        assertEquals(4, invoked.size());
        assertEquals("58.209.44.49", envs.get(2).get("RSS_DDNS_IPV4"));
        assertEquals("0", envs.get(2).get("RSS_DDNS_CHANGED"));
        assertEquals("1", envs.get(2).get("RSS_DDNS_OBSERVED_SUCCESS"));

        ip.set("58.209.44.50");
        job.run(conf);
        assertEquals(6, invoked.size());
        assertEquals("58.209.44.50", envs.get(4).get("RSS_DDNS_IPV4"));
        assertEquals("1", envs.get(4).get("RSS_DDNS_CHANGED"));
        assertEquals("1", envs.get(4).get("RSS_DDNS_OBSERVED_SUCCESS"));
    }

    @Test
    void invalidPublicObservationClearsHookEnvironmentAndRecovers() {
        AtomicReference<String> ip = new AtomicReference<>("192.168.31.4");
        List<Map<String, String>> local = new ArrayList<>();
        DdnsJob job = new DdnsJob(ip::get, (cmd, c, e) -> local.add(e));
        RssClientConf conf = conf();

        job.run(conf);
        assertEquals("", local.get(0).get("RSS_DDNS_IPV4"));
        assertEquals("0", local.get(0).get("RSS_DDNS_CHANGED"));
        assertEquals("0", local.get(0).get("RSS_DDNS_OBSERVED_SUCCESS"));

        ip.set("58.209.44.49");
        job.run(conf);
        assertEquals("58.209.44.49", local.get(1).get("RSS_DDNS_IPV4"));
        assertEquals("1", local.get(1).get("RSS_DDNS_CHANGED"));
        assertEquals("1", local.get(1).get("RSS_DDNS_OBSERVED_SUCCESS"));

        assertTrue(RssClient.shouldScheduleDdns(conf));
        conf.ddnsLocalCommands = Collections.emptyList();
        assertFalse(RssClient.shouldScheduleDdns(conf));
        conf.ddnsLocalCommands = null;
        assertFalse(RssClient.shouldScheduleDdns(conf));
    }

    @Test
    void concurrentTicksDoNotReenterAndScheduleLifecycleStopsCleanly() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger local = new AtomicInteger(), observes = new AtomicInteger();
        DdnsJob job = new DdnsJob(() -> {
            observes.incrementAndGet();
            entered.countDown();
            release.await(3, TimeUnit.SECONDS);
            return "58.209.44.49";
        }, (cmd, c, e) -> local.incrementAndGet());
        RssClientConf conf = conf();
        Thread worker = new Thread(() -> job.run(conf));
        worker.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        job.run(conf);
        assertEquals(1, observes.get());
        release.countDown();
        worker.join(4000);
        assertFalse(worker.isAlive());
        assertEquals(1, local.get());

        RssClientConf replacement = conf();
        replacement.ddnsLocalCommands = null;
        job.run(replacement);
        assertEquals(2, observes.get());
        assertEquals(1, local.get());

        // Schedule lifecycle: start -> unchanged no-op -> period change -> stop
        DdnsJob scheduled = new DdnsJob(() -> "58.209.44.49", (cmd, c, e) -> {});
        try {
            assertTrue(scheduled.configure(conf, () -> conf));
            assertTrue(scheduled.isScheduled());
            assertFalse(scheduled.configure(conf, () -> conf));
            RssClientConf periodChanged = conf();
            periodChanged.ddnsJobSeconds = 30;
            assertTrue(scheduled.configure(periodChanged, () -> periodChanged));
            assertTrue(scheduled.isScheduled());
            assertFalse(scheduled.configure(null, () -> null));
            assertFalse(scheduled.isScheduled());
        } finally {
            scheduled.close();
        }
    }

    @Test
    void newConfigurationSecretsDeserializeFromJsonAndYamlButNeverPrint(@TempDir Path temp) throws Exception {
        RssClientConf conf = JSON.parseObject(
                "{\"wowEndpointWriterKey\":\"secret-fixture-writer\","
                        + "\"ddnsLocalCommands\":[[\"private-program-1\",\"private-arg-1\"],[\"private-program-2\",\"private-arg-2\"]]}",
                RssClientConf.class);
        assertEquals("secret-fixture-writer", conf.wowEndpointWriterKey);
        assertNotNull(conf.ddnsLocalCommands);
        assertEquals(2, conf.ddnsLocalCommands.size());
        assertArrayEquals(new String[]{"private-program-1", "private-arg-1"}, conf.ddnsLocalCommands.get(0));
        assertArrayEquals(new String[]{"private-program-2", "private-arg-2"}, conf.ddnsLocalCommands.get(1));
        assertFalse(JSON.toJSONString(conf).contains("secret-fixture-writer"));
        assertFalse(conf.toString().contains("secret-fixture-writer"));
        assertFalse(JSON.toJSONString(conf).contains("private-program-1"));
        assertFalse(conf.toString().contains("private-arg-2"));

        // Verify real YAML loading via YamlConfigSource
        Path yml = temp.resolve("conf.yml");
        String yaml = "ddnsJobSeconds: 15\n"
                + "ddnsLocalCommands:\n"
                + "  - ['python3', '/srv/wow/wow-realm-wan-sync.py']\n"
                + "  - ['python3', '/home/rss/ddns-dynadot.py']\n"
                + "ddnsLocalCommandTimeoutSeconds: 10\n";
        Files.write(yml, yaml.getBytes(StandardCharsets.UTF_8));
        YamlConfigSource<RssClientConf> source = new YamlConfigSource<>("rss-ddns-test", RssClientConf.class, yml.toString());
        try {
            source.start();
            RssClientConf loaded = source.current();
            assertNotNull(loaded.ddnsLocalCommands);
            assertEquals(2, loaded.ddnsLocalCommands.size());
            assertArrayEquals(new String[]{"python3", "/srv/wow/wow-realm-wan-sync.py"}, loaded.ddnsLocalCommands.get(0));
            assertArrayEquals(new String[]{"python3", "/home/rss/ddns-dynadot.py"}, loaded.ddnsLocalCommands.get(1));
        } finally {
            source.close();
        }
    }

    @Test
    void localProcessDeadlineAndEnvironment(@TempDir Path temp) throws Exception {
        boolean windows = File.separatorChar == '\\';
        if (windows) {
            try {
                Process.class.getMethod("pid");
            } catch (NoSuchMethodException ignored) {
                Assumptions.assumeTrue(false, "Java8 Windows intentionally refuses unsupervised local process trees");
            }
        }
        RssClientConf conf = conf();
        conf.ddnsLocalCommandTimeoutSeconds = 1;
        Path script = temp.resolve(windows ? "hook.ps1" : "hook.sh"), output = temp.resolve("env.txt");
        String source = windows
                ? "param([string]$out)\r\n[IO.File]::WriteAllText($out,$env:RSS_DDNS_IPV4)\r\nStart-Sleep -Seconds 60\r\n"
                : "#!/bin/sh\nprintf '%s' \"$RSS_DDNS_IPV4\" > \"$1\"\nsleep 60\n";
        Files.write(script, source.getBytes(StandardCharsets.UTF_8));
        String[] cmd = windows
                ? new String[]{"powershell.exe", "-NoProfile", "-File", script.toString(), output.toString()}
                : new String[]{"/bin/sh", script.toString(), output.toString()};
        long started = System.nanoTime();
        assertThrows(java.util.concurrent.TimeoutException.class,
                () -> DdnsJob.LocalCommand.run(cmd, conf, Collections.singletonMap("RSS_DDNS_IPV4", "58.209.44.49")));
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 7);
        assertEquals("58.209.44.49", new String(Files.readAllBytes(output), StandardCharsets.UTF_8));
    }

    @Test
    void configValidationAndChangeDetectionForLocalCommands() {
        RssClientConf conf = minimalValidRssConf();
        conf.ddnsJobSeconds = 15;
        conf.ddnsLocalCommands = Arrays.asList(
                new String[]{"python3", "/srv/wow/wow-realm-wan-sync.py"},
                new String[]{"python3", "/home/rss/ddns-dynadot.py"});
        assertTrue(RssClient.shouldScheduleDdns(conf));
        assertTrue(RssClient.normalizeAndValidateRssConfig(conf));

        assertTrue(RssClient.sameLocalCommands(
                Arrays.asList(new String[]{"a", "b"}, new String[]{"c"}),
                Arrays.asList(new String[]{"a", "b"}, new String[]{"c"})));
        assertFalse(RssClient.sameLocalCommands(
                Collections.singletonList(new String[]{"a", "b"}),
                Collections.singletonList(new String[]{"a", "x"})));
        assertFalse(RssClient.sameLocalCommands(
                Collections.singletonList(new String[]{"a"}),
                Arrays.asList(new String[]{"a"}, new String[]{"b"})));

        // Invalid local command entries rejected
        RssClientConf badNullEntry = minimalValidRssConf();
        badNullEntry.ddnsLocalCommands = Collections.singletonList(null);
        assertFalse(RssClient.normalizeAndValidateRssConfig(badNullEntry));

        RssClientConf badEmptyEntry = minimalValidRssConf();
        badEmptyEntry.ddnsLocalCommands = Collections.singletonList(new String[0]);
        assertFalse(RssClient.normalizeAndValidateRssConfig(badEmptyEntry));

        RssClientConf badCmdNull = minimalValidRssConf();
        badCmdNull.ddnsLocalCommands = Collections.singletonList(new String[]{"fixture-program", null});
        assertFalse(RssClient.normalizeAndValidateRssConfig(badCmdNull));

        RssClientConf badCmdNul = minimalValidRssConf();
        badCmdNul.ddnsLocalCommands = Collections.singletonList(new String[]{"fixture-program", "a\0b"});
        assertFalse(RssClient.normalizeAndValidateRssConfig(badCmdNul));

        RssClientConf badCmdBlank = minimalValidRssConf();
        badCmdBlank.ddnsLocalCommands = Collections.singletonList(new String[]{"   "});
        assertFalse(RssClient.normalizeAndValidateRssConfig(badCmdBlank));
    }

    private static RssClientConf minimalValidRssConf() {
        RssClientConf conf = new RssClientConf();
        conf.socksPwd = "test-pwd";
        RssClientConf.SocksServer server = new RssClientConf.SocksServer();
        server.id = "main";
        server.type = RssClientConf.UpstreamType.SOCKS5;
        server.weight = 1;
        server.endpoint = new org.rx.net.AuthenticEndpoint(new java.net.InetSocketAddress("127.0.0.1", 1080), "u", "p");
        conf.socksServers = Collections.singletonList(server);
        ShadowUser user = new ShadowUser();
        user.setUsername("u1");
        user.setSocksUser("s1");
        user.setSsPort(18388);
        user.setSsPwd("pwd");
        conf.shadowUsers = Collections.singletonList(user);
        return conf;
    }
}
