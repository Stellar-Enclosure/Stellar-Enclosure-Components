package top.egon.cola.component.accessguard.store.local;

import top.egon.cola.component.accessguard.store.AllowListStore;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

public final class LocalAllowListStore implements AllowListStore {

    private final LocalListStoreSupport support;

    public LocalAllowListStore(Clock clock, int maxEntries) {
        this.support = new LocalListStoreSupport(clock, maxEntries);
    }

    @Override
    public boolean contains(String ruleId, String dataVersion, String keyHash) {
        return support.contains(ruleId, dataVersion, keyHash);
    }

    @Override
    public boolean containsEffective(String ruleId, String dataVersion, String keyHash, String clientIp) {
        return support.containsEffective(ruleId, dataVersion, keyHash, clientIp);
    }

    @Override
    public boolean matchesCidr(String ruleId, String dataVersion, String clientIp) {
        return support.matchesCidr(ruleId, dataVersion, clientIp);
    }

    @Override
    public void addCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        support.addCidr(ruleId, dataVersion, ipOrCidr, ttl);
    }

    @Override
    public void removeCidr(String ruleId, String dataVersion, String ipOrCidr) {
        support.removeCidr(ruleId, dataVersion, ipOrCidr);
    }

    @Override
    public void add(String ruleId, String dataVersion, String keyHash, Duration ttl) {
        support.add(ruleId, dataVersion, keyHash, ttl);
    }

    @Override
    public void remove(String ruleId, String dataVersion, String keyHash) {
        support.remove(ruleId, dataVersion, keyHash);
    }

    @Override
    public void replace(String ruleId, String dataVersion, Set<String> keyHashes, Duration ttl) {
        support.replace(ruleId, dataVersion, keyHashes, ttl);
    }

    @Override
    public int evictExpired() {
        return support.evictExpired();
    }

    @Override
    public int size() {
        return support.size();
    }
}
