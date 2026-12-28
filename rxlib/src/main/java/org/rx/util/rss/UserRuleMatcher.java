package org.rx.util.rss;

import io.netty.util.NetUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.rx.core.Strings;
import org.rx.exception.InvalidException;
import org.rx.net.support.GeoSiteMatcher;
import org.rx.net.support.V2RayGeoIpMatcher;
import org.rx.net.support.V2RayGeoManager;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

@Slf4j
public final class UserRuleMatcher {
    public enum GeoNotReadyPolicy {
        /** Security-first default: unloaded Geo data fails closed on BLOCK rules instead of silently allowing traffic. */
        FAIL_CLOSED_BLOCK,
        /** Skip Geo rules when data has not finished loading yet. */
        SKIP_UNREADY
    }

    static final long GEO_MATCHER_RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final List<String> DEFAULT_ROUTE_RULES = Collections.unmodifiableList(Arrays.asList(
            "geosite:cn direct",
            "geoip:cn direct",
            "default proxy"));
    private static final CompiledRule[] EMPTY_RULES = new CompiledRule[0];
    static final Decision PROXY = new Decision(RouteAction.PROXY, null);
    static final Decision DIRECT = new Decision(RouteAction.DIRECT, null);
    private static final Decision BLOCK = new Decision(RouteAction.BLOCK, null);

    /** One immutable result per rule, shared by TCP, UDP and DNS. */
    static final class Decision {
        final RouteAction action;
        final String upstreamId;
        final List<String> upstreamIds;

        private Decision(RouteAction action, String upstreamId) {
            this(action, upstreamId, upstreamId == null ? Collections.emptyList() : Collections.singletonList(upstreamId));
        }

        private Decision(RouteAction action, String upstreamId, List<String> upstreamIds) {
            this.action = action;
            this.upstreamId = upstreamId;
            this.upstreamIds = upstreamIds;
        }
    }

    private final CompiledRule[] rules;
    private final boolean requiresSourceIp;

    private UserRuleMatcher(CompiledRule[] rules) {
        this.rules = rules == null ? EMPTY_RULES : rules;
        boolean sourceIp = false;
        for (CompiledRule rule : this.rules) {
            if (rule.requiresSourceIp()) {
                sourceIp = true;
                break;
            }
        }
        this.requiresSourceIp = sourceIp;
    }

    public static UserRuleMatcher compile(UserRule rule, V2RayGeoManager manager, String username) {
        return compile(rule, manager, username, GeoNotReadyPolicy.FAIL_CLOSED_BLOCK);
    }

    public static UserRuleMatcher compile(UserRule rule, V2RayGeoManager manager, String username,
                                          GeoNotReadyPolicy notReadyPolicy) {
        if (rule == null || Boolean.FALSE.equals(rule.getEnabled()) || CollectionUtils.isEmpty(rule.getRules())) {
            return null;
        }
        return compileRules(rule.getRules(), manager, username, notReadyPolicy);
    }

    public static UserRuleMatcher compileDefaultRoute(UserRule rule, V2RayGeoManager manager) {
        return compileDefaultRoute(rule, manager, GeoNotReadyPolicy.FAIL_CLOSED_BLOCK);
    }

    public static UserRuleMatcher compileDefaultRoute(UserRule rule, V2RayGeoManager manager,
                                                      GeoNotReadyPolicy notReadyPolicy) {
        if (rule == null) {
            return compileRules(DEFAULT_ROUTE_RULES, manager, "defaultRoute", notReadyPolicy);
        }
        if (Boolean.FALSE.equals(rule.getEnabled())) {
            return null;
        }
        return compileRules(CollectionUtils.isEmpty(rule.getRules()) ? DEFAULT_ROUTE_RULES : rule.getRules(),
                manager, "defaultRoute", notReadyPolicy);
    }

    static UserRule defaultRoute() {
        UserRule rule = new UserRule();
        rule.setEnabled(Boolean.TRUE);
        rule.setRules(DEFAULT_ROUTE_RULES);
        return rule;
    }

    private static UserRuleMatcher compileRules(List<String> lines, V2RayGeoManager manager, String name,
                                                GeoNotReadyPolicy notReadyPolicy) {
        V2RayGeoManager geoManager = manager == null ? V2RayGeoManager.INSTANCE : manager;
        GeoNotReadyPolicy policy = notReadyPolicy == null ? GeoNotReadyPolicy.FAIL_CLOSED_BLOCK : notReadyPolicy;
        ArrayList<CompiledRule> compiled = new ArrayList<CompiledRule>(lines.size() + 1);
        boolean hasDefaultRule = false;
        for (String line : lines) {
            CompiledRule ordered = compileOrderedRule(line, geoManager, policy);
            if (ordered != null) {
                compiled.add(ordered);
                hasDefaultRule |= ordered instanceof DefaultRule;
            }
        }
        if (!hasDefaultRule) {
            compiled.add(new DefaultRule(PROXY));
        }
        return new UserRuleMatcher(compiled.toArray(new CompiledRule[compiled.size()]));
    }

    public boolean isEnabled() {
        return true;
    }

    void validateUpstreams(Predicate<String> allowed) {
        for (CompiledRule rule : rules) {
            for (String id : rule.decision.upstreamIds) {
                if (!allowed.test(id)) {
                    throw new InvalidException("Unknown, disabled or unauthorized route upstream '{}'", id);
                }
            }
        }
    }

    public RouteAction match(String host) {
        return match(host, null);
    }

    public RouteAction match(String host, byte[] ipBytes) {
        return match(host, ipBytes, -1, null);
    }

    public RouteAction match(String host, int dstPort, InetSocketAddress srcEp) {
        return match(host, null, dstPort, srcEp);
    }

    public RouteAction match(String host, byte[] ipBytes, int dstPort, InetSocketAddress srcEp) {
        return decide(host, ipBytes, dstPort, srcEp).action;
    }

    Decision decide(String host, byte[] ipBytes, int dstPort, InetSocketAddress srcEp) {
        byte[] address = ipBytes;
        boolean ipLiteral = false;
        boolean hasHost = !Strings.isBlank(host);
        if (hasHost && mayBeIpLiteral(host)) {
            byte[] parsed = NetUtil.createByteArrayFromIpAddressString(host);
            if (parsed != null) {
                ipLiteral = true;
                if (address == null) {
                    address = parsed;
                }
            }
        }
        boolean domainTarget = !ipLiteral && hasHost;
        byte[] sourceAddress = null;
        int srcPort = -1;
        if (srcEp != null) {
            srcPort = srcEp.getPort();
            if (requiresSourceIp) {
                InetAddress srcAddress = srcEp.getAddress();
                if (srcAddress != null) {
                    sourceAddress = srcAddress.getAddress();
                }
            }
        }

        for (CompiledRule rule : rules) {
            if (rule.matches(host, domainTarget, address, dstPort, sourceAddress, srcPort)) {
                return rule.decision;
            }
        }
        return PROXY;
    }

    static boolean mayBeIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        boolean hasColon = false;
        boolean hasDot = false;
        boolean hasHexLetter = false;
        for (int i = 0, len = host.length(); i < len; i++) {
            char c = host.charAt(i);
            if (c == ':') {
                hasColon = true;
                continue;
            }
            if (c == '.') {
                hasDot = true;
                continue;
            }
            if (c >= '0' && c <= '9') {
                continue;
            }
            if ((c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                hasHexLetter = true;
                continue;
            }
            return false;
        }
        return hasColon || (hasDot && !hasHexLetter);
    }

    private static CompiledRule compileOrderedRule(String line, V2RayGeoManager manager, GeoNotReadyPolicy notReadyPolicy) {
        String value = Strings.trimToNull(line);
        if (value == null) {
            return null;
        }
        int split = lastWhitespace(value);
        if (split <= 0 || split == value.length() - 1) {
            throw new InvalidException("rss route rule invalid '{}'", line);
        }
        String target = Strings.trimToNull(value.substring(0, split));
        String actionText = Strings.trimToNull(value.substring(split + 1));
        Decision decision = parseAction(actionText);
        if (target == null || decision == null) {
            throw new InvalidException("rss route rule invalid '{}'", line);
        }
        return compileTargetRule(decision, target, manager, notReadyPolicy);
    }

    private static CompiledRule compileTargetRule(Decision decision, String target, V2RayGeoManager manager,
                                                  GeoNotReadyPolicy notReadyPolicy) {
        String value = Strings.trimToNull(target);
        if (value == null) {
            throw new InvalidException("rss route rule target is empty");
        }
        CompiledRule endpointRule = compileEndpointRule(decision, value);
        if (endpointRule != null) {
            return endpointRule;
        }
        if (startsWithIgnoreCase(value, "geoip:")) {
            return new GeoIpCodeRule(decision, manager, value, notReadyPolicy);
        }
        if (Strings.equalsIgnoreCase(value, "default")) {
            return new DefaultRule(decision);
        }
        if (startsWithIgnoreCase(value, "geosite:")) {
            return new GeoSiteCodeRule(decision, manager, value, notReadyPolicy);
        }
        if (startsWithIgnoreCase(value, "ip:")) {
            return compileIpRule(decision, value.substring(3), true);
        }
        if (startsWithIgnoreCase(value, "cidr:")) {
            return compileCidrRule(decision, value.substring(5), true);
        }
        if (value.indexOf('/') > 0) {
            CompiledRule cidr = compileCidrRule(decision, value, false);
            if (cidr != null) {
                return cidr;
            }
        }
        CompiledRule ip = compileIpRule(decision, value, false);
        if (ip != null) {
            return ip;
        }
        if (startsWithIgnoreCase(value, "domain:")) {
            value = value.substring(7);
        }
        return new DomainMatcherRule(decision, new GeoSiteMatcher(java.util.Collections.singleton(value).iterator()));
    }

    private static CompiledRule compileEndpointRule(Decision decision, String target) {
        EndpointTarget targetValue = parseEndpointTarget(target);
        if (targetValue == null) {
            return null;
        }
        if (targetValue.ipRule) {
            IpBytesRule ipRule = compileIpBytesRule(decision, targetValue.value, true);
            return new EndpointIpRule(decision, targetValue.source, ipRule);
        }
        return compilePortRule(decision, targetValue.source, targetValue.value);
    }

    private static CompiledRule compileIpRule(Decision decision, String target, boolean strict) {
        return compileIpBytesRule(decision, target, strict);
    }

    private static CompiledRule compileCidrRule(Decision decision, String target, boolean strict) {
        return compileCidrBytesRule(decision, target, strict);
    }

    private static IpBytesRule compileCidrBytesRule(Decision decision, String target, boolean strict) {
        String value = Strings.trimToNull(target);
        int slash = value == null ? -1 : value.indexOf('/');
        if (slash <= 0 || slash == value.length() - 1) {
            if (strict) {
                throw new InvalidException("rss route rule cidr invalid '{}'", target);
            }
            return null;
        }
        byte[] network = NetUtil.createByteArrayFromIpAddressString(value.substring(0, slash));
        if (network == null) {
            if (strict) {
                throw new InvalidException("rss route rule cidr ip invalid '{}'", target);
            }
            return null;
        }
        int prefix;
        try {
            prefix = Integer.parseInt(value.substring(slash + 1));
        } catch (NumberFormatException e) {
            if (strict) {
                throw new InvalidException("rss route rule cidr prefix invalid '{}'", target);
            }
            return null;
        }
        if (prefix < 0 || prefix > network.length * 8) {
            if (strict) {
                throw new InvalidException("rss route rule cidr prefix invalid '{}'", target);
            }
            return null;
        }
        return new CidrRule(decision, network, prefix);
    }

    private static IpBytesRule compileIpBytesRule(Decision decision, String target, boolean strict) {
        String value = Strings.trimToNull(target);
        if (value != null && startsWithIgnoreCase(value, "ip:")) {
            value = Strings.trimToNull(value.substring(3));
            strict = true;
        } else if (value != null && startsWithIgnoreCase(value, "cidr:")) {
            return compileCidrBytesRule(decision, value.substring(5), true);
        }
        if (value != null && value.indexOf('/') > 0) {
            IpBytesRule cidr = compileCidrBytesRule(decision, value, false);
            if (cidr != null) {
                return cidr;
            }
        }
        byte[] ip = value == null ? null : NetUtil.createByteArrayFromIpAddressString(value);
        if (ip != null) {
            return new ExactIpRule(decision, ip);
        }
        if (strict) {
            throw new InvalidException("rss route rule ip invalid '{}'", target);
        }
        return null;
    }

    private static CompiledRule compilePortRule(Decision decision, boolean source, String target) {
        String value = Strings.trimToNull(target);
        if (value == null) {
            throw new InvalidException("rss route rule port is empty");
        }
        int dash = value.indexOf('-');
        int min;
        int max;
        if (dash > 0 && dash < value.length() - 1) {
            min = parsePort(Strings.trimToNull(value.substring(0, dash)), target);
            max = parsePort(Strings.trimToNull(value.substring(dash + 1)), target);
        } else if (dash < 0) {
            min = parsePort(value, target);
            max = min;
        } else {
            throw new InvalidException("rss route rule port invalid '{}'", target);
        }
        if (min > max) {
            throw new InvalidException("rss route rule port range invalid '{}'", target);
        }
        return new PortRule(decision, source, min, max);
    }

    private static int parsePort(String value, String raw) {
        try {
            int port = Integer.parseInt(value);
            if (port < 0 || port > 65535) {
                throw new NumberFormatException(value);
            }
            return port;
        } catch (NumberFormatException e) {
            throw new InvalidException("rss route rule port invalid '{}'", raw);
        }
    }

    private static EndpointTarget parseEndpointTarget(String target) {
        String value = Strings.trimToNull(target);
        if (value == null) {
            return null;
        }
        int split = firstWhitespace(value);
        String key;
        String body;
        if (split > 0) {
            key = value.substring(0, split);
            body = Strings.trimToNull(value.substring(split + 1));
        } else {
            int colon = value.indexOf(':');
            if (colon <= 0 || colon == value.length() - 1) {
                return null;
            }
            key = value.substring(0, colon);
            body = Strings.trimToNull(value.substring(colon + 1));
        }
        if (body == null) {
            throw new InvalidException("rss route rule target is empty '{}'", target);
        }
        if (Strings.equalsIgnoreCase(key, "srcIp")) {
            return new EndpointTarget(true, true, body);
        }
        if (Strings.equalsIgnoreCase(key, "dstIp")) {
            return new EndpointTarget(false, true, body);
        }
        if (Strings.equalsIgnoreCase(key, "srcPort")) {
            return new EndpointTarget(true, false, body);
        }
        if (Strings.equalsIgnoreCase(key, "dstPort")) {
            return new EndpointTarget(false, false, body);
        }
        return null;
    }

    private static Decision parseAction(String actionText) {
        if (Strings.equalsIgnoreCase(actionText, "block")) {
            return BLOCK;
        }
        if (Strings.equalsIgnoreCase(actionText, "direct")) {
            return DIRECT;
        }
        if (Strings.equalsIgnoreCase(actionText, "proxy")) {
            return PROXY;
        }
        if (startsWithIgnoreCase(actionText, "proxy:") && actionText.length() > 6) {
            String rawIds = actionText.substring(6);
            if (rawIds.indexOf(',') < 0) {
                return new Decision(RouteAction.PROXY, rawIds);
            }
            String[] parts = rawIds.split(",", -1);
            ArrayList<String> ids = new ArrayList<String>(parts.length);
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<String>(parts.length);
            for (String part : parts) {
                if (part.isEmpty() || !seen.add(part)) {
                    return null;
                }
                ids.add(part);
            }
            return new Decision(RouteAction.PROXY, rawIds, Collections.unmodifiableList(ids));
        }
        return null;
    }

    private static int lastWhitespace(String value) {
        for (int i = value.length() - 1; i >= 0; i--) {
            if (value.charAt(i) <= ' ') {
                return i;
            }
        }
        return -1;
    }

    private static int firstWhitespace(String value) {
        for (int i = 0, len = value.length(); i < len; i++) {
            if (value.charAt(i) <= ' ') {
                return i;
            }
        }
        return -1;
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value.length() >= prefix.length() && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private abstract static class CompiledRule {
        final Decision decision;

        CompiledRule(Decision decision) {
            this.decision = decision;
        }

        boolean requiresSourceIp() {
            return false;
        }

        abstract boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                                 int dstPort, byte[] srcIpBytes, int srcPort);
    }

    private static final class DomainMatcherRule extends CompiledRule {
        final GeoSiteMatcher matcher;

        DomainMatcherRule(Decision decision, GeoSiteMatcher matcher) {
            super(decision);
            this.matcher = matcher;
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            return domainTarget && matcher.matches(host);
        }
    }

    private static final class DefaultRule extends CompiledRule {
        DefaultRule(Decision decision) {
            super(decision);
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            return true;
        }
    }

    private static final class BoundSite {
        final long generation;
        final GeoSiteMatcher matcher;

        BoundSite(long generation, GeoSiteMatcher matcher) {
            this.generation = generation;
            this.matcher = matcher;
        }
    }

    private static final class BoundIp {
        final long generation;
        final V2RayGeoIpMatcher.CodeMatcher matcher;

        BoundIp(long generation, V2RayGeoIpMatcher.CodeMatcher matcher) {
            this.generation = generation;
            this.matcher = matcher;
        }
    }

    private static boolean isEventLoopThread() {
        return Thread.currentThread() instanceof io.netty.util.concurrent.FastThreadLocalThread;
    }

    private static final class GeoSiteCodeRule extends CompiledRule {
        final V2RayGeoManager manager;
        final String code;
        final GeoNotReadyPolicy notReadyPolicy;
        volatile BoundSite bound;
        volatile long nextTryNanos;

        GeoSiteCodeRule(Decision decision, V2RayGeoManager manager, String code, GeoNotReadyPolicy notReadyPolicy) {
            super(decision);
            this.manager = manager;
            this.code = code;
            this.notReadyPolicy = notReadyPolicy;
            manager.registerActiveSiteSelector(code);
            V2RayGeoManager.GeoSnapshot snap = manager.snapshot();
            if (snap.siteIndex != null) {
                GeoSiteMatcher compiled = snap.compileSiteMatcher(code);
                this.bound = new BoundSite(snap.siteGeneration, compiled);
                if (compiled == null) {
                    log.warn("rss route rule geosite selector '{}' not found in loaded geosite snapshot", code);
                }
            } else {
                nextTryNanos = System.nanoTime() + GEO_MATCHER_RETRY_NANOS;
                requestInitialLoad(manager);
            }
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            if (!domainTarget) {
                return false;
            }
            V2RayGeoManager.GeoSnapshot snap = manager.snapshot();
            if (snap.siteIndex == null) {
                long now = System.nanoTime();
                if (now >= nextTryNanos) {
                    nextTryNanos = now + GEO_MATCHER_RETRY_NANOS;
                    requestInitialLoad(manager);
                }
                return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
            }
            BoundSite current = bound;
            if (current == null || current.generation != snap.siteGeneration) {
                if (snap.isSiteCompiled(code)) {
                    current = new BoundSite(snap.siteGeneration, snap.cachedSiteMatcher(code));
                    bound = current;
                } else if (isEventLoopThread()) {
                    // Never compile GeoSite tries synchronously on Netty EventLoop threads.
                    snap.scheduleSiteCompileAsync(code);
                    return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
                } else {
                    GeoSiteMatcher next = snap.compileSiteMatcher(code);
                    current = new BoundSite(snap.siteGeneration, next);
                    bound = current;
                }
            }
            if (current.matcher == null) {
                // Missing selector in loaded GeoSite file must also fail closed on BLOCK rules.
                return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
            }
            return current.matcher.matches(host);
        }
    }

    private static final class GeoIpCodeRule extends CompiledRule {
        final V2RayGeoManager manager;
        final String code;
        final GeoNotReadyPolicy notReadyPolicy;
        volatile BoundIp bound;
        volatile long nextTryNanos;

        GeoIpCodeRule(Decision decision, V2RayGeoManager manager, String code, GeoNotReadyPolicy notReadyPolicy) {
            super(decision);
            this.manager = manager;
            this.code = code;
            this.notReadyPolicy = notReadyPolicy;
            manager.registerActiveIpSelector(code);
            V2RayGeoManager.GeoSnapshot snap = manager.snapshot();
            if (snap.ipMatcher != null) {
                V2RayGeoIpMatcher.CodeMatcher compiled = snap.compileIpMatcher(code);
                this.bound = new BoundIp(snap.ipGeneration, compiled);
                if (compiled == null) {
                    log.warn("rss route rule geoip selector '{}' not found in loaded geoip snapshot", code);
                }
            } else {
                nextTryNanos = System.nanoTime() + GEO_MATCHER_RETRY_NANOS;
                requestInitialLoad(manager);
            }
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            if (dstIpBytes == null) {
                return false;
            }
            V2RayGeoManager.GeoSnapshot snap = manager.snapshot();
            if (snap.ipMatcher == null) {
                long now = System.nanoTime();
                if (now >= nextTryNanos) {
                    nextTryNanos = now + GEO_MATCHER_RETRY_NANOS;
                    requestInitialLoad(manager);
                }
                return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
            }
            BoundIp current = bound;
            if (current == null || current.generation != snap.ipGeneration) {
                if (snap.isIpCompiled(code)) {
                    current = new BoundIp(snap.ipGeneration, snap.cachedIpMatcher(code));
                    bound = current;
                } else if (isEventLoopThread()) {
                    // Never compile GeoIP matchers synchronously on Netty EventLoop threads.
                    snap.scheduleIpCompileAsync(code);
                    return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
                } else {
                    V2RayGeoIpMatcher.CodeMatcher next = snap.compileIpMatcher(code);
                    current = new BoundIp(snap.ipGeneration, next);
                    bound = current;
                }
            }
            if (current.matcher == null) {
                // Missing selector in loaded GeoIP file must also fail closed on BLOCK rules.
                return decision.action == RouteAction.BLOCK && notReadyPolicy == GeoNotReadyPolicy.FAIL_CLOSED_BLOCK;
            }
            return current.matcher.matches(dstIpBytes);
        }
    }

    private abstract static class IpBytesRule extends CompiledRule {
        IpBytesRule(Decision decision) {
            super(decision);
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            return matchesIp(dstIpBytes);
        }

        abstract boolean matchesIp(byte[] ipBytes);
    }

    private static final class ExactIpRule extends IpBytesRule {
        final byte[] ip;

        ExactIpRule(Decision decision, byte[] ip) {
            super(decision);
            this.ip = ip;
        }

        @Override
        boolean matchesIp(byte[] ipBytes) {
            if (ipBytes == null || ipBytes.length != ip.length) {
                return false;
            }
            for (int i = 0; i < ip.length; i++) {
                if (ipBytes[i] != ip[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private static final class CidrRule extends IpBytesRule {
        final byte[] network;
        final int prefix;

        CidrRule(Decision decision, byte[] network, int prefix) {
            super(decision);
            this.network = network;
            this.prefix = prefix;
        }

        @Override
        boolean matchesIp(byte[] ipBytes) {
            if (ipBytes == null || ipBytes.length != network.length) {
                return false;
            }
            int fullBytes = prefix >>> 3;
            for (int i = 0; i < fullBytes; i++) {
                if (ipBytes[i] != network[i]) {
                    return false;
                }
            }
            int bits = prefix & 7;
            if (bits == 0) {
                return true;
            }
            int mask = 0xff << (8 - bits);
            return (ipBytes[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }

    private static final class EndpointIpRule extends CompiledRule {
        final boolean source;
        final IpBytesRule rule;

        EndpointIpRule(Decision decision, boolean source, IpBytesRule rule) {
            super(decision);
            this.source = source;
            this.rule = rule;
        }

        @Override
        boolean requiresSourceIp() {
            return source;
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            return rule.matchesIp(source ? srcIpBytes : dstIpBytes);
        }
    }

    private static final class PortRule extends CompiledRule {
        final boolean source;
        final int min;
        final int max;

        PortRule(Decision decision, boolean source, int min, int max) {
            super(decision);
            this.source = source;
            this.min = min;
            this.max = max;
        }

        @Override
        boolean matches(String host, boolean domainTarget, byte[] dstIpBytes,
                        int dstPort, byte[] srcIpBytes, int srcPort) {
            int port = source ? srcPort : dstPort;
            return port >= min && port <= max;
        }
    }

    private static final class EndpointTarget {
        final boolean source;
        final boolean ipRule;
        final String value;

        EndpointTarget(boolean source, boolean ipRule, String value) {
            this.source = source;
            this.ipRule = ipRule;
            this.value = value;
        }
    }

    private static void requestInitialLoad(V2RayGeoManager manager) {
        try {
            manager.ensureLoadedAsync();
        } catch (RuntimeException e) {
            log.warn("rss route rule geo initial load request failed", e);
        }
    }
}
