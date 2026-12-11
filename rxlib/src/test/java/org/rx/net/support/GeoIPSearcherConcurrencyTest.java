package org.rx.net.support;

import com.sun.net.httpserver.HttpServer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GeoIPSearcherConcurrencyTest {
    Path tempDir;

    private HttpServer server;
    private String baseUrl;
    private ExecutorService pool;

    @BeforeEach
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("geoip-conc-test-");
        pool = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (pool != null) {
            pool.shutdownNow();
        }
        MmdbTestFixtureWriter.deleteTreeBestEffort(tempDir);
    }

    @Test
    public void testSingleFlight32ConcurrentFirstLookupsDownloadOnce() throws Exception {
        byte[] countryBytes = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .buildBytes();
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/Country.mmdb", ex -> {
            requests.incrementAndGet();
            sleepQuietly(150);
            sendBytes(ex, countryBytes);
        });

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(tempDir.resolve("sf-country.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb");

            int threads = 32;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<IpGeolocation>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return searcher.lookupCountry("8.8.8.8");
                }));
            }
            start.countDown();

            for (Future<IpGeolocation> f : futures) {
                IpGeolocation g = f.get(15, TimeUnit.SECONDS);
                assertEquals("GOOGLE", g.getCountryCode());
            }
            assertEquals(1, requests.get());
            assertEquals(1, searcher.countryDb.downloadCount.get());
            assertEquals(1, searcher.countryDb.publishCount.get());
        }
    }

    @Test
    public void testCityDownloadBlockingDoesNotBlockCountry() throws Exception {
        byte[] countryBytes = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .addCountry("1.1.1.1", "CLOUDFLARE", null, null)
                .buildBytes();
        byte[] cityBytes = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("8.8.8.8", "US", "美国", "United States", "山景城", "Mountain View")
                .buildBytes();

        CountDownLatch cityDownloadStarted = new CountDownLatch(1);
        CountDownLatch releaseCityDownload = new CountDownLatch(1);

        server.createContext("/Country.mmdb", ex -> sendBytes(ex, countryBytes));
        server.createContext("/City.mmdb", ex -> {
            cityDownloadStarted.countDown();
            try {
                releaseCityDownload.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendBytes(ex, cityBytes);
        });

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(tempDir.resolve("iso-country.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb");
            searcher.setCityGeoIpFile(tempDir.resolve("iso-city.mmdb").toString());
            searcher.setCityGeoIpFileUrl(baseUrl + "/City.mmdb");

            Future<IpGeolocation> cityFuture = pool.submit(() -> searcher.lookupCity("8.8.8.8"));
            assertTrue(cityDownloadStarted.await(5, TimeUnit.SECONDS));

            // While City download is blocked, Country loads & serves both miss and hit immediately
            long t0 = System.nanoTime();
            assertEquals("GOOGLE", searcher.lookupCountry("8.8.8.8").getCountryCode());
            assertEquals("CLOUDFLARE", searcher.lookupCountry("1.1.1.1").getCountryCode());
            assertEquals("GOOGLE", searcher.lookupCountry("8.8.8.8").getCountryCode());
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 1500, "Country should not wait for blocked City download, took " + elapsedMs + "ms");

            releaseCityDownload.countDown();
            assertEquals("山景城", cityFuture.get(5, TimeUnit.SECONDS).getCity());
        }
    }

    @Test
    public void testConcurrentLookupsDuringRefreshAndCloseDoNotFailOrResurrect() throws Exception {
        byte[] countryV1 = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "V1", null, null)
                .buildBytes();
        byte[] countryV2 = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "V2", null, null)
                .buildBytes();

        AtomicBoolean useV2 = new AtomicBoolean(false);
        server.createContext("/Country.mmdb", ex -> sendBytes(ex, useV2.get() ? countryV2 : countryV1));

        GeoIPSearcher searcher = new GeoIPSearcher(true);
        searcher.setGeoIpFile(tempDir.resolve("race-country.mmdb").toString());
        searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb");
        searcher.waitLoad();

        AtomicBoolean stop = new AtomicBoolean(false);
        List<Future<?>> readers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            readers.add(pool.submit(() -> {
                while (!stop.get()) {
                    IpGeolocation g = searcher.lookupCountry("8.8.8.8");
                    assertNotNull(g);
                }
            }));
        }

        for (int r = 0; r < 4; r++) {
            useV2.set((r & 1) == 0);
            assertTrue(searcher.refreshCountry());
        }
        stop.set(true);
        for (Future<?> f : readers) {
            f.get(10, TimeUnit.SECONDS);
        }

        // Verify close invalidates in-flight load so it cannot resurrect
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        server.createContext("/SlowCountry.mmdb", ex -> {
            slowStarted.countDown();
            try {
                releaseSlow.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendBytes(ex, countryV1);
        });

        searcher.setGeoIpFile(tempDir.resolve("resurrect-country.mmdb").toString());
        searcher.setGeoIpFileUrl(baseUrl + "/SlowCountry.mmdb");
        Future<Boolean> refreshFuture = pool.submit(searcher::refreshCountry);
        assertTrue(slowStarted.await(5, TimeUnit.SECONDS));

        searcher.close();
        releaseSlow.countDown();
        assertFalse(refreshFuture.get(5, TimeUnit.SECONDS));
        assertEquals(null, searcher.countryDb.snapshot);
    }

    @Test
    public void testRepeatedLoadCloseCyclesCleanly() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .writeTo(tempDir.resolve("cycle-country.mmdb"));

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl(null);
            for (int i = 0; i < 50; i++) {
                assertEquals("GOOGLE", searcher.lookupCountry("8.8.8.8").getCountryCode());
                searcher.close();
            }
        }
    }

    @Test
    public void testEventLoopDoesNotBlockAndRecoversAfterRejection() throws Exception {
        byte[] countryBytes = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .buildBytes();
        server.createContext("/Country.mmdb", ex -> {
            sleepQuietly(300);
            sendBytes(ex, countryBytes);
        });

        EventLoopGroup group = new NioEventLoopGroup(1);
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.failureCooldownNanos = 0L;
            searcher.setGeoIpFile(tempDir.resolve("el-country.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb");

            // 1. Inject rejecting executor -> EventLoop call returns NOT_READY immediately and does not wedge
            searcher.asyncExecutor = r -> {
                throw new RejectedExecutionException("saturated");
            };
            IpGeolocation rejectedResult = group.next().submit((Callable<IpGeolocation>) () -> {
                long t0 = System.nanoTime();
                IpGeolocation g = searcher.lookupCountry("8.8.8.8");
                long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertTrue(ms < 200, "EventLoop must not block, took " + ms + "ms");
                return g;
            }).get(5, TimeUnit.SECONDS);
            assertSame(GeoIPSearcher.NOT_READY, rejectedResult);

            // 2. Restore normal executor -> EventLoop triggers async load and returns NOT_READY immediately
            searcher.asyncExecutor = pool;
            IpGeolocation coldResult = group.next().submit((Callable<IpGeolocation>) () -> {
                long t0 = System.nanoTime();
                IpGeolocation g = searcher.lookupCountry("8.8.8.8");
                long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertTrue(ms < 200, "EventLoop must not block on cold start, took " + ms + "ms");
                return g;
            }).get(5, TimeUnit.SECONDS);
            assertSame(GeoIPSearcher.NOT_READY, coldResult);

            // 3. Wait for async load to complete, then EventLoop hits immediately
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            IpGeolocation warm = GeoIPSearcher.NOT_READY;
            while (System.nanoTime() < deadline) {
                warm = group.next().submit((Callable<IpGeolocation>) () -> searcher.lookupCountry("8.8.8.8"))
                        .get(5, TimeUnit.SECONDS);
                if (warm != GeoIPSearcher.NOT_READY) {
                    break;
                }
                sleepQuietly(50);
            }
            assertEquals("GOOGLE", warm.getCountryCode());
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static void sendBytes(com.sun.net.httpserver.HttpExchange ex, byte[] data) throws IOException {
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
        ex.close();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
