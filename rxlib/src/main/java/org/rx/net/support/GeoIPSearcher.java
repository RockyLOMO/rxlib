package org.rx.net.support;

import com.github.benmanes.caffeine.cache.Cache;
import com.maxmind.db.CHMCache;
import com.maxmind.db.Reader;
import com.maxmind.geoip2.DatabaseReader;
import com.maxmind.geoip2.exception.GeoIp2Exception;
import com.maxmind.geoip2.model.CityResponse;
import com.maxmind.geoip2.model.CountryResponse;
import com.maxmind.geoip2.record.City;
import com.maxmind.geoip2.record.Country;
import io.netty.util.NetUtil;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Constants;
import org.rx.core.RxConfig;
import org.rx.core.Tasks;
import org.rx.core.cache.MemoryCache;
import org.rx.net.Sockets;
import org.rx.net.http.AuthenticProxy;
import org.rx.net.http.HttpClient;
import org.rx.net.http.HttpClientConfig;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.rx.core.Extends.tryClose;

@Slf4j
public class GeoIPSearcher implements Closeable {
    public static final GeoIPSearcher INSTANCE = new GeoIPSearcher(true);
    static final IpGeolocation PRIVATE_IP = new IpGeolocation(null, null, null, "private");
    static final IpGeolocation UNKNOWN_IP = new IpGeolocation(null, null, null, "unknown");
    static final IpGeolocation NOT_READY = new IpGeolocation(null, null, null, "notReady");

    static final long DEFAULT_COUNTRY_MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024;
    static final long DEFAULT_CITY_MAX_DOWNLOAD_BYTES = 128L * 1024 * 1024;
    static final long DEFAULT_FAILURE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long ERROR_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_RETAINED_VERSION_FILES = 6;
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final byte[] MMDB_METADATA_MARKER = new byte[]{
            (byte) 0xab, (byte) 0xcd, (byte) 0xef,
            'M', 'a', 'x', 'M', 'i', 'n', 'd', '.', 'c', 'o', 'm'
    };
    private static final InetAddress PROBE_IP_1 = toAddress(NetUtil.createByteArrayFromIpAddressString("1.1.1.1"));
    private static final InetAddress PROBE_IP_2 = toAddress(NetUtil.createByteArrayFromIpAddressString("8.8.8.8"));
    private static final AtomicLong TEMP_SEQ = new AtomicLong();

    enum DbKind {
        COUNTRY,
        CITY
    }

    static final class DbSnapshot {
        private static final int RETIRED_BIT = 1 << 30;

        final DatabaseReader reader;
        final DbKind actualKind;
        final Cache<String, IpGeolocation> lookupCache;
        final long generation;
        final File sourceFile;
        private final AtomicInteger state = new AtomicInteger(0);

        DbSnapshot(DatabaseReader reader, DbKind actualKind, Cache<String, IpGeolocation> lookupCache,
                   long generation, File sourceFile) {
            this.reader = reader;
            this.actualKind = actualKind;
            this.lookupCache = lookupCache;
            this.generation = generation;
            this.sourceFile = sourceFile;
        }

        boolean isRetired() {
            return (state.get() & RETIRED_BIT) != 0;
        }

        boolean tryAcquire() {
            while (true) {
                int s = state.get();
                if ((s & RETIRED_BIT) != 0) {
                    return false;
                }
                if (state.compareAndSet(s, s + 1)) {
                    return true;
                }
            }
        }

        void release() {
            int after = state.decrementAndGet();
            if (after == RETIRED_BIT) {
                tryClose(reader);
            }
        }

        void retire() {
            lookupCache.invalidateAll();
            while (true) {
                int s = state.get();
                if ((s & RETIRED_BIT) != 0) {
                    return;
                }
                int next = s | RETIRED_BIT;
                if (state.compareAndSet(s, next)) {
                    if (s == 0) {
                        tryClose(reader);
                    }
                    return;
                }
            }
        }
    }

    final class GeoDatabase {
        final DbKind expectedKind;
        final Object loadLock = new Object();
        final Object configLock = new Object();

        volatile int cacheMaxSize;
        volatile long cacheExpireMinutes;
        volatile int chmCacheSize;
        volatile String filePath;
        volatile String fileUrl;
        volatile long maxDownloadBytes;
        volatile String expectedSha256;
        volatile long generation;
        volatile DbSnapshot snapshot;
        volatile CompletableFuture<DbSnapshot> inFlightLoad;
        volatile long nextRetryAtNanos;
        volatile long lastErrorLogNanos;

        // Package-private counters for observability and deterministic tests
        final AtomicInteger downloadCount = new AtomicInteger();
        final AtomicInteger publishCount = new AtomicInteger();
        final AtomicInteger initCount = new AtomicInteger();
        final AtomicInteger lookupCount = new AtomicInteger();

        GeoDatabase(DbKind expectedKind, String defaultFile, String defaultUrl,
                    int cacheMaxSize, long cacheExpireMinutes, int chmCacheSize, long defaultMaxDownloadBytes) {
            this.expectedKind = expectedKind;
            this.filePath = defaultFile;
            this.fileUrl = defaultUrl;
            this.cacheMaxSize = Math.max(0, cacheMaxSize);
            this.cacheExpireMinutes = Math.max(1L, cacheExpireMinutes);
            this.chmCacheSize = Math.max(16, chmCacheSize);
            this.maxDownloadBytes = defaultMaxDownloadBytes;
        }

        void updateFile(String newFile) {
            synchronized (configLock) {
                this.filePath = newFile;
                this.generation++;
                this.nextRetryAtNanos = 0L;
                retireSnapshot();
            }
        }

        void updateUrl(String newUrl) {
            synchronized (configLock) {
                this.fileUrl = newUrl;
                this.generation++;
                this.nextRetryAtNanos = 0L;
                retireSnapshot();
            }
        }

        void close() {
            synchronized (configLock) {
                this.generation++;
                this.nextRetryAtNanos = 0L;
                retireSnapshot();
            }
        }

        private void retireSnapshot() {
            DbSnapshot old = this.snapshot;
            this.snapshot = null;
            if (old != null) {
                old.retire();
            }
        }

        DbSnapshot ensureLoaded(boolean forceRefresh) {
            DbSnapshot current = this.snapshot;
            if (!forceRefresh && current != null && !current.isRetired()) {
                return current;
            }
            if (Sockets.isEventLoopThread()) {
                triggerAsyncLoad(forceRefresh);
                return null;
            }
            if (!forceRefresh && System.nanoTime() < nextRetryAtNanos) {
                return null;
            }
            return loadSingleFlight(forceRefresh);
        }

        void triggerAsyncLoad(boolean forceRefresh) {
            if (!forceRefresh && System.nanoTime() < nextRetryAtNanos) {
                return;
            }
            final CompletableFuture<DbSnapshot> future;
            final long expectedGen;
            synchronized (loadLock) {
                if (!forceRefresh && snapshot != null && !snapshot.isRetired()) {
                    return;
                }
                if (inFlightLoad != null && !inFlightLoad.isDone()) {
                    return;
                }
                if (!forceRefresh && System.nanoTime() < nextRetryAtNanos) {
                    return;
                }
                expectedGen = this.generation;
                future = new CompletableFuture<>();
                inFlightLoad = future;
            }
            try {
                Executor exec = asyncExecutor;
                Runnable task = () -> executeLoad(forceRefresh, expectedGen, future);
                if (exec != null) {
                    exec.execute(task);
                } else {
                    Tasks.run(task::run);
                }
            } catch (RejectedExecutionException e) {
                synchronized (loadLock) {
                    if (inFlightLoad == future) {
                        inFlightLoad = null;
                    }
                }
                future.complete(null);
                logRateLimitedWarn("geo {} async load rejected", expectedKind, e);
            }
        }

        private DbSnapshot loadSingleFlight(boolean forceRefresh) {
            final CompletableFuture<DbSnapshot> future;
            final boolean leader;
            final long expectedGen;
            synchronized (loadLock) {
                if (!forceRefresh && snapshot != null && !snapshot.isRetired()) {
                    return snapshot;
                }
                if (inFlightLoad != null && !inFlightLoad.isDone()) {
                    future = inFlightLoad;
                    leader = false;
                    expectedGen = 0L;
                } else {
                    if (!forceRefresh && System.nanoTime() < nextRetryAtNanos) {
                        return null;
                    }
                    expectedGen = this.generation;
                    future = new CompletableFuture<>();
                    inFlightLoad = future;
                    leader = true;
                }
            }
            if (leader) {
                return executeLoad(forceRefresh, expectedGen, future);
            }
            try {
                int waitMs = Math.max(1000, timeoutMillis);
                return future.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | TimeoutException e) {
                logRateLimitedWarn("geo {} wait for in-flight load failed", expectedKind, e);
                return null;
            }
        }

        private DbSnapshot executeLoad(boolean forceRefresh, long expectedGen, CompletableFuture<DbSnapshot> future) {
            DbSnapshot result = null;
            try {
                result = doLoad(forceRefresh, expectedGen);
                return result;
            } catch (Exception e) {
                if (!forceRefresh) {
                    nextRetryAtNanos = System.nanoTime() + failureCooldownNanos;
                }
                logRateLimitedError("geo {} load failed: {}", expectedKind, e.getMessage(), e);
                return null;
            } finally {
                synchronized (loadLock) {
                    if (inFlightLoad == future) {
                        inFlightLoad = null;
                    }
                }
                future.complete(result);
            }
        }

        private DbSnapshot doLoad(boolean forceRefresh, long expectedGen) throws IOException {
            String pathStr;
            String urlStr;
            long maxBytes;
            String sha256;
            synchronized (configLock) {
                if (this.generation != expectedGen) {
                    return null;
                }
                pathStr = trimAscii(this.filePath);
                urlStr = trimAscii(this.fileUrl);
                maxBytes = this.maxDownloadBytes;
                sha256 = trimAscii(this.expectedSha256);
            }
            if (pathStr == null || pathStr.isEmpty()) {
                throw new IOException("geo " + expectedKind + " file path is empty");
            }
            ensureNoPathConflict(expectedKind, pathStr);

            File baseFile = new File(pathStr);
            if (!forceRefresh) {
                File existing = resolveActiveLocalFile(baseFile);
                if (existing != null && existing.isFile() && existing.length() > 0) {
                    try {
                        return openAndPublish(existing, expectedGen);
                    } catch (IOException e) {
                        if (urlStr == null || urlStr.isEmpty()) {
                            throw new IOException("local geo " + expectedKind + " file invalid and no URL configured: "
                                    + existing.getAbsolutePath(), e);
                        }
                        log.warn("local geo {} file invalid ({}), falling back to download", expectedKind, e.getMessage());
                    }
                }
            }

            if (urlStr == null || urlStr.isEmpty()) {
                throw new IOException("geo " + expectedKind + " file not found and URL is empty: " + baseFile.getAbsolutePath());
            }

            File publishedFile = downloadAndPrepare(baseFile, urlStr, maxBytes, sha256, expectedGen);
            if (publishedFile == null) {
                return null;
            }
            return openAndPublish(publishedFile, expectedGen);
        }

        private File downloadAndPrepare(File baseFile, String url, long maxBytes,
                                        String expectedDigest, long expectedGen) throws IOException {
            File parent = baseFile.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("failed to create directory " + parent.getAbsolutePath());
            }

            // Check bounded versioned file budget on Windows before creating another versioned file
            cleanupOldVersionFiles(baseFile, snapshot == null ? null : snapshot.sourceFile);
            List<File> existingVersions = listVersionFiles(baseFile);
            if (existingVersions.size() >= MAX_RETAINED_VERSION_FILES) {
                throw new IOException("too many locked versioned files for " + baseFile.getName()
                        + " (" + existingVersions.size() + "), refusing to accumulate more");
            }

            long seq = TEMP_SEQ.incrementAndGet();
            File tmpFile = new File(parent, "." + baseFile.getName() + ".tmp." + seq);
            File candidateFile = new File(parent, baseFile.getName() + ".v" + System.currentTimeMillis() + "-" + seq + ".mmdb");

            downloadCount.incrementAndGet();
            log.info("geo {} download {} -> {} begin", expectedKind, redactUrl(url), baseFile.getAbsolutePath());
            String actualSha256;
            try {
                actualSha256 = streamDownload(url, tmpFile, maxBytes);
            } catch (Exception e) {
                deleteQuietly(tmpFile);
                if (e instanceof IOException) {
                    throw (IOException) e;
                }
                throw new IOException("geo " + expectedKind + " download error: " + e.getMessage(), e);
            }

            try {
                if (expectedDigest != null && !expectedDigest.isEmpty()
                        && !expectedDigest.equalsIgnoreCase(actualSha256)) {
                    throw new IOException("geo " + expectedKind + " SHA-256 mismatch: expected="
                            + expectedDigest + " actual=" + actualSha256);
                }

                // Fast non-MMAP marker check so HTML/truncated/corrupt responses never hold MMAP handles
                verifyMmdbMarker(tmpFile);

                // Move tmp -> candidate before opening MMAP validation reader
                moveFileReplacing(tmpFile, candidateFile);

                // Validate candidate with a separate temporary Reader, then close it
                validateCandidate(candidateFile, expectedKind);

                if (this.generation != expectedGen) {
                    deleteBestEffort(candidateFile);
                    return null;
                }

                // Prefer atomic in-place replacement of baseFile; fall back to versioned file + .active pointer (Windows MMAP)
                File activeTarget = publishCandidateFile(baseFile, candidateFile);
                log.info("geo {} download -> {} end (sha256={})", expectedKind, activeTarget.getAbsolutePath(),
                        actualSha256.substring(0, Math.min(16, actualSha256.length())));
                return activeTarget;
            } catch (IOException e) {
                deleteQuietly(tmpFile);
                deleteBestEffort(candidateFile);
                throw e;
            }
        }

        private DbSnapshot openAndPublish(File file, long expectedGen) throws IOException {
            DatabaseReader nextReader = buildReader(file, chmCacheSize);
            try {
                DbKind detected = detectDbKind(nextReader);
                if (detected != expectedKind) {
                    throw new IOException("geo " + expectedKind + " rejected incompatible database type "
                            + readDatabaseType(nextReader) + " (detected=" + detected + ")");
                }
                probeReader(nextReader, detected);

                Cache<String, IpGeolocation> nextCache = MemoryCache.<String, IpGeolocation>rootBuilder()
                        .maximumSize(cacheMaxSize)
                        .expireAfterWrite(cacheExpireMinutes, TimeUnit.MINUTES)
                        .build();
                DbSnapshot nextSnapshot = new DbSnapshot(nextReader, detected, nextCache, expectedGen, file);

                DbSnapshot previous;
                synchronized (configLock) {
                    if (this.generation != expectedGen) {
                        nextSnapshot.retire();
                        return null;
                    }
                    previous = this.snapshot;
                    this.snapshot = nextSnapshot;
                    this.nextRetryAtNanos = 0L;
                    initCount.incrementAndGet();
                    publishCount.incrementAndGet();
                }
                if (previous != null) {
                    previous.retire();
                }
                cleanupOldVersionFiles(new File(filePath), file);
                return nextSnapshot;
            } catch (IOException e) {
                tryClose(nextReader);
                throw e;
            } catch (RuntimeException e) {
                tryClose(nextReader);
                throw new IOException("failed to open geo " + expectedKind + " database: " + e.getMessage(), e);
            }
        }

        private void logRateLimitedError(String fmt, Object arg1, Object arg2, Throwable t) {
            long now = System.nanoTime();
            long prev = lastErrorLogNanos;
            if (prev == 0L || now - prev >= ERROR_LOG_INTERVAL_NANOS) {
                lastErrorLogNanos = now;
                log.error(fmt, arg1, arg2, t);
            }
        }

        private void logRateLimitedWarn(String fmt, Object arg1, Throwable t) {
            long now = System.nanoTime();
            long prev = lastErrorLogNanos;
            if (prev == 0L || now - prev >= ERROR_LOG_INTERVAL_NANOS) {
                lastErrorLogNanos = now;
                log.warn(fmt, arg1, t);
            }
        }
    }

    final boolean autoLoad;
    final GeoDatabase countryDb;
    final GeoDatabase cityDb;
    volatile DbSnapshot explicitSnapshot;

    volatile int timeoutMillis = 5 * 60 * 1000;
    volatile AuthenticProxy proxy;
    volatile long failureCooldownNanos = DEFAULT_FAILURE_COOLDOWN_NANOS;
    volatile Executor asyncExecutor;

    public GeoIPSearcher(File database) {
        this(buildReaderChecked(database), database);
    }

    GeoIPSearcher(DatabaseReader reader) {
        this(reader, null);
    }

    private GeoIPSearcher(DatabaseReader reader, File sourceFile) {
        this.autoLoad = false;
        this.countryDb = null;
        this.cityDb = null;
        if (reader != null) {
            DbKind kind;
            try {
                kind = detectDbKind(reader);
            } catch (IOException e) {
                tryClose(reader);
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            RxConfig.GeoIpConfig geoCfg = RxConfig.INSTANCE.getNet().getGeoIp();
            int maxSize = kind == DbKind.CITY ? geoCfg.getCityCacheMaximumSize() : geoCfg.getCountryCacheMaximumSize();
            long expireMin = kind == DbKind.CITY ? geoCfg.getCityCacheExpireMinutes() : geoCfg.getCountryCacheExpireMinutes();
            Cache<String, IpGeolocation> cache = MemoryCache.<String, IpGeolocation>rootBuilder()
                    .maximumSize(Math.max(0, maxSize))
                    .expireAfterWrite(Math.max(1L, expireMin), TimeUnit.MINUTES)
                    .build();
            this.explicitSnapshot = new DbSnapshot(reader, kind, cache, 0L, sourceFile);
        } else {
            this.explicitSnapshot = null;
        }
    }

    GeoIPSearcher(boolean autoLoad) {
        this.autoLoad = autoLoad;
        String rtoken = RxConfig.INSTANCE.getRtoken();
        String baseUrl = "https://" + Constants.rCloud() + ":6500/rx/";
        RxConfig.GeoIpConfig geoCfg = RxConfig.INSTANCE.getNet().getGeoIp();
        this.countryDb = new GeoDatabase(
                DbKind.COUNTRY,
                "geoip.mmdb",
                baseUrl + "Country.mmdb?rtoken=" + rtoken,
                geoCfg.getCountryCacheMaximumSize(),
                geoCfg.getCountryCacheExpireMinutes(),
                geoCfg.getCountryChmCacheSize(),
                DEFAULT_COUNTRY_MAX_DOWNLOAD_BYTES
        );
        this.cityDb = new GeoDatabase(
                DbKind.CITY,
                "geoip-city.mmdb",
                baseUrl + "City.mmdb?rtoken=" + rtoken,
                geoCfg.getCityCacheMaximumSize(),
                geoCfg.getCityCacheExpireMinutes(),
                geoCfg.getCityChmCacheSize(),
                DEFAULT_CITY_MAX_DOWNLOAD_BYTES
        );
        this.explicitSnapshot = null;
    }

    @SneakyThrows
    private static DatabaseReader buildReaderChecked(File database) {
        return buildReader(database, RxConfig.INSTANCE.getNet().getGeoIp().getCountryChmCacheSize());
    }

    private static DatabaseReader buildReader(File database, int chmCacheSize) throws IOException {
        return new DatabaseReader.Builder(database)
                .withCache(new CHMCache(Math.max(16, chmCacheSize)))
                .locales(Arrays.asList("zh-CN", "en"))
                .fileMode(Reader.FileMode.MEMORY_MAPPED)
                .build();
    }

    static DbKind detectDbKind(DatabaseReader reader) throws IOException {
        String dbType = readDatabaseType(reader);
        String lower = dbType == null ? "" : dbType.toLowerCase(Locale.ROOT);
        if (lower.contains("city") || lower.contains("enterprise")) {
            return DbKind.CITY;
        }
        if (lower.contains("country")) {
            return DbKind.COUNTRY;
        }
        throw new IOException("Unsupported GeoIP database type: " + dbType);
    }

    private static String readDatabaseType(DatabaseReader reader) {
        Object metadata = reader == null ? null : reader.getMetadata();
        if (metadata == null) {
            return null;
        }
        // Compatible with both maxmind-db 2.x (getDatabaseType) and 3.x/4.x (databaseType)
        Class<?> cls = metadata.getClass();
        try {
            return (String) cls.getMethod("getDatabaseType").invoke(metadata);
        } catch (NoSuchMethodException ignored) {
            try {
                return (String) cls.getMethod("databaseType").invoke(metadata);
            } catch (Exception e) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static void validateCandidate(File candidateFile, DbKind expectedKind) throws IOException {
        try (DatabaseReader validationReader = buildReader(candidateFile, 16)) {
            DbKind actualKind = detectDbKind(validationReader);
            if (actualKind != expectedKind) {
                throw new IOException("GeoIP database type mismatch: expected=" + expectedKind
                        + " actual=" + actualKind + " (" + readDatabaseType(validationReader) + ")");
            }
            probeReader(validationReader, actualKind);
        }
    }

    private static void probeReader(DatabaseReader reader, DbKind kind) throws IOException {
        try {
            if (kind == DbKind.CITY) {
                reader.tryCity(PROBE_IP_1);
                reader.tryCity(PROBE_IP_2);
            } else {
                reader.tryCountry(PROBE_IP_1);
                reader.tryCountry(PROBE_IP_2);
            }
        } catch (GeoIp2Exception e) {
            throw new IOException("GeoIP database probe failed: " + e.getMessage(), e);
        }
    }

    public void setTimeoutMillis(int timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    public void setProxy(AuthenticProxy proxy) {
        this.proxy = proxy;
    }

    public void setCountryMaxDownloadBytes(long maxBytes) {
        if (countryDb != null && maxBytes > 0) {
            countryDb.maxDownloadBytes = maxBytes;
        }
    }

    public void setCityMaxDownloadBytes(long maxBytes) {
        if (cityDb != null && maxBytes > 0) {
            cityDb.maxDownloadBytes = maxBytes;
        }
    }

    public void setCountrySha256(String sha256) {
        if (countryDb != null) {
            countryDb.expectedSha256 = sha256;
        }
    }

    public void setCitySha256(String sha256) {
        if (cityDb != null) {
            cityDb.expectedSha256 = sha256;
        }
    }

    public void setGeoIpFileUrl(String geoIpFileUrl) {
        if (countryDb != null) {
            countryDb.updateUrl(geoIpFileUrl);
        }
    }

    public void setGeoIpFile(String geoIpFile) {
        if (countryDb != null) {
            ensureNoPathConflictUnchecked(DbKind.COUNTRY, geoIpFile);
            countryDb.updateFile(geoIpFile);
        }
    }

    public void setCityGeoIpFileUrl(String cityGeoIpFileUrl) {
        if (cityDb != null) {
            cityDb.updateUrl(cityGeoIpFileUrl);
        }
    }

    public void setCityGeoIpFile(String cityGeoIpFile) {
        if (cityDb != null) {
            ensureNoPathConflictUnchecked(DbKind.CITY, cityGeoIpFile);
            cityDb.updateFile(cityGeoIpFile);
        }
    }

    @Override
    public void close() {
        if (countryDb != null) {
            countryDb.close();
        }
        if (cityDb != null) {
            cityDb.close();
        }
        DbSnapshot explicit = this.explicitSnapshot;
        this.explicitSnapshot = null;
        if (explicit != null) {
            explicit.retire();
        }
    }

    public void waitLoad() {
        if (!autoLoad) {
            return;
        }
        if (Sockets.isEventLoopThread()) {
            log.warn("waitLoad() called on EventLoop thread; offloading asynchronously instead of blocking");
            countryDb.triggerAsyncLoad(false);
            return;
        }
        countryDb.ensureLoaded(false);
    }

    public void waitLoadCity() {
        if (!autoLoad) {
            return;
        }
        if (Sockets.isEventLoopThread()) {
            log.warn("waitLoadCity() called on EventLoop thread; offloading asynchronously instead of blocking");
            cityDb.triggerAsyncLoad(false);
            return;
        }
        cityDb.ensureLoaded(false);
    }

    public boolean refreshCountry() {
        if (!autoLoad) {
            return false;
        }
        if (Sockets.isEventLoopThread()) {
            log.warn("refreshCountry() called on EventLoop thread; refusing to block EventLoop");
            countryDb.triggerAsyncLoad(true);
            return false;
        }
        return countryDb.ensureLoaded(true) != null;
    }

    public boolean refreshCity() {
        if (!autoLoad) {
            return false;
        }
        if (Sockets.isEventLoopThread()) {
            log.warn("refreshCity() called on EventLoop thread; refusing to block EventLoop");
            cityDb.triggerAsyncLoad(true);
            return false;
        }
        return cityDb.ensureLoaded(true) != null;
    }

    public IpGeolocation lookup(String host) {
        return lookupInternal(host, null);
    }

    public IpGeolocation resolveIp(String ip) {
        return lookup(ip);
    }

    public IpGeolocation lookupCountry(String ip) {
        return lookupInternal(ip, DbKind.COUNTRY);
    }

    public IpGeolocation lookupCity(String ip) {
        return lookupInternal(ip, DbKind.CITY);
    }

    private IpGeolocation lookupInternal(String host, DbKind explicitRequestKind) {
        String normalizedHost = trimAscii(host);
        if (normalizedHost == null || normalizedHost.isEmpty()) {
            return UNKNOWN_IP;
        }

        byte[] ipBytes = NetUtil.createByteArrayFromIpAddressString(normalizedHost);
        if (ipBytes == null) {
            return UNKNOWN_IP;
        }
        InetAddress ip = toAddress(ipBytes);
        if (Sockets.isPrivateIp(ip)) {
            return PRIVATE_IP;
        }
        if (ip.isAnyLocalAddress()) {
            return UNKNOWN_IP;
        }

        String cacheKey = NetUtil.bytesToIpAddress(ipBytes);
        if (!autoLoad) {
            return lookupExplicit(ip, cacheKey, explicitRequestKind);
        }

        DbKind targetKind = explicitRequestKind == DbKind.CITY ? DbKind.CITY : DbKind.COUNTRY;
        GeoDatabase db = targetKind == DbKind.CITY ? cityDb : countryDb;
        db.lookupCount.incrementAndGet();

        DbSnapshot snap = db.snapshot;
        if (snap == null || snap.isRetired()) {
            snap = db.ensureLoaded(false);
            if (snap == null) {
                return NOT_READY;
            }
        }
        return querySnapshot(ip, cacheKey, snap, db, false);
    }

    private IpGeolocation lookupExplicit(InetAddress ip, String cacheKey, DbKind requestedKind) {
        DbSnapshot snap = this.explicitSnapshot;
        if (snap == null || snap.isRetired()) {
            return UNKNOWN_IP;
        }
        if (requestedKind == DbKind.CITY && snap.actualKind != DbKind.CITY) {
            return UNKNOWN_IP;
        }
        boolean stripCity = requestedKind == DbKind.COUNTRY && snap.actualKind == DbKind.CITY;
        return querySnapshot(ip, cacheKey, snap, null, stripCity);
    }

    private IpGeolocation querySnapshot(InetAddress ip, String cacheKey, DbSnapshot snap,
                                        GeoDatabase db, boolean stripCity) {
        IpGeolocation cached = snap.lookupCache.getIfPresent(cacheKey);
        if (cached != null) {
            return stripCity ? stripCityField(cached) : cached;
        }

        DbSnapshot active = snap;
        if (!active.tryAcquire()) {
            if (db != null) {
                active = db.snapshot;
                if (active == null || !active.tryAcquire()) {
                    return NOT_READY;
                }
            } else {
                return UNKNOWN_IP;
            }
        }

        IpGeolocation result;
        boolean cacheable = true;
        try {
            if (active.actualKind == DbKind.CITY) {
                result = doLookupCity(ip, active.reader);
            } else {
                result = doLookupCountry(ip, active.reader);
            }
        } catch (IOException | GeoIp2Exception e) {
            cacheable = false;
            if (db != null) {
                db.logRateLimitedWarn("geo {} lookup error", active.actualKind, e);
            } else {
                log.warn("geo {} lookup error", active.actualKind, e);
            }
            result = UNKNOWN_IP;
        } finally {
            active.release();
        }

        if (cacheable && !active.isRetired()) {
            active.lookupCache.put(cacheKey, result);
        }
        return stripCity ? stripCityField(result) : result;
    }

    private static IpGeolocation stripCityField(IpGeolocation geo) {
        if (geo == null || geo == UNKNOWN_IP || geo == PRIVATE_IP || geo == NOT_READY || geo.getCity() == null) {
            return geo;
        }
        return new IpGeolocation(geo.getCountry(), geo.getCountryCode(), null, geo.getCategory());
    }

    private static IpGeolocation doLookupCity(InetAddress ip, DatabaseReader reader) throws IOException, GeoIp2Exception {
        Optional<CityResponse> cityResponse = reader.tryCity(ip);
        if (!cityResponse.isPresent()) {
            return UNKNOWN_IP;
        }
        CityResponse cp = cityResponse.get();
        Country country = cp.getCountry();
        City city = cp.getCity();
        String countryName = country == null ? null : country.getName();
        String countryCode = country == null ? null : country.getIsoCode();
        String cityName = city == null ? null : city.getName();
        return new IpGeolocation(countryName, countryCode, cityName, countryCode);
    }

    private static IpGeolocation doLookupCountry(InetAddress ip, DatabaseReader reader) throws IOException, GeoIp2Exception {
        Optional<CountryResponse> countryResponse = reader.tryCountry(ip);
        if (!countryResponse.isPresent()) {
            return UNKNOWN_IP;
        }
        CountryResponse cp = countryResponse.get();
        Country c = cp.getCountry();
        String countryName = c == null ? null : c.getName();
        String countryCode = c == null ? null : c.getIsoCode();
        return new IpGeolocation(countryName, countryCode, null, countryCode);
    }

    private String streamDownload(String url, File targetTmp, long maxBytes) throws IOException {
        HttpClientConfig config = new HttpClientConfig()
                .setTimeoutMillis(timeoutMillis)
                .setProxy(proxy)
                .setResponseOffloadThreshold(0)
                .setMaxResponseBytes(maxBytes);

        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }

        try (HttpClient client = new HttpClient(config);
             HttpClient.Response response = client.get(url)) {
            int code = response.code();
            if (code < 200 || code >= 300) {
                throw new IOException("unexpected HTTP status " + code + " from " + redactUrl(url));
            }
            long total = 0L;
            byte[] buf = new byte[STREAM_BUFFER_SIZE];
            try (InputStream in = response.bodyStream().getReader();
                 FileOutputStream out = new FileOutputStream(targetTmp)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (maxBytes > 0 && total > maxBytes) {
                        throw new IOException("download size exceeds limit " + maxBytes);
                    }
                    sha256.update(buf, 0, read);
                    out.write(buf, 0, read);
                }
                out.getFD().sync();
            }
            if (total <= 0L) {
                throw new IOException("downloaded empty file from " + redactUrl(url));
            }
            return toHex(sha256.digest());
        }
    }

    private static void verifyMmdbMarker(File file) throws IOException {
        long size = file.length();
        if (size < MMDB_METADATA_MARKER.length) {
            throw new IOException("file too small to be valid MMDB (" + size + " bytes)");
        }
        int tailLen = (int) Math.min(size, 128 * 1024L);
        byte[] tail = new byte[tailLen];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(size - tailLen);
            raf.readFully(tail);
        }
        if (lastIndexOf(tail, MMDB_METADATA_MARKER) < 0) {
            throw new IOException("invalid MMDB file: MaxMind metadata marker not found");
        }
    }

    private static int lastIndexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = haystack.length - needle.length; i >= 0; i--) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static File publishCandidateFile(File baseFile, File candidateFile) throws IOException {
        File prevFile = new File(baseFile.getAbsolutePath() + ".prev");
        File activePointer = activePointerFile(baseFile);

        // Preserve one previous valid copy for rollback if possible
        if (baseFile.isFile() && baseFile.length() > 0) {
            try {
                Files.copy(baseFile.toPath(), prevFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // Best effort backup; do not block publish
            }
        }

        // First try atomic/direct replacement of baseFile
        try {
            moveFileReplacing(candidateFile, baseFile);
            deleteQuietly(activePointer);
            return baseFile;
        } catch (IOException e) {
            // Windows MMAP may lock baseFile or candidateFile; fall back to versioned candidate + atomic .active pointer
            writeActivePointer(activePointer, candidateFile.getName());
            return candidateFile;
        }
    }

    private static File resolveActiveLocalFile(File baseFile) {
        File pointer = activePointerFile(baseFile);
        if (pointer.isFile()) {
            try {
                String name = trimAscii(new String(Files.readAllBytes(pointer.toPath()), StandardCharsets.UTF_8));
                if (name != null && !name.isEmpty() && !name.contains("/") && !name.contains("\\")) {
                    File pointed = new File(baseFile.getAbsoluteFile().getParentFile(), name);
                    if (pointed.isFile() && pointed.length() > 0) {
                        return pointed;
                    }
                }
            } catch (IOException ignored) {
                // Fall back to baseFile
            }
        }
        return baseFile;
    }

    private static File activePointerFile(File baseFile) {
        return new File(baseFile.getAbsolutePath() + ".active");
    }

    private static void writeActivePointer(File activePointer, String targetName) throws IOException {
        File parent = activePointer.getAbsoluteFile().getParentFile();
        File tmp = new File(parent, "." + activePointer.getName() + ".tmp." + TEMP_SEQ.incrementAndGet());
        try {
            Files.write(tmp.toPath(), targetName.getBytes(StandardCharsets.UTF_8));
            moveFileReplacing(tmp, activePointer);
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static List<File> listVersionFiles(File baseFile) {
        File parent = baseFile.getAbsoluteFile().getParentFile();
        if (parent == null || !parent.isDirectory()) {
            return Collections.emptyList();
        }
        final String prefix = baseFile.getName() + ".v";
        File[] matches = parent.listFiles((dir, name) -> name.startsWith(prefix) && name.endsWith(".mmdb"));
        if (matches == null || matches.length == 0) {
            return Collections.emptyList();
        }
        List<File> list = new ArrayList<>(Arrays.asList(matches));
        Collections.sort(list, Comparator.comparingLong(File::lastModified));
        return list;
    }

    private static void cleanupOldVersionFiles(File baseFile, File currentActive) {
        List<File> versions = listVersionFiles(baseFile);
        if (versions.isEmpty()) {
            return;
        }
        String activeName = currentActive == null ? null : currentActive.getName();
        // Retain active + at most 1 newest previous version for rollback
        List<File> deletable = new ArrayList<>();
        for (File f : versions) {
            if (activeName != null && activeName.equals(f.getName())) {
                continue;
            }
            deletable.add(f);
        }
        int keepPrevious = 1;
        for (int i = 0; i < deletable.size() - keepPrevious; i++) {
            deleteQuietly(deletable.get(i));
        }
    }

    private static void moveFileReplacing(File src, File dst) throws IOException {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }

    private static void deleteBestEffort(File file) {
        if (file != null && file.exists() && !file.delete()) {
            file.deleteOnExit();
        }
    }

    private void ensureNoPathConflictUnchecked(DbKind targetKind, String candidatePath) {
        try {
            ensureNoPathConflict(targetKind, candidatePath);
        } catch (IOException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private void ensureNoPathConflict(DbKind targetKind, String candidatePath) throws IOException {
        if (!autoLoad || candidatePath == null || trimAscii(candidatePath).isEmpty()) {
            return;
        }
        String otherPath = targetKind == DbKind.COUNTRY ? cityDb.filePath : countryDb.filePath;
        if (otherPath == null || trimAscii(otherPath).isEmpty()) {
            return;
        }
        Path p1 = normalizePath(candidatePath);
        Path p2 = normalizePath(otherPath);
        if (p1.equals(p2)) {
            throw new IOException("Country and City GeoIP databases cannot share the same local path: " + p1);
        }
    }

    private static Path normalizePath(String pathStr) {
        Path p = new File(trimAscii(pathStr)).toPath().toAbsolutePath().normalize();
        try {
            if (Files.exists(p)) {
                return p.toRealPath();
            }
            Path parent = p.getParent();
            if (parent != null && Files.exists(parent)) {
                return parent.toRealPath().resolve(p.getFileName()).normalize();
            }
        } catch (IOException ignored) {
            // Fall back to normalized absolute path
        }
        return p;
    }

    static String redactUrl(String url) {
        if (url == null) {
            return "";
        }
        String sanitized = url;
        int q = sanitized.indexOf('?');
        if (q >= 0) {
            sanitized = sanitized.substring(0, q) + "?<redacted>";
        }
        int schemeEnd = sanitized.indexOf("://");
        if (schemeEnd >= 0) {
            int at = sanitized.indexOf('@', schemeEnd + 3);
            int slash = sanitized.indexOf('/', schemeEnd + 3);
            if (at >= 0 && (slash < 0 || at < slash)) {
                sanitized = sanitized.substring(0, schemeEnd + 3) + "<redacted>@" + sanitized.substring(at + 1);
            }
        }
        return sanitized;
    }

    private static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    @SneakyThrows
    private static InetAddress toAddress(byte[] ipBytes) {
        return InetAddress.getByAddress(ipBytes);
    }

    static String trimAscii(String value) {
        if (value == null) {
            return null;
        }
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        return start == 0 && end == value.length() ? value : value.substring(start, end);
    }
}
