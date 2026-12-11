package org.rx.net.support;

import com.maxmind.geoip2.DatabaseReader;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

public class GeoIPSearcherTest {
    @Test
    public void testLookupRejectsHostnameWithoutDnsFallback() {
        GeoIPSearcher searcher = new GeoIPSearcher((DatabaseReader) null);

        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup(null));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup(""));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("   "));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("example.com"));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup(" example.com "));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("999.999.999.999"));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookupCountry("example.com"));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookupCity("example.com"));
    }

    @Test
    public void testLookupRecognizesPrivateIpWithoutDatabase() {
        GeoIPSearcher searcher = new GeoIPSearcher((DatabaseReader) null);

        assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("192.168.31.2"));
        assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("127.0.0.1"));
        assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("10.0.0.1"));
        assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("::1"));
        assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("fe80::1"));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("0.0.0.0"));
        assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("::"));
    }

    @Test
    public void testShortCircuitDoesNotTriggerAutoLoadOrDownload() {
        GeoIPSearcher searcher = new GeoIPSearcher(true);
        try {
            searcher.setGeoIpFileUrl("http://127.0.0.1:1/should-not-download-country");
            searcher.setCityGeoIpFileUrl("http://127.0.0.1:1/should-not-download-city");

            assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup(null));
            assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("example.com"));
            assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("192.168.31.2"));
            assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookup("::1"));
            assertSame(GeoIPSearcher.UNKNOWN_IP, searcher.lookup("0.0.0.0"));
            assertSame(GeoIPSearcher.PRIVATE_IP, searcher.lookupCity("127.0.0.1"));

            assertEquals(0, searcher.countryDb.downloadCount.get());
            assertEquals(0, searcher.countryDb.initCount.get());
            assertEquals(0, searcher.cityDb.downloadCount.get());
            assertEquals(0, searcher.cityDb.initCount.get());
        } finally {
            searcher.close();
        }
    }

    @Test
    public void testIpGeolocationCarriesCityField() {
        IpGeolocation geolocation = new IpGeolocation("China", "CN", "Shanghai", "CN");

        assertEquals("Shanghai", geolocation.getCity());
    }
}
