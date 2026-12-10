package top.egon.cola.component.accessguard.store;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

@FunctionalInterface
public interface RateLimitBackend {

    RateLimitDecision acquire(RateLimitRequest request);

    default CompletionStage<RateLimitDecision> acquireAsync(RateLimitRequest request) {
        try {
            return CompletableFuture.completedFuture(acquire(request));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    default int evictExpired() {
        return 0;
    }

    default int size() {
        return 0;
    }
}
