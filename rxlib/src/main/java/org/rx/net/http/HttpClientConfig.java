package org.rx.net.http;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import lombok.experimental.Accessors;
import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import org.rx.core.Constants;
import org.rx.core.RxConfig;

import java.net.Proxy;

@Getter
@Accessors(chain = true)
public final class HttpClientConfig {
    private int connectTimeoutMillis;
    private int readWriteTimeoutMillis;
    private int acquireTimeoutMillis;
    private int maxConnectionsPerHost;
    private int maxPendingAcquires;
    private int responseOffloadThreshold;
    private long maxResponseBytes;
    private int responseInitialBufferBytes;
    private int uploadChunkBytes;
    private int uploadFlushBytes;
    private int uploadFlushChunks;
    private int maxRedirects;
    @Setter
    private boolean followRedirects;
    @Setter
    private boolean enableLog;
    @Setter
    private boolean verifyHostname;
    @Setter
    private boolean ipv4Only;
    @Setter
    private Proxy proxy;
    private SslContext sslContext;
    private HttpClientCookieJar cookieJar;
    private HttpClientCache cache;

    public HttpClientConfig() {
        RxConfig.NetConfig conf = RxConfig.INSTANCE.getNet();
        connectTimeoutMillis = positive(conf.getConnectTimeoutMillis(), 30000);
        readWriteTimeoutMillis = positive(conf.getReadWriteTimeoutMillis(), connectTimeoutMillis);
        acquireTimeoutMillis = connectTimeoutMillis;
        maxConnectionsPerHost = Math.max(1, conf.getPoolMaxSize());
        maxPendingAcquires = Math.max(16, maxConnectionsPerHost << 2);
        responseOffloadThreshold = Constants.MAX_HEAP_BUF_SIZE;
        maxResponseBytes = 0L;
        responseInitialBufferBytes = 4096;
        uploadChunkBytes = 16 * 1024;
        uploadFlushBytes = 128 * 1024;
        uploadFlushChunks = 8;
        maxRedirects = 10;
        followRedirects = true;
        enableLog = conf.isEnableLog();
        cookieJar = HttpClientCookieJar.DEFAULT;
        sslContext = defaultSslContext();
        cache = null;
    }

    public HttpClientConfig(HttpClientConfig source) {
        HttpClientConfig src = source != null ? source : new HttpClientConfig();
        connectTimeoutMillis = src.connectTimeoutMillis;
        readWriteTimeoutMillis = src.readWriteTimeoutMillis;
        acquireTimeoutMillis = src.acquireTimeoutMillis;
        maxConnectionsPerHost = src.maxConnectionsPerHost;
        maxPendingAcquires = src.maxPendingAcquires;
        responseOffloadThreshold = src.responseOffloadThreshold;
        maxResponseBytes = src.maxResponseBytes;
        responseInitialBufferBytes = src.responseInitialBufferBytes;
        uploadChunkBytes = src.uploadChunkBytes;
        uploadFlushBytes = src.uploadFlushBytes;
        uploadFlushChunks = src.uploadFlushChunks;
        maxRedirects = src.maxRedirects;
        followRedirects = src.followRedirects;
        enableLog = src.enableLog;
        verifyHostname = src.verifyHostname;
        ipv4Only = src.ipv4Only;
        proxy = src.proxy;
        sslContext = src.sslContext;
        cookieJar = src.cookieJar;
        cache = src.cache != null ? new HttpClientCache(src.cache) : null;
    }

    public HttpClientConfig setTimeoutMillis(int timeoutMillis) {
        return setTimeoutMillis(timeoutMillis, timeoutMillis);
    }

    public HttpClientConfig setConnectTimeoutMillis(int connectTimeoutMillis) {
        return setTimeoutMillis(connectTimeoutMillis, 0);
    }

    public HttpClientConfig setReadWriteTimeoutMillis(int readWriteTimeoutMillis) {
        return setTimeoutMillis(0, readWriteTimeoutMillis);
    }

    private HttpClientConfig setTimeoutMillis(int connectTimeoutMillis, int readWriteTimeoutMillis) {
        this.connectTimeoutMillis = positive(connectTimeoutMillis, this.connectTimeoutMillis);
        this.readWriteTimeoutMillis = positive(readWriteTimeoutMillis, this.readWriteTimeoutMillis);
        this.acquireTimeoutMillis = this.connectTimeoutMillis;
        return this;
    }

    public HttpClientConfig setAcquireTimeoutMillis(int acquireTimeoutMillis) {
        this.acquireTimeoutMillis = positive(acquireTimeoutMillis, this.acquireTimeoutMillis);
        return this;
    }

    public HttpClientConfig setMaxConnectionsPerHost(int maxConnectionsPerHost) {
        this.maxConnectionsPerHost = Math.max(1, maxConnectionsPerHost);
        this.maxPendingAcquires = Math.max(16, this.maxConnectionsPerHost << 2);
        return this;
    }

    public HttpClientConfig setMaxPendingAcquires(int maxPendingAcquires) {
        this.maxPendingAcquires = Math.max(1, maxPendingAcquires);
        return this;
    }

    public HttpClientConfig setPendingAcquireMaxCount(int pendingAcquireMaxCount) {
        return setMaxPendingAcquires(pendingAcquireMaxCount);
    }

    public int getPendingAcquireMaxCount() {
        return maxPendingAcquires;
    }

    public HttpClientConfig setPool(int maxConnectionsPerHost, int pendingAcquireMaxCount, int acquireTimeoutMillis) {
        return setMaxConnectionsPerHost(maxConnectionsPerHost)
                .setMaxPendingAcquires(pendingAcquireMaxCount)
                .setAcquireTimeoutMillis(acquireTimeoutMillis);
    }

    public HttpClientConfig setResponseOffloadThreshold(int responseOffloadThreshold) {
        this.responseOffloadThreshold = Math.max(0, responseOffloadThreshold);
        return this;
    }

    public HttpClientConfig setMaxResponseBytes(long maxResponseBytes) {
        this.maxResponseBytes = Math.max(0L, maxResponseBytes);
        return this;
    }

    public HttpClientConfig setUploadFlushBytes(int uploadFlushBytes) {
        this.uploadFlushBytes = Math.max(1, uploadFlushBytes);
        return this;
    }

    public HttpClientConfig setResponseInitialBufferBytes(int responseInitialBufferBytes) {
        this.responseInitialBufferBytes = Math.max(1, Math.min(responseInitialBufferBytes, Constants.MAX_HEAP_BUF_SIZE));
        return this;
    }

    public HttpClientConfig setUploadChunkBytes(int uploadChunkBytes) {
        this.uploadChunkBytes = Math.max(1, Math.min(uploadChunkBytes, Constants.MAX_HEAP_BUF_SIZE));
        return this;
    }

    public HttpClientConfig setUploadFlushChunks(int uploadFlushChunks) {
        this.uploadFlushChunks = Math.max(1, uploadFlushChunks);
        return this;
    }

    public HttpClientConfig setMaxRedirects(int maxRedirects) {
        this.maxRedirects = Math.max(0, maxRedirects);
        return this;
    }

    public HttpClientConfig setSslContext(SslContext sslContext) {
        this.sslContext = sslContext != null ? sslContext : defaultSslContext();
        return this;
    }

    public HttpClientConfig setCookieJar(HttpClientCookieJar cookieJar) {
        this.cookieJar = cookieJar;
        return this;
    }

    public HttpClientConfig setCache(HttpClientCache cache) {
        this.cache = cache;
        return this;
    }

    @SneakyThrows
    private static SslContext defaultSslContext() {
        return SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .build();
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
