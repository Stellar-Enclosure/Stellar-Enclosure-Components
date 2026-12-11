package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RedissonClient;
import top.egon.cola.component.accessguard.store.AllowListStore;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class RedissonAllowListStore implements AllowListStore, AutoCloseable {

    private final RedissonListStoreSupport support;
    private final AccessGuardRedisKeyFactory keyFactory;

    public RedissonAllowListStore(RedissonClient client, AccessGuardRedisKeyFactory keyFactory) {
        this(client, keyFactory, true, 500_000, Duration.ofSeconds(60), Duration.ofSeconds(15), 10_000);
    }

    public RedissonAllowListStore(
            RedissonClient client,
            AccessGuardRedisKeyFactory keyFactory,
            boolean mirrorEnabled,
            int mirrorMaxEntries,
            Duration mirrorSyncInterval,
            Duration l1CacheTtl,
            int l1CacheMaxEntries
    ) {
        this.keyFactory = Objects.requireNonNull(keyFactory, "keyFactory");
        this.support = new RedissonListStoreSupport(
                client,
                keyFactory.listInvalidationTopic(),
                mirrorEnabled,
                mirrorMaxEntries,
                mirrorSyncInterval,
                l1CacheTtl,
                l1CacheMaxEntries);
    }

    @Override
    public boolean contains(String ruleId, String dataVersion, String keyHash) {
        return support.contains(keyFactory.allowList(ruleId, dataVersion), keyHash);
    }

    @Override
    public CompletionStage<Boolean> containsAsync(String ruleId, String dataVersion, String keyHash) {
        return support.containsAsync(keyFactory.allowList(ruleId, dataVersion), keyHash);
    }

    @Override
    public boolean containsEffective(String ruleId, String dataVersion, String keyHash, String clientIp) {
        if (clientIp != null && !clientIp.isBlank()) {
            if (matchesCidr(GLOBAL_RULE_ID, dataVersion, clientIp)
                    || matchesCidr(ruleId, dataVersion, clientIp)) {
                return true;
            }
        }
        if (contains(ruleId, dataVersion, keyHash)) {
            return true;
        }
        return !GLOBAL_RULE_ID.equals(ruleId) && contains(GLOBAL_RULE_ID, dataVersion, keyHash);
    }

    @Override
    public CompletionStage<Boolean> containsEffectiveAsync(
            String ruleId,
            String dataVersion,
            String keyHash,
            String clientIp
    ) {
        if (clientIp != null && !clientIp.isBlank()) {
            if (matchesCidr(GLOBAL_RULE_ID, dataVersion, clientIp)
                    || matchesCidr(ruleId, dataVersion, clientIp)) {
                return CompletableFuture.completedFuture(true);
            }
        }
        return containsAsync(ruleId, dataVersion, keyHash).thenCompose(hit -> {
            if (Boolean.TRUE.equals(hit) || GLOBAL_RULE_ID.equals(ruleId)) {
                return CompletableFuture.completedFuture(Boolean.TRUE.equals(hit));
            }
            return containsAsync(GLOBAL_RULE_ID, dataVersion, keyHash);
        });
    }

    @Override
    public boolean matchesCidr(String ruleId, String dataVersion, String clientIp) {
        return support.matchesCidr(keyFactory.allowListCidr(ruleId, dataVersion), clientIp);
    }

    @Override
    public void addCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        support.addCidr(keyFactory.allowListCidr(ruleId, dataVersion), ipOrCidr, ttl);
    }

    @Override
    public void removeCidr(String ruleId, String dataVersion, String ipOrCidr) {
        support.removeCidr(keyFactory.allowListCidr(ruleId, dataVersion), ipOrCidr);
    }

    @Override
    public void add(String ruleId, String dataVersion, String keyHash, Duration ttl) {
        support.add(keyFactory.allowList(ruleId, dataVersion), keyHash, ttl);
    }

    @Override
    public void remove(String ruleId, String dataVersion, String keyHash) {
        support.remove(keyFactory.allowList(ruleId, dataVersion), keyHash);
    }

    @Override
    public void replace(String ruleId, String dataVersion, Set<String> keyHashes, Duration ttl) {
        support.replace(keyFactory.allowList(ruleId, dataVersion), keyHashes, ttl);
    }

    @Override
    public void close() {
        support.close();
    }
}
