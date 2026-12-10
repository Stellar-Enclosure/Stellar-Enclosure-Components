package top.egon.cola.component.accessguard.store;

import top.egon.cola.component.accessguard.common.exception.StoreOperationException;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

@FunctionalInterface
public interface AllowListStore {

    String GLOBAL_RULE_ID = "__global__";

    boolean contains(String ruleId, String dataVersion, String keyHash);

    default CompletionStage<Boolean> containsAsync(String ruleId, String dataVersion, String keyHash) {
        try {
            return CompletableFuture.completedFuture(contains(ruleId, dataVersion, keyHash));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    default boolean matchesCidr(String ruleId, String dataVersion, String clientIp) {
        return false;
    }

    default boolean containsEffective(String ruleId, String dataVersion, String keyHash, String clientIp) {
        return contains(ruleId, dataVersion, keyHash);
    }

    default CompletionStage<Boolean> containsEffectiveAsync(
            String ruleId,
            String dataVersion,
            String keyHash,
            String clientIp
    ) {
        return containsAsync(ruleId, dataVersion, keyHash);
    }

    default void addCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        throw new StoreOperationException("ALLOW_LIST_CIDR_UNSUPPORTED");
    }

    default void removeCidr(String ruleId, String dataVersion, String ipOrCidr) {
        throw new StoreOperationException("ALLOW_LIST_CIDR_UNSUPPORTED");
    }

    default void add(String ruleId, String dataVersion, String keyHash, Duration ttl) {
        throw new StoreOperationException("ALLOW_LIST_WRITE_UNSUPPORTED");
    }

    default void remove(String ruleId, String dataVersion, String keyHash) {
        throw new StoreOperationException("ALLOW_LIST_WRITE_UNSUPPORTED");
    }

    default void replace(String ruleId, String dataVersion, Set<String> keyHashes, Duration ttl) {
        throw new StoreOperationException("ALLOW_LIST_WRITE_UNSUPPORTED");
    }

    default int evictExpired() {
        return 0;
    }

    default int size() {
        return 0;
    }
}
