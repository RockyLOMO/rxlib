package org.rx.net;

import org.junit.jupiter.api.Test;
import org.rx.core.RxConfig;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class PublicIpObserverTest {
    @Test void domesticAgreementStopsBeforeForeignEndpoints() {
        String[] endpoints = {"https://myip.ipip.net/json", "https://ip.3322.net/", "https://api.ipify.org/"};
        List<String> called = new ArrayList<>();
        String ip = PublicIpObserver.observe(endpoints, endpoint -> {
            called.add(endpoint); return endpoint.contains("ipip") ? "{\"data\":{\"ip\":\"58.209.44.49\"}}" : "58.209.44.49\n";
        });
        assertEquals("58.209.44.49", ip); assertEquals(2, called.size());
    }
    @Test void errorsAndDisagreementFallBackWithoutAcceptingOneVote() {
        String[] endpoints = {"https://a.example/", "https://b.example/", "https://c.example/", "https://d.example/"};
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, endpoint -> {
            if (endpoint.contains("a.example")) throw new IllegalStateException("fixture");
            return endpoint.contains("b.example") ? "58.209.44.50" : "58.209.44.49";
        }));
        assertThrows(IllegalStateException.class, () -> PublicIpObserver.observe(new String[]{"https://same.example/a", "https://same.example/b"}, endpoint -> "58.209.44.49"));
    }
    @Test void errorPagesPrivateIpv6AndCredentialsAreRejected() {
        for (String body : new String[]{"Error: server 58.209.44.49 failed", "<html>58.209.44.49</html>", "192.168.31.4", "::1", "58.209.44.49 58.209.44.50", "{\"ip\":\"58.209.44.49\"}"})
            assertThrows(IllegalArgumentException.class, () -> PublicIpObserver.parse(URI.create("https://ip.3322.net/"), body));
        assertThrows(IllegalStateException.class, () -> PublicIpObserver.observe(new String[]{"http://a.example/", "https://secret@b.example/"}, endpoint -> "58.209.44.49"));
        assertThrows(IllegalArgumentException.class, () -> PublicIpObserver.parse(URI.create("https://myip.ipip.net/json"), "{\"data\":{\"ip\":\"10.1.1.1\"}}"));
    }

    @Test void backoffSkipsCoolingDownSourcesFallsBackWhenNeededAndResetsOnRecovery() {
        String[] endpoints = {"https://a.example/", "https://b.example/", "https://c.example/"};
        PublicIpObserver.BackoffState backoff = new PublicIpObserver.BackoffState();
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AtomicBoolean aHealthy = new AtomicBoolean(false);
        AtomicBoolean bHealthy = new AtomicBoolean(true);
        List<String> called = new ArrayList<>();
        PublicIpObserver.Reader reader = endpoint -> {
            called.add(endpoint);
            if (endpoint.contains("a.example") && !aHealthy.get()) {
                throw new IllegalStateException("waf-400");
            }
            if (endpoint.contains("b.example") && !bHealthy.get()) {
                throw new IllegalStateException("b-down");
            }
            return "58.209.44.49\n";
        };

        // Call 1: a fails (60s cooldown), b and c agree.
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://a.example/", "https://b.example/", "https://c.example/"), called);

        // Call 2 (+15s): a is skipped while cooling down; only b and c queried.
        called.clear();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(15));
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://b.example/", "https://c.example/"), called);

        // Call 3 (+61s from start): a cooldown expired, retried, fails 2nd time (180s cooldown).
        called.clear();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(46));
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://a.example/", "https://b.example/", "https://c.example/"), called);

        // Call 4 (+120s from call 3): still within 180s cooldown -> a skipped.
        called.clear();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(120));
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://b.example/", "https://c.example/"), called);

        // Call 5 (+10s): b goes down while a recovers; Pass 2 must fall back to cooling-down a and clear its backoff.
        called.clear();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
        bHealthy.set(false);
        aHealthy.set(true);
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://b.example/", "https://c.example/", "https://a.example/"), called);

        // Call 6 (+1s): a's backoff was cleared on recovery, so a + c immediately agree without touching cooling-down b.
        called.clear();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertEquals("58.209.44.49", PublicIpObserver.observe(endpoints, reader, backoff, clock::get));
        assertEquals(Arrays.asList("https://a.example/", "https://c.example/"), called);
    }

    @Test void defaultPublicIpEndpointsPrioritizeHealthySources() {
        List<String> defaults = Arrays.asList(new RxConfig.NetConfig().getPublicIpEndpoints());
        assertEquals("https://ip.3322.net/", defaults.get(0));
        assertTrue(defaults.contains("https://icanhazip.com/"));
        assertTrue(defaults.contains("https://checkip.amazonaws.com/"));
        assertFalse(defaults.contains("https://api.ipify.org/"));
    }
}
