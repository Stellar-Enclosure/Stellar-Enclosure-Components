package top.egon.cola.component.accessguard.adapter.programmatic;

import top.egon.cola.component.accessguard.api.AccessListManager;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.key.CompositeGuardKeyResolver;
import top.egon.cola.component.accessguard.key.GuardKeyPart;
import top.egon.cola.component.accessguard.key.KeyHasher;
import top.egon.cola.component.accessguard.store.AllowListStore;
import top.egon.cola.component.accessguard.store.DenyListStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class DefaultAccessListManager implements AccessListManager {

    private final DenyListStore denyListStore;
    private final AllowListStore allowListStore;
    private final KeyHasher keyHasher;
    private final AccessGuardProperties properties;

    public DefaultAccessListManager(
            DenyListStore denyListStore,
            AllowListStore allowListStore,
            KeyHasher keyHasher,
            AccessGuardProperties properties
    ) {
        this.denyListStore = Objects.requireNonNull(denyListStore, "denyListStore");
        this.allowListStore = Objects.requireNonNull(allowListStore, "allowListStore");
        this.keyHasher = Objects.requireNonNull(keyHasher, "keyHasher");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public String hashParts(List<GuardKeyPart> parts) {
        Objects.requireNonNull(parts, "parts");
        List<GuardKeyPart> ordered = new ArrayList<>(parts);
        ordered.sort(Comparator.comparingInt(GuardKeyPart::order));
        String normalized = CompositeGuardKeyResolver.normalizeParts(
                ordered, properties.getKey().getMaxPartLength());
        return keyHasher.hash(normalized, properties.getKey().getHmacSecret());
    }

    @Override
    public String hashMap(Map<String, Object> keyParts) {
        Objects.requireNonNull(keyParts, "keyParts");
        List<GuardKeyPart> parts = new ArrayList<>(keyParts.size());
        int order = 0;
        for (Map.Entry<String, Object> entry : keyParts.entrySet()) {
            parts.add(new GuardKeyPart(entry.getKey(), String.valueOf(entry.getValue()), order++));
        }
        return hashParts(parts);
    }

    @Override
    public void addDeny(String ruleId, String dataVersion, Map<String, Object> keyParts, Duration ttl) {
        denyListStore.add(ruleId, dataVersion, hashMap(keyParts), ttl);
    }

    @Override
    public void removeDeny(String ruleId, String dataVersion, Map<String, Object> keyParts) {
        denyListStore.remove(ruleId, dataVersion, hashMap(keyParts));
    }

    @Override
    public boolean isDenied(String ruleId, String dataVersion, Map<String, Object> keyParts) {
        return denyListStore.contains(ruleId, dataVersion, hashMap(keyParts));
    }

    @Override
    public void replaceDeny(String ruleId, String dataVersion, Collection<Map<String, Object>> batch, Duration ttl) {
        denyListStore.replace(ruleId, dataVersion, hashAll(batch), ttl);
    }

    @Override
    public void addDenyCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        denyListStore.addCidr(ruleId, dataVersion, ipOrCidr, ttl);
    }

    @Override
    public void removeDenyCidr(String ruleId, String dataVersion, String ipOrCidr) {
        denyListStore.removeCidr(ruleId, dataVersion, ipOrCidr);
    }

    @Override
    public void addAllow(String ruleId, String dataVersion, Map<String, Object> keyParts, Duration ttl) {
        allowListStore.add(ruleId, dataVersion, hashMap(keyParts), ttl);
    }

    @Override
    public void removeAllow(String ruleId, String dataVersion, Map<String, Object> keyParts) {
        allowListStore.remove(ruleId, dataVersion, hashMap(keyParts));
    }

    @Override
    public boolean isAllowed(String ruleId, String dataVersion, Map<String, Object> keyParts) {
        return allowListStore.contains(ruleId, dataVersion, hashMap(keyParts));
    }

    @Override
    public void replaceAllow(String ruleId, String dataVersion, Collection<Map<String, Object>> batch, Duration ttl) {
        allowListStore.replace(ruleId, dataVersion, hashAll(batch), ttl);
    }

    @Override
    public void addAllowCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        allowListStore.addCidr(ruleId, dataVersion, ipOrCidr, ttl);
    }

    @Override
    public void removeAllowCidr(String ruleId, String dataVersion, String ipOrCidr) {
        allowListStore.removeCidr(ruleId, dataVersion, ipOrCidr);
    }

    private Set<String> hashAll(Collection<Map<String, Object>> batch) {
        Objects.requireNonNull(batch, "batch");
        Set<String> hashes = new LinkedHashSet<>(batch.size());
        for (Map<String, Object> item : batch) {
            hashes.add(hashMap(item));
        }
        return hashes;
    }
}
