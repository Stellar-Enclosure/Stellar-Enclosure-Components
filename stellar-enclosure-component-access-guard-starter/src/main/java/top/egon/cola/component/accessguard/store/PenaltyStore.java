package top.egon.cola.component.accessguard.store;

import top.egon.cola.component.accessguard.common.exception.StoreOperationException;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

@FunctionalInterface
public interface PenaltyStore {

    Optional<PenaltyState> current(PenaltyKey key);

    default CompletionStage<Optional<PenaltyState>> currentAsync(PenaltyKey key) {
        try {
            return CompletableFuture.completedFuture(current(key));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    default PenaltyState recordViolation(
            PenaltyKey key,
            long threshold,
            Duration violationTtl,
            Duration penaltyTtl
    ) {
        throw new StoreOperationException("PENALTY_WRITE_UNSUPPORTED");
    }

    default CompletionStage<PenaltyState> recordViolationAsync(
            PenaltyKey key,
            long threshold,
            Duration violationTtl,
            Duration penaltyTtl
    ) {
        try {
            return CompletableFuture.completedFuture(recordViolation(key, threshold, violationTtl, penaltyTtl));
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
