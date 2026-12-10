package top.egon.cola.component.accessguard.key.contributor;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.key.GuardKeyPart;
import top.egon.cola.component.accessguard.key.TrustedProxyMatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ClientIpKeyContributor implements GuardKeyContributor {

    public static final String HTTP_REQUEST_ATTRIBUTE = "accessGuard.httpRequest";

    private final TrustedProxyMatcher defaultMatcher;
    private final Map<List<String>, TrustedProxyMatcher> matcherCache = new ConcurrentHashMap<>();

    public ClientIpKeyContributor(TrustedProxyMatcher trustedProxyMatcher) {
        this.defaultMatcher = trustedProxyMatcher;
    }

    @Override
    public String id() {
        return "CLIENT_IP";
    }

    @Override
    public List<GuardKeyPart> contribute(GuardInvocation invocation, KeyConfig config) {
        Object candidate = invocation.attributes().get(HTTP_REQUEST_ATTRIBUTE);
        String remote = HttpRequestAccess.remoteAddress(candidate);
        TrustedProxyMatcher matcher = resolveMatcher(config);
        String client = remote;
        if (matcher != null && matcher.matches(remote)) {
            List<String> chain = forwardedAddresses(HttpRequestAccess.header(candidate, "Forwarded"));
            if (chain.isEmpty()) {
                chain = xForwardedForAddresses(HttpRequestAccess.header(candidate, "X-Forwarded-For"));
            }
            String resolved = resolveRightToLeft(chain, matcher);
            if (resolved != null) {
                client = resolved;
            }
        }
        if (client == null || client.isBlank()) {
            throw new GuardKeyResolutionException("CLIENT_IP_MISSING");
        }
        return List.of(new GuardKeyPart("ip", client, 0));
    }

    private TrustedProxyMatcher resolveMatcher(KeyConfig config) {
        if (config == null || config.trustedProxies().isEmpty()) {
            return defaultMatcher;
        }
        return matcherCache.computeIfAbsent(config.trustedProxies(), TrustedProxyMatcher::new);
    }

    /**
     * Walks the forwarded proxy chain from right (closest to our edge) to left (client) and selects
     * the first address not belonging to {@code trustedProxies}. This prevents X-Forwarded-For spoofing.
     */
    private static String resolveRightToLeft(List<String> chain, TrustedProxyMatcher matcher) {
        if (chain.isEmpty()) {
            return null;
        }
        for (int index = chain.size() - 1; index >= 0; index--) {
            String candidate = chain.get(index);
            if (!matcher.matches(candidate)) {
                return candidate;
            }
        }
        return chain.getFirst();
    }

    private static List<String> forwardedAddresses(String header) {
        if (header == null || header.isBlank()) {
            return List.of();
        }
        List<String> addresses = new ArrayList<>();
        for (String element : header.split(",")) {
            for (String parameter : element.split(";")) {
                String trimmed = parameter.trim();
                if (trimmed.regionMatches(true, 0, "for=", 0, 4)) {
                    String cleaned = cleanAddress(trimmed.substring(4));
                    if (!cleaned.isBlank()) {
                        addresses.add(cleaned);
                    }
                    break;
                }
            }
        }
        return addresses;
    }

    private static List<String> xForwardedForAddresses(String header) {
        if (header == null || header.isBlank()) {
            return List.of();
        }
        List<String> addresses = new ArrayList<>();
        for (String part : header.split(",")) {
            String cleaned = cleanAddress(part);
            if (!cleaned.isBlank()) {
                addresses.add(cleaned);
            }
        }
        return addresses;
    }

    private static String cleanAddress(String value) {
        String cleaned = value.trim();
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() > 1) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        if (cleaned.startsWith("[")) {
            int closing = cleaned.indexOf(']');
            return closing > 0 ? cleaned.substring(1, closing) : cleaned;
        }
        int colon = cleaned.indexOf(':');
        if (colon > 0 && cleaned.indexOf(':', colon + 1) < 0) {
            return cleaned.substring(0, colon);
        }
        return cleaned;
    }
}
