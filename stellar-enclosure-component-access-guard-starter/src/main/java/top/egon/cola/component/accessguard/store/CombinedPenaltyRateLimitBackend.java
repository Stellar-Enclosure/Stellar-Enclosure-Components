package top.egon.cola.component.accessguard.store;

import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Optional combined backend that evaluates active PenaltyBox, acquires RateLimit quota,
 * and atomically records a penalty violation on rate-limit rejection in a single round-trip.
 */
public interface CombinedPenaltyRateLimitBackend {

    CombinedDecision evaluate(
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig penaltyConfig,
            AdmissionConfig.RateLimitConfig rateLimitConfig
    );

    default CompletionStage<CombinedDecision> evaluateAsync(
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig penaltyConfig,
            AdmissionConfig.RateLimitConfig rateLimitConfig
    ) {
        try {
            return CompletableFuture.completedFuture(evaluate(context, penaltyConfig, rateLimitConfig));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    record CombinedDecision(
            boolean allowed,
            GuardDecision decision,
            long remainingTokens,
            Duration retryAfter
    ) {
    }
}
