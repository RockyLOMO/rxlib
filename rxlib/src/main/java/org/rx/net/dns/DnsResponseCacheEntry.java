package org.rx.net.dns;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.dns.*;
import io.netty.util.ReferenceCounted;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.RxConfig;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
final class DnsResponseCacheEntry implements Serializable {
    private static final long serialVersionUID = -6384440696278742988L;
    static final int NEGATIVE_TTL_SOA_PARSE_FAILED = -1;
    static final int OPT_TYPE = DnsRecordType.OPT.intValue(); // 41 (EDNS0 pseudo-RR; ttl field carries flags/ext-rcode, NOT TTL!)

    static final class RecordEntry implements Serializable {
        private static final long serialVersionUID = -1476093579681822406L;

        final String name;
        final int type;
        final int dnsClass;
        final long ttl;
        final byte[] content;

        RecordEntry(String name, int type, int dnsClass, long ttl, byte[] content) {
            this.name = name;
            this.type = type;
            this.dnsClass = dnsClass;
            this.ttl = ttl;
            this.content = content;
        }

        int sizeInBytes() {
            return 64 + (name == null ? 0 : (name.length() << 1)) + (content == null ? 0 : content.length);
        }
    }

    final long createdMillis;
    final int freshTtlSeconds;
    final int opCode;
    final int responseCode;
    final boolean authoritativeAnswer;
    final boolean truncated;
    final boolean recursionAvailable;
    final boolean recursionDesired;
    final int z;
    final List<RecordEntry> answers;
    final List<RecordEntry> authorities;
    final List<RecordEntry> additionals;

    // Transient hot-L1 & background-refresh metadata (D3/D4: never affects wire format or H2 serialization!)
    transient volatile long lastAccessMillis;
    transient AtomicInteger accessCount;
    transient volatile long nextRefreshAttemptMillis;
    transient volatile String queryDomain;
    transient volatile int queryType;
    transient volatile int queryClass;
    transient volatile Object refreshContext;

    DnsResponseCacheEntry(long createdMillis, int freshTtlSeconds, DnsResponse response,
                          List<RecordEntry> answers, List<RecordEntry> authorities,
                          List<RecordEntry> additionals) {
        this.createdMillis = createdMillis;
        this.freshTtlSeconds = freshTtlSeconds;
        opCode = response.opCode().byteValue();
        responseCode = response.code().intValue();
        authoritativeAnswer = response.isAuthoritativeAnswer();
        truncated = response.isTruncated();
        recursionAvailable = response.isRecursionAvailable();
        recursionDesired = response.isRecursionDesired();
        z = response.z();
        this.answers = answers;
        this.authorities = authorities;
        this.additionals = additionals;
        this.lastAccessMillis = createdMillis;
        this.accessCount = new AtomicInteger(1);
    }

    static DnsResponseCacheEntry tryCreate(DnsResponse response, int fallbackTtlSeconds) {
        return tryCreate(response, fallbackTtlSeconds, 0);
    }

    static DnsResponseCacheEntry tryCreate(DnsResponse response, int fallbackTtlSeconds, int negativeTtlCapSeconds) {
        if (response == null) {
            skipCache("null response");
            return null;
        }
        if (response.isTruncated()) {
            skipCache("truncated");
            return null;
        }
        if (response.code() != DnsResponseCode.NOERROR && response.code() != DnsResponseCode.NXDOMAIN) {
            if (log.isDebugEnabled()) {
                log.debug("dns response cache skip: unsupported rcode {}", response.code());
            }
            return null;
        }

        List<RecordEntry> answers = copySection(response, DnsSection.ANSWER);
        List<RecordEntry> authorities = copySection(response, DnsSection.AUTHORITY);
        List<RecordEntry> additionals = copySection(response, DnsSection.ADDITIONAL);
        if (answers == null || authorities == null || additionals == null) {
            return null;
        }

        int ttlSeconds;
        if (response.code() == DnsResponseCode.NOERROR && !answers.isEmpty()) {
            if (hasNonPositiveTtl(answers)) {
                skipCache("positive answer ttl <= 0");
                return null;
            }
            if (hasNonPositiveTtl(authorities) || hasNonPositiveTtl(additionals)) {
                skipCache("positive extra ttl <= 0");
                return null;
            }
            ttlSeconds = minPositiveTtl(answers, authorities, additionals);
            if (ttlSeconds <= 0) {
                skipCache("positive ttl <= 0");
                return null;
            }
        } else {
            if (hasNonPositiveTtl(answers) || hasNonPositiveTtl(authorities) || hasNonPositiveTtl(additionals)) {
                skipCache("negative record ttl <= 0");
                return null;
            }
            ttlSeconds = negativeTtlSeconds(authorities, fallbackTtlSeconds);
            if (ttlSeconds == NEGATIVE_TTL_SOA_PARSE_FAILED) {
                skipCache("soa parse failed");
                return null;
            }
            if (ttlSeconds <= 0) {
                skipCache("negative ttl <= 0");
                return null;
            }
            if (negativeTtlCapSeconds > 0 && ttlSeconds > negativeTtlCapSeconds) {
                ttlSeconds = negativeTtlCapSeconds;
            }
        }
        return new DnsResponseCacheEntry(System.currentTimeMillis(), ttlSeconds, response,
                answers, authorities, additionals);
    }

    /**
     * Detached pass-through snapshot for uncacheable upstream responses (e.g. TTL=0, truncated, ECS, or other rcodes)
     * during foreground single-flight fan-out. Never inserted into {@code responseCache}; preserves exact wire TTLs.
     */
    static DnsResponseCacheEntry snapshotUncacheable(DnsResponse response) {
        if (response == null) {
            return null;
        }
        List<RecordEntry> answers = copySectionPassthrough(response, DnsSection.ANSWER);
        List<RecordEntry> authorities = copySectionPassthrough(response, DnsSection.AUTHORITY);
        List<RecordEntry> additionals = copySectionPassthrough(response, DnsSection.ADDITIONAL);
        return new DnsResponseCacheEntry(System.currentTimeMillis(), 0, response,
                answers, authorities, additionals);
    }

    private static List<RecordEntry> copySectionPassthrough(DnsResponse response, DnsSection section) {
        int count = response.count(section);
        if (count == 0) {
            return Collections.emptyList();
        }
        List<RecordEntry> records = new ArrayList<RecordEntry>(count);
        for (int i = 0; i < count; i++) {
            DnsRecord record = response.recordAt(section, i);
            if (!(record instanceof DnsRawRecord)) {
                continue;
            }
            if (record.type() == DnsRecordType.OPT || record.type().intValue() == OPT_TYPE) {
                continue;
            }
            DnsRawRecord rawRecord = (DnsRawRecord) record;
            ByteBuf content = rawRecord.content();
            byte[] bytes = new byte[content.readableBytes()];
            content.getBytes(content.readerIndex(), bytes);
            records.add(new RecordEntry(rawRecord.name(), rawRecord.type().intValue(), rawRecord.dnsClass(),
                    rawRecord.timeToLive(), bytes));
        }
        return records.isEmpty() ? Collections.<RecordEntry>emptyList() : records;
    }

    static List<RecordEntry> copySection(DnsResponse response, DnsSection section) {
        int count = response.count(section);
        if (count == 0) {
            return Collections.emptyList();
        }

        List<RecordEntry> records = new ArrayList<RecordEntry>(count);
        for (int i = 0; i < count; i++) {
            DnsRecord record = response.recordAt(section, i);
            // Never cache EDNS Client Subnet (ECS) records globally (RFC 7871 / non-raw DnsOptEcsRecord).
            if (record instanceof DnsOptEcsRecord) {
                skipCache("edns ecs opt record");
                return null;
            }
            // D3: Skip standard EDNS0 OPT pseudo-RR (type 41) whose TTL field encodes flags/ext-rcode (often 0), NOT TTL!
            if (record.type() == DnsRecordType.OPT || record.type().intValue() == OPT_TYPE) {
                if (!(record instanceof DnsRawRecord)) {
                    skipCache("non-raw opt record");
                    return null;
                }
                if (hasEdnsEcsOption(((DnsRawRecord) record).content())) {
                    skipCache("raw edns ecs opt record");
                    return null;
                }
                continue;
            }
            if (!(record instanceof DnsRawRecord)) {
                if (log.isDebugEnabled()) {
                    log.debug("dns response cache skip: non raw record section={} type={}", section, record.type());
                }
                return null;
            }

            DnsRawRecord rawRecord = (DnsRawRecord) record;
            ByteBuf content = rawRecord.content();
            byte[] bytes = new byte[content.readableBytes()];
            content.getBytes(content.readerIndex(), bytes);
            records.add(new RecordEntry(rawRecord.name(), rawRecord.type().intValue(), rawRecord.dnsClass(),
                    rawRecord.timeToLive(), bytes));
        }
        return records.isEmpty() ? Collections.<RecordEntry>emptyList() : records;
    }

    /** Detects EDNS0 Client Subnet (option code 8) inside raw OPT rdata so subnet-scoped answers are never globally cached. */
    private static boolean hasEdnsEcsOption(ByteBuf rdata) {
        if (rdata == null) {
            return false;
        }
        int pos = rdata.readerIndex();
        int end = rdata.writerIndex();
        while (pos + 4 <= end) {
            int optCode = rdata.getUnsignedShort(pos);
            int optLen = rdata.getUnsignedShort(pos + 2);
            pos += 4;
            if (pos + optLen > end) {
                return false;
            }
            if (optCode == 8) {
                return true;
            }
            pos += optLen;
        }
        return false;
    }

    static int minPositiveTtl(List<RecordEntry> answers, List<RecordEntry> authorities,
                              List<RecordEntry> additionals) {
        long min = Long.MAX_VALUE;
        min = minPositiveTtl(min, answers);
        min = minPositiveTtl(min, authorities);
        min = minPositiveTtl(min, additionals);
        if (min == Long.MAX_VALUE) {
            return 0;
        }
        return min > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) min;
    }

    static long minPositiveTtl(long min, List<RecordEntry> records) {
        for (int i = 0; i < records.size(); i++) {
            RecordEntry r = records.get(i);
            if (r.type == OPT_TYPE) {
                continue;
            }
            long ttl = r.ttl;
            if (ttl > 0 && ttl < min) {
                min = ttl;
            }
        }
        return min;
    }

    static boolean hasNonPositiveTtl(List<RecordEntry> records) {
        for (int i = 0; i < records.size(); i++) {
            RecordEntry r = records.get(i);
            if (r.type == OPT_TYPE) {
                continue;
            }
            if (r.ttl <= 0) {
                return true;
            }
        }
        return false;
    }

    static int negativeTtlSeconds(List<RecordEntry> authorities, int fallbackTtlSeconds) {
        long min = Long.MAX_VALUE;
        boolean hasSoa = false;
        for (int i = 0; i < authorities.size(); i++) {
            RecordEntry record = authorities.get(i);
            if (record.type != DnsRecordType.SOA.intValue()) {
                continue;
            }

            hasSoa = true;
            long ttl = record.ttl;
            long minimum = readSoaMinimum(record.content);
            if (minimum < 0) {
                return NEGATIVE_TTL_SOA_PARSE_FAILED;
            }
            long candidate = Math.min(ttl, minimum);
            if (candidate < min) {
                min = candidate;
            }
        }
        if (!hasSoa) {
            return Math.max(1, fallbackTtlSeconds);
        }
        if (min <= 0) {
            return 0;
        }
        return min > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) min;
    }

    static long readSoaMinimum(byte[] content) {
        if (content == null) {
            return -1;
        }
        int offset = skipDnsName(content, 0);
        if (offset < 0) {
            return -1;
        }
        offset = skipDnsName(content, offset);
        if (offset < 0 || content.length - offset < 20) {
            return -1;
        }
        return readUnsignedInt(content, offset + 16);
    }

    static int skipDnsName(byte[] content, int offset) {
        while (offset < content.length) {
            int len = content[offset++] & 0xff;
            if (len == 0) {
                return offset;
            }
            if ((len & 0xc0) == 0xc0) {
                return offset < content.length ? offset + 1 : -1;
            }
            if ((len & 0xc0) != 0 || offset + len > content.length) {
                return -1;
            }
            offset += len;
        }
        return -1;
    }

    static long readUnsignedInt(byte[] content, int offset) {
        return ((long) content[offset] & 0xff) << 24
                | ((long) content[offset + 1] & 0xff) << 16
                | ((long) content[offset + 2] & 0xff) << 8
                | ((long) content[offset + 3] & 0xff);
    }

    static void skipCache(String reason) {
        if (log.isDebugEnabled()) {
            log.debug("dns response cache skip: {}", reason);
        }
    }

    /** Positive cache entry (NOERROR with at least one answer record). Negative entries never serve stale or auto-refresh. */
    boolean isPositive() {
        return responseCode == DnsResponseCode.NOERROR.intValue() && answers != null && !answers.isEmpty();
    }

    void attachQuestionMeta(String domain, int qType, int qClass, Object refreshCtx) {
        this.queryDomain = domain;
        this.queryType = qType;
        this.queryClass = qClass;
        this.refreshContext = refreshCtx;
    }

    /** Records a genuine foreground client hit (saturated counter). Background refresh writes NEVER call this. */
    void recordForegroundAccess(long nowMillis) {
        this.lastAccessMillis = nowMillis;
        AtomicInteger counter = ensureAccessCounter();
        int cur;
        do {
            cur = counter.get();
            if (cur == Integer.MAX_VALUE) {
                return;
            }
        } while (!counter.compareAndSet(cur, cur + 1));
    }

    /** Preserves hot-access counters across background refreshes without promoting cold entries. */
    void inheritHotMetadata(DnsResponseCacheEntry previous) {
        if (previous == null) {
            return;
        }
        this.lastAccessMillis = previous.lastAccessMillis > 0L ? previous.lastAccessMillis : previous.createdMillis;
        this.accessCount = new AtomicInteger(previous.accessCount());
        if (this.queryDomain == null) {
            this.queryDomain = previous.queryDomain;
            this.queryType = previous.queryType;
            this.queryClass = previous.queryClass;
        }
        if (this.refreshContext == null) {
            this.refreshContext = previous.refreshContext;
        }
    }

    int accessCount() {
        return ensureAccessCounter().get();
    }

    long lastAccessMillis() {
        long t = lastAccessMillis;
        return t > 0L ? t : createdMillis;
    }

    void markRefreshFailed(long nowMillis, long cooldownMillis) {
        this.nextRefreshAttemptMillis = nowMillis + Math.max(100L, cooldownMillis);
    }

    private AtomicInteger ensureAccessCounter() {
        AtomicInteger c = this.accessCount;
        if (c == null) {
            c = new AtomicInteger(1);
            this.accessCount = c;
        }
        return c;
    }

    boolean isFresh(long nowMillis) {
        return nowMillis < freshExpireMillis();
    }

    long freshExpireMillis() {
        return createdMillis + ((long) freshTtlSeconds * 1000L);
    }

    long retainExpireMillis(RxConfig.DnsCacheConfig config) {
        if (!isPositive() || !config.isServeExpired()) {
            return freshExpireMillis();
        }
        int staleSeconds = config.getServeExpiredTtlSeconds();
        if (staleSeconds == 0) {
            return Long.MAX_VALUE;
        }
        long exp = freshExpireMillis() + ((long) staleSeconds * 1000L);
        return exp < 0L ? Long.MAX_VALUE : exp;
    }

    boolean isServeExpiredAllowed(RxConfig.DnsCacheConfig config, long nowMillis) {
        if (!isPositive() || !config.isServeExpired() || isFresh(nowMillis)) {
            return false;
        }
        int staleSeconds = config.getServeExpiredTtlSeconds();
        return staleSeconds == 0 || nowMillis <= freshExpireMillis() + ((long) staleSeconds * 1000L);
    }

    boolean shouldPrefetch(RxConfig.DnsCacheConfig config, long nowMillis) {
        if (!isPositive() || !config.isPrefetch() || !isFresh(nowMillis)) {
            return false;
        }
        long freshMillis = (long) freshTtlSeconds * 1000L;
        long remainingMillis = freshExpireMillis() - nowMillis;
        long thresholdMillis = Math.max(1L, freshMillis * config.getPrefetchThresholdPercent() / 100L);
        return remainingMillis <= thresholdMillis;
    }

    /**
     * Eligibility for the single 1000ms periodic hot-L1 background refresher (D5):
     * positive entry, hit in foreground within {@code hotWindowSeconds} with {@code accessCount >= hotMinHits},
     * outside failure cooldown, and due for prefetch or within stale retain window.
     */
    boolean isHotEligibleForBackgroundRefresh(RxConfig.DnsCacheConfig config, long nowMillis) {
        if (!isPositive() || queryDomain == null || queryType <= 0) {
            return false;
        }
        if (nowMillis < nextRefreshAttemptMillis) {
            return false;
        }
        if (accessCount() < config.getHotMinHits()) {
            return false;
        }
        long hotWindowMillis = (long) config.getHotWindowSeconds() * 1000L;
        if ((nowMillis - lastAccessMillis()) > hotWindowMillis) {
            return false;
        }
        return shouldPrefetch(config, nowMillis) || isServeExpiredAllowed(config, nowMillis);
    }

    int freshReplyTtl(long nowMillis) {
        long remainingSeconds = (freshExpireMillis() - nowMillis + 999L) / 1000L;
        if (remainingSeconds <= 0) {
            return 1;
        }
        return remainingSeconds > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) remainingSeconds;
    }

    /** Caps stale reply TTL to {@code min(serveExpiredReplyTtlSeconds, remainingRetainSeconds)} (>= 1). */
    int staleReplyTtl(RxConfig.DnsCacheConfig config, long nowMillis) {
        int configured = Math.max(1, config.getServeExpiredReplyTtlSeconds());
        long retainUntil = retainExpireMillis(config);
        if (retainUntil == Long.MAX_VALUE) {
            return configured;
        }
        long remainSec = (retainUntil - nowMillis + 999L) / 1000L;
        if (remainSec <= 1L) {
            return 1;
        }
        return (int) Math.min(configured, remainSec);
    }

    DefaultDnsResponse newResponse(DefaultDnsQuery query, boolean isTcp, boolean stale, int staleReplyTtlSeconds,
                                   long nowMillis) {
        DefaultDnsResponse response = DnsMessageUtil.newResponse(query, isTcp);
        response.setOpCode(DnsOpCode.valueOf(opCode)).setCode(DnsResponseCode.valueOf(responseCode))
                .setAuthoritativeAnswer(authoritativeAnswer)
                .setTruncated(truncated)
                .setRecursionAvailable(recursionAvailable)
                .setRecursionDesired(recursionDesired)
                .setZ(z);

        DefaultDnsQuestion question = query.recordAt(DnsSection.QUESTION);
        if (question instanceof ReferenceCounted) {
            ((ReferenceCounted) question).retain();
        }
        response.addRecord(DnsSection.QUESTION, question);

        int ttl = stale ? Math.max(1, staleReplyTtlSeconds) : freshReplyTtl(nowMillis);
        addRecords(response, DnsSection.ANSWER, answers, ttl, stale, nowMillis);
        addRecords(response, DnsSection.AUTHORITY, authorities, ttl, stale, nowMillis);
        addRecords(response, DnsSection.ADDITIONAL, additionals, ttl, stale, nowMillis);
        return response;
    }

    void addRecords(DefaultDnsResponse response, DnsSection section, List<RecordEntry> records, int ttl,
                    boolean stale, long nowMillis) {
        for (int i = 0; i < records.size(); i++) {
            RecordEntry record = records.get(i);
            if (record.type == OPT_TYPE) {
                continue;
            }
            int recordTtl = ttl;
            if (!stale) {
                if (freshTtlSeconds <= 0) {
                    recordTtl = record.ttl <= 0 ? 0 : record.ttl > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) record.ttl;
                } else {
                    long elapsedSeconds = Math.max(0L, (nowMillis - createdMillis) / 1000L);
                    long remain = record.ttl - elapsedSeconds;
                    recordTtl = remain <= 0 ? 1 : remain > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) remain;
                }
            }
            response.addRecord(section, new DefaultDnsRawRecord(record.name, DnsRecordType.valueOf(record.type),
                    record.dnsClass, recordTtl, Unpooled.wrappedBuffer(record.content)));
        }
    }

    int sizeInBytes(String key) {
        int bytes = 96 + (key == null ? 0 : (key.length() << 1));
        bytes += recordsSize(answers);
        bytes += recordsSize(authorities);
        bytes += recordsSize(additionals);
        return bytes;
    }

    int recordsSize(List<RecordEntry> records) {
        int bytes = 24;
        for (int i = 0; i < records.size(); i++) {
            bytes += records.get(i).sizeInBytes();
        }
        return bytes;
    }
}
