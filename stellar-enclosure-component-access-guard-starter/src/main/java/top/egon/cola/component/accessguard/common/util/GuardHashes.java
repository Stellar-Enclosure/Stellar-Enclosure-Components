package top.egon.cola.component.accessguard.common.util;

/**
 * Zero-allocation validation helpers for lowercase 64-character SHA-256 hex digests.
 */
public final class GuardHashes {

    public static final int SHA256_HEX_LENGTH = 64;

    private GuardHashes() {
    }

    public static boolean isSha256Hex(String value) {
        if (value == null || value.length() != SHA256_HEX_LENGTH) {
            return false;
        }
        for (int index = 0; index < SHA256_HEX_LENGTH; index++) {
            char ch = value.charAt(index);
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    public static String requireSha256Hex(String value) {
        if (!isSha256Hex(value)) {
            throw new IllegalArgumentException("keyHash must be a lowercase SHA-256 value");
        }
        return value;
    }
}
