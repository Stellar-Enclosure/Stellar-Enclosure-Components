package top.egon.cola.component.accessguard.key;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

public final class TrustedProxyMatcher {

    private final List<Network> networks;

    public TrustedProxyMatcher(List<String> trustedProxies) {
        List<Network> parsed = new ArrayList<>();
        if (trustedProxies != null) {
            trustedProxies.forEach(value -> parsed.add(parse(value)));
        }
        this.networks = List.copyOf(parsed);
    }

    public boolean isEmpty() {
        return networks.isEmpty();
    }

    public boolean matches(String address) {
        if (networks.isEmpty() || address == null || address.isBlank()) {
            return false;
        }
        byte[] candidate = tryAddressBytes(address);
        if (candidate == null) {
            return false;
        }
        for (Network network : networks) {
            if (network.matches(candidate)) {
                return true;
            }
        }
        return false;
    }

    public static byte[] tryAddressBytes(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = stripZoneAndBrackets(value.trim());
        if (normalized.isEmpty()) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(normalized).getAddress();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Network parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("trusted proxy must not be blank");
        }
        String[] parts = value.trim().split("/", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("trusted proxy must be an IP address or CIDR");
        }
        byte[] address = requireAddressBytes(parts[0]);
        int bits = address.length * Byte.SIZE;
        int prefix = parts.length == 1 ? bits : parsePrefix(parts[1], bits);
        return new Network(address, prefix);
    }

    private static int parsePrefix(String value, int max) {
        try {
            int prefix = Integer.parseInt(value);
            if (prefix < 0 || prefix > max) {
                throw new IllegalArgumentException("trusted proxy prefix is out of range");
            }
            return prefix;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("trusted proxy prefix is invalid", exception);
        }
    }

    private static byte[] requireAddressBytes(String value) {
        byte[] bytes = tryAddressBytes(value);
        if (bytes == null) {
            throw new IllegalArgumentException("trusted proxy must be an IP address or CIDR");
        }
        return bytes;
    }

    private static String stripZoneAndBrackets(String value) {
        String result = value;
        if (result.startsWith("[") && result.endsWith("]") && result.length() > 2) {
            result = result.substring(1, result.length() - 1);
        }
        int zoneIndex = result.indexOf('%');
        if (zoneIndex > 0) {
            result = result.substring(0, zoneIndex);
        }
        return result;
    }

    private record Network(byte[] address, int prefix) {

        private boolean matches(byte[] candidate) {
            if (candidate.length != address.length) {
                return false;
            }
            int completeBytes = prefix / Byte.SIZE;
            int remainingBits = prefix % Byte.SIZE;
            for (int index = 0; index < completeBytes; index++) {
                if (candidate[index] != address[index]) {
                    return false;
                }
            }
            if (remainingBits == 0) {
                return true;
            }
            int mask = 0xff << (Byte.SIZE - remainingBits);
            return (candidate[completeBytes] & mask) == (address[completeBytes] & mask);
        }
    }
}
