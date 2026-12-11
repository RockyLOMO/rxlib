package org.rx.net.support;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.File;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Manual benchmark suite for GeoIPSearcher dual-database performance verification.
 * Run with: -Dgeoip.bench=true -Dgeoip.country.file=... -Dgeoip.city.file=...
 */
@EnabledIfSystemProperty(named = "geoip.bench", matches = "true")
public class GeoIPSearcherBenchmarkTest {
    @Test
    public void runCountryAndDualBenchmarks() throws Exception {
        File countryFile = new File(System.getProperty("geoip.country.file", "E:\\rxdev\\webhost\\rx\\Country.mmdb"));
        File cityFile = new File(System.getProperty("geoip.city.file", "E:\\rxdev\\webhost\\rx\\City.mmdb"));
        assertTrue(countryFile.isFile(), "Country MMDB missing: " + countryFile);
        assertTrue(cityFile.isFile(), "City MMDB missing: " + cityFile);

        String[] hotIps = new String[256];
        String[] coldIps = new String[16384];
        Random rnd = new Random(20261211L);
        for (int i = 0; i < hotIps.length; i++) {
            hotIps[i] = (1 + rnd.nextInt(220)) + "." + rnd.nextInt(256) + "." + rnd.nextInt(256) + "." + (1 + rnd.nextInt(254));
        }
        for (int i = 0; i < coldIps.length; i++) {
            coldIps[i] = (1 + rnd.nextInt(220)) + "." + rnd.nextInt(256) + "." + rnd.nextInt(256) + "." + (1 + rnd.nextInt(254));
        }

        // 1. Country-only mode: verify zero City initialization
        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.getAbsolutePath());
            searcher.setGeoIpFileUrl(null);
            searcher.setCityGeoIpFile(cityFile.getAbsolutePath());
            searcher.setCityGeoIpFileUrl(null);

            for (int i = 0; i < 50_000; i++) {
                searcher.lookupCountry(hotIps[i & 255]);
            }
            for (int i = 0; i < 20_000; i++) {
                searcher.lookupCountry(coldIps[i & 16383]);
            }

            long t0 = System.nanoTime();
            int sink = 0;
            for (int i = 0; i < 1_000_000; i++) {
                if (searcher.lookupCountry(hotIps[i & 255]) != null) {
                    sink++;
                }
            }
            long hotNs = System.nanoTime() - t0;

            long[] lats = new long[100_000];
            long t1 = System.nanoTime();
            for (int i = 0; i < lats.length; i++) {
                long s = System.nanoTime();
                if (searcher.lookupCountry(coldIps[i & 16383]) != null) {
                    sink++;
                }
                lats[i] = System.nanoTime() - s;
            }
            long coldNs = System.nanoTime() - t1;
            Arrays.sort(lats);

            assertEquals(0, searcher.cityDb.initCount.get(), "Country-only must not initialize City");
            assertEquals(0, searcher.cityDb.downloadCount.get(), "Country-only must not download City");
            System.out.printf("COUNTRY_ONLY_HOT: ops/s=%.0f avg_ns=%.1f (sink=%d)%n",
                    1_000_000.0 * 1e9 / hotNs, hotNs / 1_000_000.0, sink);
            System.out.printf("COUNTRY_ONLY_COLD: ops/s=%.0f p50_ns=%d p95_ns=%d p99_ns=%d%n",
                    lats.length * 1e9 / coldNs, lats[lats.length / 2], lats[(int) (lats.length * 0.95)], lats[(int) (lats.length * 0.99)]);

            // 2. 4-thread concurrent dual-DB benchmark
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                long t2 = System.nanoTime();
                Future<?>[] futs = new Future<?>[4];
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    futs[t] = pool.submit(() -> {
                        for (int i = 0; i < 200_000; i++) {
                            if ((tid & 1) == 0) {
                                searcher.lookupCountry(hotIps[i & 255]);
                            } else {
                                searcher.lookupCity(hotIps[i & 255]);
                            }
                        }
                    });
                }
                for (Future<?> f : futs) {
                    f.get();
                }
                long dualNs = System.nanoTime() - t2;
                System.out.printf("DUAL_4T_HOT: ops/s=%.0f elapsed_ms=%.1f%n",
                        800_000.0 * 1e9 / dualNs, dualNs / 1e6);
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
