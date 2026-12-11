package org.rx.net.support;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GeoIPSearcherDownloadTest {
    Path tempDir;

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger httpRequests = new AtomicInteger();

    @BeforeEach
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("geoip-dl-test-");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        MmdbTestFixtureWriter.deleteTreeBestEffort(tempDir);
    }

    @Test
    public void testLocalValidFilesDoNotTriggerHttpRequests() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .writeTo(tempDir.resolve("geoip.mmdb"));
        Path cityFile = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("8.8.8.8", "US", "美国", "United States", "山景城", "Mountain View")
                .writeTo(tempDir.resolve("geoip-city.mmdb"));

        server.createContext("/Country.mmdb", ex -> {
            httpRequests.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb?rtoken=secret");
            searcher.setCityGeoIpFile(cityFile.toString());
            searcher.setCityGeoIpFileUrl(baseUrl + "/City.mmdb?rtoken=secret");

            assertEquals("GOOGLE", searcher.lookup("8.8.8.8").getCountryCode());
            assertEquals(0, httpRequests.get());
            assertEquals(0, searcher.cityDb.initCount.get());
        }
    }

    @Test
    public void testFailureModesRejectInvalidResponsesAndLeaveNoTempFiles() throws Exception {
        byte[] validCityBytes = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("8.8.8.8", "US", "美国", "United States", "山景城", "Mountain View")
                .buildBytes();
        byte[] validCountryBytes = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .buildBytes();
        byte[] htmlBytes = "<html><body>404 Not Found</body></html>".getBytes(StandardCharsets.UTF_8);
        byte[] truncatedBytes = new byte[Math.min(128, validCountryBytes.length / 2)];
        System.arraycopy(validCountryBytes, 0, truncatedBytes, 0, truncatedBytes.length);

        server.createContext("/404", ex -> {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/500", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        server.createContext("/html", ex -> sendBytes(ex, 200, htmlBytes));
        server.createContext("/truncated", ex -> sendBytes(ex, 200, truncatedBytes));
        server.createContext("/wrong-type", ex -> sendBytes(ex, 200, validCityBytes));
        server.createContext("/valid-country", ex -> sendBytes(ex, 200, validCountryBytes));
        server.createContext("/chunked-oversize", ex -> {
            ex.sendResponseHeaders(200, 0); // chunked, no Content-Length
            try (OutputStream os = ex.getResponseBody()) {
                os.write(new byte[4096]);
            }
            ex.close();
        });

        // Empty URL + missing file
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.failureCooldownNanos = 0L;
            searcher.setGeoIpFile(tempDir.resolve("missing.mmdb").toString());
            searcher.setGeoIpFileUrl(null);
            assertSame(GeoIPSearcher.NOT_READY, searcher.lookup("8.8.8.8"));
            assertFalse(searcher.refreshCountry());
        }

        String[] badPaths = {"/404", "/500", "/html", "/truncated", "/wrong-type"};
        for (int i = 0; i < badPaths.length; i++) {
            Path dir = tempDir.resolve("case-" + i);
            Files.createDirectories(dir);
            try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
                searcher.failureCooldownNanos = 0L;
                searcher.setGeoIpFile(dir.resolve("geoip.mmdb").toString());
                searcher.setGeoIpFileUrl(baseUrl + badPaths[i] + "?rtoken=secret123");
                assertSame(GeoIPSearcher.NOT_READY, searcher.lookup("8.8.8.8"), "Expected NOT_READY for " + badPaths[i]);
                assertEquals(0, countTempFiles(dir), "No temp files should remain for " + badPaths[i]);
            }
        }

        // Content-Length oversize pre-rejection
        Path oversizeDir = tempDir.resolve("oversize-cl");
        Files.createDirectories(oversizeDir);
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.failureCooldownNanos = 0L;
            searcher.setCountryMaxDownloadBytes(64);
            searcher.setGeoIpFile(oversizeDir.resolve("geoip.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/valid-country");
            assertSame(GeoIPSearcher.NOT_READY, searcher.lookup("8.8.8.8"));
            assertEquals(0, countTempFiles(oversizeDir));
        }

        // Chunked (no Content-Length) oversize enforcement
        Path chunkedDir = tempDir.resolve("oversize-chunked");
        Files.createDirectories(chunkedDir);
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.failureCooldownNanos = 0L;
            searcher.setCountryMaxDownloadBytes(512);
            searcher.setGeoIpFile(chunkedDir.resolve("geoip.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/chunked-oversize");
            assertSame(GeoIPSearcher.NOT_READY, searcher.lookup("8.8.8.8"));
            assertEquals(0, countTempFiles(chunkedDir));
        }

        // Wrong SHA-256 checksum
        Path shaDir = tempDir.resolve("bad-sha");
        Files.createDirectories(shaDir);
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.failureCooldownNanos = 0L;
            searcher.setCountrySha256("0000000000000000000000000000000000000000000000000000000000000000");
            searcher.setGeoIpFile(shaDir.resolve("geoip.mmdb").toString());
            searcher.setGeoIpFileUrl(baseUrl + "/valid-country");
            assertSame(GeoIPSearcher.NOT_READY, searcher.lookup("8.8.8.8"));
            assertEquals(0, countTempFiles(shaDir));
        }
    }

    @Test
    public void testRefreshFailurePreservesOldSnapshotAndSuccessUpdatesOnlyTargetDb() throws Exception {
        byte[] countryV1 = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "V1", "旧国", "OldCountry")
                .buildBytes();
        byte[] countryV2 = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "V2", "新国", "NewCountry")
                .buildBytes();
        byte[] cityV1 = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("8.8.8.8", "US", "美国", "United States", "旧城", "OldCity")
                .buildBytes();

        AtomicReference<byte[]> countryPayload = new AtomicReference<>(countryV1);
        AtomicInteger countryStatus = new AtomicInteger(200);
        server.createContext("/Country.mmdb", ex -> {
            int status = countryStatus.get();
            if (status != 200) {
                ex.sendResponseHeaders(status, -1);
                ex.close();
                return;
            }
            sendBytes(ex, 200, countryPayload.get());
        });
        server.createContext("/City.mmdb", ex -> sendBytes(ex, 200, cityV1));

        Path countryPath = tempDir.resolve("geoip.mmdb");
        Path cityPath = tempDir.resolve("geoip-city.mmdb");

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryPath.toString());
            searcher.setGeoIpFileUrl(baseUrl + "/Country.mmdb?rtoken=secret");
            searcher.setCityGeoIpFile(cityPath.toString());
            searcher.setCityGeoIpFileUrl(baseUrl + "/City.mmdb?rtoken=secret");

            assertEquals("V1", searcher.lookupCountry("8.8.8.8").getCountryCode());
            assertEquals("旧城", searcher.lookupCity("8.8.8.8").getCity());
            int cityPublishesBefore = searcher.cityDb.publishCount.get();

            // Refresh fails -> old Country snapshot and result preserved
            countryStatus.set(500);
            assertFalse(searcher.refreshCountry());
            assertEquals("V1", searcher.lookupCountry("8.8.8.8").getCountryCode());

            // Refresh succeeds with V2 + valid SHA-256 -> Country returns V2 immediately, City untouched
            countryStatus.set(200);
            countryPayload.set(countryV2);
            searcher.setCountrySha256(sha256Hex(countryV2));
            assertTrue(searcher.refreshCountry());
            assertEquals("V2", searcher.lookupCountry("8.8.8.8").getCountryCode());
            assertEquals("旧城", searcher.lookupCity("8.8.8.8").getCity());
            assertEquals(cityPublishesBefore, searcher.cityDb.publishCount.get());
        }
    }

    @Test
    public void testSamePathConflictRejectedAndUrlRedaction() {
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            Path shared = tempDir.resolve("shared.mmdb");
            searcher.setGeoIpFile(shared.toString());
            assertThrows(IllegalArgumentException.class, () -> searcher.setCityGeoIpFile(shared.toString()));
        }

        assertEquals("https://cloud.f-li.cn:6500/rx/Country.mmdb?<redacted>",
                GeoIPSearcher.redactUrl("https://cloud.f-li.cn:6500/rx/Country.mmdb?rtoken=691c887e"));
        assertEquals("http://<redacted>@proxy.local:8080/City.mmdb?<redacted>",
                GeoIPSearcher.redactUrl("http://user:pass@proxy.local:8080/City.mmdb?rtoken=abc"));
    }

    private static void sendBytes(com.sun.net.httpserver.HttpExchange ex, int status, byte[] data) throws IOException {
        ex.sendResponseHeaders(status, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
        ex.close();
    }

    private static long countTempFiles(Path dir) throws IOException {
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().contains(".tmp.")).count();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
