package org.rx.net.support;

import com.maxmind.geoip2.DatabaseReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

public class GeoIPSearcherDualDatabaseTest {
    Path tempDir;

    @BeforeEach
    public void initTempDir() throws Exception {
        tempDir = Files.createTempDirectory("geoip-dual-test-");
    }

    @AfterEach
    public void cleanupTempDir() {
        MmdbTestFixtureWriter.deleteTreeBestEffort(tempDir);
    }

    @Test
    public void testCountryOnlyLookupDoesNotInitializeCity() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .addCountry("223.5.5.5", "CN", "中国", "China")
                .addCountry("2001:4860:4860::8888", "GOOGLE", null, null)
                .writeTo(tempDir.resolve("geoip.mmdb"));
        Path cityFile = tempDir.resolve("geoip-city.mmdb");

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl(null);
            searcher.setCityGeoIpFile(cityFile.toString());
            searcher.setCityGeoIpFileUrl("http://127.0.0.1:1/never-called");

            IpGeolocation cn = searcher.lookup("223.5.5.5");
            assertEquals("中国", cn.getCountry());
            assertEquals("CN", cn.getCountryCode());
            assertEquals("CN", cn.getCategory());
            assertNull(cn.getCity());

            IpGeolocation v6 = searcher.lookupCountry("2001:4860:4860::8888");
            assertEquals("GOOGLE", v6.getCountryCode());
            assertEquals("GOOGLE", v6.getCategory());
            assertNull(v6.getCity());

            assertEquals(1, searcher.countryDb.initCount.get());
            assertEquals(0, searcher.countryDb.downloadCount.get());
            assertEquals(0, searcher.cityDb.initCount.get());
            assertEquals(0, searcher.cityDb.downloadCount.get());
            assertNull(searcher.cityDb.snapshot);
        }
    }

    @Test
    public void testCityOnlyLookupDoesNotInitializeCountryAndSupportsEnFallback() throws Exception {
        Path countryFile = tempDir.resolve("geoip.mmdb");
        Path cityFile = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("223.5.5.5", "CN", "中国", "China", "杭州", "Hangzhou")
                .addCity("8.8.8.8", "US", null, "United States", null, "Mountain View")
                .addCity("2001:4860:4860::8888", "US", "美国", "United States", null, "Los Angeles")
                .writeTo(tempDir.resolve("geoip-city.mmdb"));

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl("http://127.0.0.1:1/never-called");
            searcher.setCityGeoIpFile(cityFile.toString());
            searcher.setCityGeoIpFileUrl(null);

            IpGeolocation cn = searcher.lookupCity("223.5.5.5");
            assertEquals("中国", cn.getCountry());
            assertEquals("CN", cn.getCountryCode());
            assertEquals("杭州", cn.getCity());
            assertEquals("CN", cn.getCategory());

            // Missing zh-CN falls back to en
            IpGeolocation us = searcher.lookupCity("8.8.8.8");
            assertEquals("United States", us.getCountry());
            assertEquals("US", us.getCountryCode());
            assertEquals("Mountain View", us.getCity());

            IpGeolocation v6 = searcher.lookupCity("2001:4860:4860::8888");
            assertEquals("美国", v6.getCountry());
            assertEquals("Los Angeles", v6.getCity());

            assertEquals(1, searcher.cityDb.initCount.get());
            assertEquals(0, searcher.cityDb.downloadCount.get());
            assertEquals(0, searcher.countryDb.initCount.get());
            assertEquals(0, searcher.countryDb.downloadCount.get());
            assertNull(searcher.countryDb.snapshot);
        }
    }

    @Test
    public void testCityMissingCityFieldOrMissingRecordDoesNotFallbackToCountry() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("1.1.1.1", "CLOUDFLARE", null, null)
                .addCountry("9.9.9.9", "US", "美国", "United States")
                .writeTo(tempDir.resolve("geoip.mmdb"));
        Path cityFile = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("1.1.1.1", "AU", "澳大利亚", "Australia", null, null)
                .writeTo(tempDir.resolve("geoip-city.mmdb"));

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl(null);
            searcher.setCityGeoIpFile(cityFile.toString());
            searcher.setCityGeoIpFileUrl(null);

            // City record with null city returns country + city=null
            IpGeolocation au = searcher.lookupCity("1.1.1.1");
            assertEquals("澳大利亚", au.getCountry());
            assertEquals("AU", au.getCountryCode());
            assertNull(au.getCity());

            // Missing in City returns UNKNOWN_IP even though present in Country
            assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookupCity("9.9.9.9"));
            assertEquals(0, searcher.countryDb.initCount.get());
        }
    }

    @Test
    public void testSameIpDifferentCountriesDoNotPolluteCaches() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("8.8.8.8", "GOOGLE", null, null)
                .writeTo(tempDir.resolve("geoip.mmdb"));
        Path cityFile = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("8.8.8.8", "US", "美国", "United States", "山景城", "Mountain View")
                .writeTo(tempDir.resolve("geoip-city.mmdb"));

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            searcher.setGeoIpFile(countryFile.toString());
            searcher.setGeoIpFileUrl(null);
            searcher.setCityGeoIpFile(cityFile.toString());
            searcher.setCityGeoIpFileUrl(null);

            IpGeolocation c1 = searcher.lookup("8.8.8.8");
            IpGeolocation city1 = searcher.lookupCity("8.8.8.8");
            IpGeolocation c2 = searcher.lookupCountry("8.8.8.8");
            IpGeolocation city2 = searcher.lookupCity("8.8.8.8");

            assertEquals("GOOGLE", c1.getCountryCode());
            assertNull(c1.getCity());
            assertEquals("US", city1.getCountryCode());
            assertEquals("山景城", city1.getCity());

            assertSame(c1, c2);
            assertSame(city1, city2);
        }
    }

    @Test
    public void testExplicitLocalSingleDatabaseContracts() throws Exception {
        Path countryFile = new MmdbTestFixtureWriter("GeoLite2-Country")
                .addCountry("223.5.5.5", "CN", "中国", "China")
                .writeTo(tempDir.resolve("explicit-country.mmdb"));
        Path cityFile = new MmdbTestFixtureWriter("GeoLite2-City")
                .addCity("223.5.5.5", "CN", "中国", "China", "杭州", "Hangzhou")
                .writeTo(tempDir.resolve("explicit-city.mmdb"));

        try (GeoIPSearcher countryOnly = new GeoIPSearcher(countryFile.toFile())) {
            IpGeolocation g = countryOnly.lookup("223.5.5.5");
            assertEquals("CN", g.getCountryCode());
            assertNull(g.getCity());
            assertEquals("CN", countryOnly.resolveIp("223.5.5.5").getCountryCode());
            assertEquals("CN", countryOnly.lookupCountry("223.5.5.5").getCountryCode());
            // Explicit Country instance lookupCity returns UNKNOWN_IP without downloading
            assertSame(GeoIPSearcher.UNKNOWN_IP, countryOnly.lookupCity("223.5.5.5"));
            countryOnly.waitLoad();
            countryOnly.waitLoadCity();
            assertFalse(countryOnly.refreshCountry());
            assertFalse(countryOnly.refreshCity());
        }

        try (GeoIPSearcher cityOnly = new GeoIPSearcher(cityFile.toFile())) {
            // Explicit City instance lookup/resolveIp preserves city
            IpGeolocation g = cityOnly.lookup("223.5.5.5");
            assertEquals("CN", g.getCountryCode());
            assertEquals("杭州", g.getCity());
            assertEquals("杭州", cityOnly.resolveIp("223.5.5.5").getCity());
            assertEquals("杭州", cityOnly.lookupCity("223.5.5.5").getCity());

            // Explicit City instance lookupCountry returns country with city=null without polluting cache
            IpGeolocation countryView = cityOnly.lookupCountry("223.5.5.5");
            assertNotNull(countryView);
            assertEquals("CN", countryView.getCountryCode());
            assertNull(countryView.getCity());
            assertEquals("杭州", cityOnly.lookup("223.5.5.5").getCity());
        }

        try (GeoIPSearcher nullReader = new GeoIPSearcher((DatabaseReader) null)) {
            assertSame(GeoIPSearcher.UNKNOWN_IP, nullReader.lookup("8.8.8.8"));
            assertSame(GeoIPSearcher.UNKNOWN_IP, nullReader.lookupCountry("8.8.8.8"));
            assertSame(GeoIPSearcher.UNKNOWN_IP, nullReader.lookupCity("8.8.8.8"));
        }
    }

    @Test
    public void testCacheConfigDefaultsKeepCitySmallerThanCountry() {
        org.rx.core.RxConfig.GeoIpConfig cfg = org.rx.core.RxConfig.INSTANCE.getNet().getGeoIp();
        assertEquals(4096, cfg.getCountryCacheMaximumSize());
        assertEquals(256, cfg.getCityCacheMaximumSize());
        assertEquals(4096, cfg.getCountryChmCacheSize());
        assertEquals(256, cfg.getCityChmCacheSize());

        try (GeoIPSearcher searcher = new GeoIPSearcher(true)) {
            assertEquals(cfg.getCountryCacheMaximumSize(), searcher.countryDb.cacheMaxSize);
            assertEquals(cfg.getCityCacheMaximumSize(), searcher.cityDb.cacheMaxSize);
            assertEquals(cfg.getCountryChmCacheSize(), searcher.countryDb.chmCacheSize);
            assertEquals(cfg.getCityChmCacheSize(), searcher.cityDb.chmCacheSize);
        }
    }
}
