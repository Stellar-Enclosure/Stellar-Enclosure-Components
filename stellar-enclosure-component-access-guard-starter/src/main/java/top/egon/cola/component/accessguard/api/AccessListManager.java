package top.egon.cola.component.accessguard.api;

import top.egon.cola.component.accessguard.key.GuardKeyPart;
import top.egon.cola.component.accessguard.store.DenyListStore;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * High-level business management facade for DenyList and AllowList.
 * Automatically applies the exact canonicalization, escaping, and HMAC-SHA-256 hashing used at runtime,
 * plus IP/CIDR subnet management and global-scope operations.
 */
public interface AccessListManager {

    String GLOBAL_SCOPE = DenyListStore.GLOBAL_RULE_ID;

    String hashParts(List<GuardKeyPart> parts);

    String hashMap(Map<String, Object> keyParts);

    void addDeny(String ruleId, String dataVersion, Map<String, Object> keyParts, Duration ttl);

    void removeDeny(String ruleId, String dataVersion, Map<String, Object> keyParts);

    boolean isDenied(String ruleId, String dataVersion, Map<String, Object> keyParts);

    void replaceDeny(String ruleId, String dataVersion, Collection<Map<String, Object>> batch, Duration ttl);

    void addDenyCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl);

    void removeDenyCidr(String ruleId, String dataVersion, String ipOrCidr);

    void addAllow(String ruleId, String dataVersion, Map<String, Object> keyParts, Duration ttl);

    void removeAllow(String ruleId, String dataVersion, Map<String, Object> keyParts);

    boolean isAllowed(String ruleId, String dataVersion, Map<String, Object> keyParts);

    void replaceAllow(String ruleId, String dataVersion, Collection<Map<String, Object>> batch, Duration ttl);

    void addAllowCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl);

    void removeAllowCidr(String ruleId, String dataVersion, String ipOrCidr);
}
