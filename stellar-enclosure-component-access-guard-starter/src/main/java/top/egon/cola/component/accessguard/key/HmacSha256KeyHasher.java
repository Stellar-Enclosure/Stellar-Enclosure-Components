package top.egon.cola.component.accessguard.key;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class HmacSha256KeyHasher implements KeyHasher {

    private static final String ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();
    private static final int MAX_CACHED_SECRETS = 64;

    private final Map<String, CachedMac> prototypes = new ConcurrentHashMap<>();

    @Override
    public String hash(String normalizedKey, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new GuardKeyResolutionException("HMAC_SECRET_MISSING");
        }
        CachedMac cached = prototypeFor(secret);
        Mac mac = cached.acquire();
        return HEX.formatHex(mac.doFinal(normalizedKey.getBytes(StandardCharsets.UTF_8)));
    }

    private CachedMac prototypeFor(String secret) {
        CachedMac existing = prototypes.get(secret);
        if (existing != null) {
            return existing;
        }
        CachedMac created = createPrototype(secret);
        if (prototypes.size() < MAX_CACHED_SECRETS) {
            CachedMac raced = prototypes.putIfAbsent(secret, created);
            return raced != null ? raced : created;
        }
        return created;
    }

    private static CachedMac createPrototype(String secret) {
        try {
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
            Mac prototype = Mac.getInstance(ALGORITHM);
            prototype.init(keySpec);
            boolean cloneable = canClone(prototype);
            return new CachedMac(keySpec, cloneable ? prototype : null);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HmacSHA256 is unavailable", exception);
        }
    }

    private static boolean canClone(Mac prototype) {
        try {
            prototype.clone();
            return true;
        } catch (CloneNotSupportedException ignored) {
            return false;
        }
    }

    private record CachedMac(SecretKeySpec keySpec, Mac prototype) {

        private Mac acquire() {
            if (prototype != null) {
                try {
                    return (Mac) prototype.clone();
                } catch (CloneNotSupportedException ignored) {
                    // Fall through to JCA lookup below.
                }
            }
            try {
                Mac mac = Mac.getInstance(ALGORITHM);
                mac.init(keySpec);
                return mac;
            } catch (GeneralSecurityException exception) {
                throw new IllegalStateException("HmacSHA256 is unavailable", exception);
            }
        }
    }
}
