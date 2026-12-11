package top.egon.cola.component.accessguard.core.plan;

import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.store.CidrRadixTrie;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public record AdmissionConfig(
        DenyListConfig denyList,
        AllowListConfig allowList
) {

    public AdmissionConfig {
        denyList = Objects.requireNonNull(denyList, "denyList");
        allowList = Objects.requireNonNull(allowList, "allowList");
    }

    public record DenyListConfig(
            boolean enabled,
            String dataVersion,
            Set<String> staticKeys,
            CidrRadixTrie staticCidrs
    ) {

        public DenyListConfig {
            dataVersion = requireVersion(dataVersion);
            staticKeys = staticKeys == null ? Set.of() : Set.copyOf(staticKeys);
            staticCidrs = staticCidrs == null ? CidrRadixTrie.EMPTY : staticCidrs;
        }

        public DenyListConfig(boolean enabled, String dataVersion, List<String> staticKeys, List<String> staticCidrs) {
            this(enabled, dataVersion, normalizeSet(staticKeys), buildTrie(staticCidrs));
        }

        public DenyListConfig(boolean enabled, String dataVersion) {
            this(enabled, dataVersion, Set.of(), CidrRadixTrie.EMPTY);
        }

        public DenyListConfig(boolean enabled) {
            this(enabled, "v1", Set.of(), CidrRadixTrie.EMPTY);
        }

        public boolean matchesStatic(String keyHash, String rawSubject, String clientIp) {
            if (!staticKeys.isEmpty()) {
                if (keyHash != null && staticKeys.contains(keyHash)) {
                    return true;
                }
                if (rawSubject != null && staticKeys.contains(rawSubject)) {
                    return true;
                }
            }
            return clientIp != null && !clientIp.isBlank() && !staticCidrs.isEmpty()
                    && staticCidrs.matches(clientIp, java.time.Instant.now());
        }
    }

    public record AllowListConfig(
            boolean enabled,
            AllowListMode mode,
            String dataVersion,
            Set<String> staticKeys,
            CidrRadixTrie staticCidrs
    ) {

        public AllowListConfig {
            mode = Objects.requireNonNull(mode, "mode");
            dataVersion = requireVersion(dataVersion);
            staticKeys = staticKeys == null ? Set.of() : Set.copyOf(staticKeys);
            staticCidrs = staticCidrs == null ? CidrRadixTrie.EMPTY : staticCidrs;
        }

        public AllowListConfig(boolean enabled, AllowListMode mode, String dataVersion,
                               List<String> staticKeys, List<String> staticCidrs) {
            this(enabled, mode, dataVersion, normalizeSet(staticKeys), buildTrie(staticCidrs));
        }

        public AllowListConfig(boolean enabled, AllowListMode mode, String dataVersion) {
            this(enabled, mode, dataVersion, Set.of(), CidrRadixTrie.EMPTY);
        }

        public AllowListConfig(boolean enabled, AllowListMode mode) {
            this(enabled, mode, "v1", Set.of(), CidrRadixTrie.EMPTY);
        }

        public boolean matchesStatic(String keyHash, String rawSubject, String clientIp) {
            if (!staticKeys.isEmpty()) {
                if (keyHash != null && staticKeys.contains(keyHash)) {
                    return true;
                }
                if (rawSubject != null && staticKeys.contains(rawSubject)) {
                    return true;
                }
            }
            return clientIp != null && !clientIp.isBlank() && !staticCidrs.isEmpty()
                    && staticCidrs.matches(clientIp, java.time.Instant.now());
        }
    }

    private static Set<String> normalizeSet(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(String::trim)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static CidrRadixTrie buildTrie(List<String> cidrs) {
        if (cidrs == null || cidrs.isEmpty()) {
            return CidrRadixTrie.EMPTY;
        }
        java.util.Map<String, java.time.Instant> entries = new java.util.LinkedHashMap<>();
        for (String cidr : cidrs) {
            if (cidr != null && !cidr.isBlank()) {
                entries.put(CidrRadixTrie.normalizeCidr(cidr.trim()), java.time.Instant.MAX);
            }
        }
        return CidrRadixTrie.fromEntries(entries, java.time.Instant.now());
    }

    private static String requireVersion(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("dataVersion must not be blank");
        }
        return value.trim();
    }
}
