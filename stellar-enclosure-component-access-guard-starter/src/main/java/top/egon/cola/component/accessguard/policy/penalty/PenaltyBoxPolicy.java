package top.egon.cola.component.accessguard.policy.penalty;

import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;
import top.egon.cola.component.accessguard.store.PenaltyKey;
import top.egon.cola.component.accessguard.store.PenaltyState;
import top.egon.cola.component.accessguard.store.PenaltyStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class PenaltyBoxPolicy implements GuardPolicy {

    private final PenaltyStore store;
    private final Clock clock;

    public PenaltyBoxPolicy(PenaltyStore store) {
        this(store, Clock.systemUTC());
    }

    public PenaltyBoxPolicy(PenaltyStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public GuardPolicyType type() {
        return GuardPolicyType.PENALTY_BOX;
    }

    @Override
    public PolicyResult evaluate(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.PenaltyBoxConfig config = admission.penaltyBox();
        if (!config.enabled()) {
            return PolicyResult.pass();
        }
        return store.current(new PenaltyKey(context.ruleId(), context.stateVersion(), context.keyHash()))
                .filter(PenaltyState::active)
                .map(state -> PolicyResult.reject(GuardDecision.PENALTY_ACTIVE, remaining(state), -1L))
                .orElseGet(PolicyResult::pass);
    }

    @Override
    public CompletionStage<PolicyResult> evaluateAsync(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.PenaltyBoxConfig config = admission.penaltyBox();
        if (!config.enabled()) {
            return CompletableFuture.completedFuture(PolicyResult.pass());
        }
        return store.currentAsync(new PenaltyKey(context.ruleId(), context.stateVersion(), context.keyHash()))
                .thenApply(optional -> optional
                        .filter(PenaltyState::active)
                        .map(state -> PolicyResult.reject(GuardDecision.PENALTY_ACTIVE, remaining(state), -1L))
                        .orElseGet(PolicyResult::pass));
    }

    private Duration remaining(PenaltyState state) {
        Instant expiresAt = state.penaltyExpiresAt();
        if (expiresAt == null) {
            return Duration.ZERO;
        }
        Duration diff = Duration.between(clock.instant(), expiresAt);
        return diff.isNegative() ? Duration.ZERO : diff;
    }
}
