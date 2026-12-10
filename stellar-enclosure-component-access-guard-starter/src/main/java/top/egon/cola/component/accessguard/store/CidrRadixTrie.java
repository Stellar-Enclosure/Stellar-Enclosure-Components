package top.egon.cola.component.accessguard.store;

import top.egon.cola.component.accessguard.key.TrustedProxyMatcher;

import java.time.Instant;
import java.util.Map;

/**
 * Compact immutable IPv4/IPv6 binary prefix trie for O(32)/O(128) CIDR subnet matching with TTL support.
 * Rebuilt on CIDR writes (rare) and read lock-free on the admission hot path.
 */
public final class CidrRadixTrie {

    public static final CidrRadixTrie EMPTY = new CidrRadixTrie(null, null);

    private final Node ipv4Root;
    private final Node ipv6Root;

    private CidrRadixTrie(Node ipv4Root, Node ipv6Root) {
        this.ipv4Root = ipv4Root;
        this.ipv6Root = ipv6Root;
    }

    public boolean isEmpty() {
        return ipv4Root == null && ipv6Root == null;
    }

    public boolean matches(String ipLiteral, Instant now) {
        if (isEmpty() || ipLiteral == null || ipLiteral.isBlank()) {
            return false;
        }
        byte[] address = TrustedProxyMatcher.tryAddressBytes(ipLiteral);
        if (address == null) {
            return false;
        }
        Node cursor = address.length == 4 ? ipv4Root : (address.length == 16 ? ipv6Root : null);
        if (cursor == null) {
            return false;
        }
        if (cursor.isActive(now)) {
            return true;
        }
        int totalBits = address.length * Byte.SIZE;
        for (int bit = 0; bit < totalBits && cursor != null; bit++) {
            int bitValue = (address[bit >>> 3] >>> (7 - (bit & 7))) & 1;
            cursor = bitValue == 0 ? cursor.zero : cursor.one;
            if (cursor != null && cursor.isActive(now)) {
                return true;
            }
        }
        return false;
    }

    public static CidrRadixTrie fromEntries(Map<String, Instant> cidrExpiries, Instant now) {
        if (cidrExpiries == null || cidrExpiries.isEmpty()) {
            return EMPTY;
        }
        Node v4 = null;
        Node v6 = null;
        for (Map.Entry<String, Instant> entry : cidrExpiries.entrySet()) {
            Instant expiry = entry.getValue();
            if (expiry == null || !expiry.isAfter(now)) {
                continue;
            }
            ParsedCidr parsed = parse(entry.getKey());
            if (parsed.address.length == 4) {
                if (v4 == null) {
                    v4 = new Node();
                }
                insert(v4, parsed.address, parsed.prefix, expiry);
            } else if (parsed.address.length == 16) {
                if (v6 == null) {
                    v6 = new Node();
                }
                insert(v6, parsed.address, parsed.prefix, expiry);
            }
        }
        return (v4 == null && v6 == null) ? EMPTY : new CidrRadixTrie(v4, v6);
    }

    public static String normalizeCidr(String ipOrCidr) {
        ParsedCidr parsed = parse(ipOrCidr);
        return parsed.canonical;
    }

    private static void insert(Node root, byte[] address, int prefix, Instant expiry) {
        Node cursor = root;
        for (int bit = 0; bit < prefix; bit++) {
            int bitValue = (address[bit >>> 3] >>> (7 - (bit & 7))) & 1;
            if (bitValue == 0) {
                if (cursor.zero == null) {
                    cursor.zero = new Node();
                }
                cursor = cursor.zero;
            } else {
                if (cursor.one == null) {
                    cursor.one = new Node();
                }
                cursor = cursor.one;
            }
        }
        if (cursor.expiresAt == null || expiry.isAfter(cursor.expiresAt)) {
            cursor.expiresAt = expiry;
        }
    }

    private static ParsedCidr parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("CIDR must not be blank");
        }
        String trimmed = value.trim();
        String[] parts = trimmed.split("/", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("Invalid IP or CIDR: " + value);
        }
        byte[] address = TrustedProxyMatcher.tryAddressBytes(parts[0]);
        if (address == null) {
            throw new IllegalArgumentException("Invalid IP or CIDR: " + value);
        }
        int maxBits = address.length * Byte.SIZE;
        int prefix = maxBits;
        if (parts.length == 2) {
            try {
                prefix = Integer.parseInt(parts[1]);
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("Invalid CIDR prefix: " + value, exception);
            }
            if (prefix < 0 || prefix > maxBits) {
                throw new IllegalArgumentException("CIDR prefix out of range: " + value);
            }
        }
        return new ParsedCidr(address, prefix, parts[0].trim() + "/" + prefix);
    }

    private record ParsedCidr(byte[] address, int prefix, String canonical) {
    }

    private static final class Node {
        Node zero;
        Node one;
        Instant expiresAt;

        boolean isActive(Instant now) {
            return expiresAt != null && expiresAt.isAfter(now);
        }
    }
}
