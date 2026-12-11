package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicyResolver;
import top.egon.cola.component.accessguard.core.failure.FailureResolution;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.key.GuardKeyPart;
import top.egon.cola.component.accessguard.key.GuardKeyResolution;
import top.egon.cola.component.accessguard.key.GuardKeyResolver;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Resolves one immutable plan snapshot and evaluates allow-list, emergency-block, and deny-list policies.
 */
public final class GuardAdmissionPipeline {

    private static final List<GuardPolicyType> BUILT_IN_POLICY_TYPES =
            GuardPolicyType.canonicalOrder();

    private final GuardPlanResolver planResolver;
    private final GuardKeyResolver keyResolver;
    private final List<GuardPolicy> policies;
    private final FailurePolicyResolver failurePolicyResolver;
    private final BooleanSupplier globalEnabledSupplier;
    private final LongSupplier ticker;
    private final String storage;
    private final String engine;

    public GuardAdmissionPipeline(
            GuardPlanResolver planResolver,
            GuardKeyResolver keyResolver,
            List<GuardPolicy> policies,
            FailurePolicyResolver failurePolicyResolver,
            LongSupplier ticker,
            String storage,
            String engine
    ) {
        this(planResolver, keyResolver, policies, failurePolicyResolver, () -> true, ticker, storage, engine);
    }

    public GuardAdmissionPipeline(
            GuardPlanResolver planResolver,
            GuardKeyResolver keyResolver,
            List<GuardPolicy> policies,
            FailurePolicyResolver failurePolicyResolver,
            BooleanSupplier globalEnabledSupplier,
            LongSupplier ticker,
            String storage,
            String engine
    ) {
        this.planResolver = Objects.requireNonNull(planResolver, "planResolver");
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
        this.policies = validatePolicies(policies);
        this.failurePolicyResolver = Objects.requireNonNull(failurePolicyResolver, "failurePolicyResolver");
        this.globalEnabledSupplier = Objects.requireNonNull(globalEnabledSupplier, "globalEnabledSupplier");
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.storage = requireText(storage, "storage");
        this.engine = requireText(engine, "engine");
    }

    public GuardAdmission evaluate(GuardInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        long startedAt = ticker.getAsLong();
        if (!globalEnabledSupplier.getAsBoolean()) {
            return globalBypassAdmission(invocation.ruleId(), startedAt);
        }
        GuardPlanSnapshot snapshot;
        try {
            snapshot = Objects.requireNonNull(
                    planResolver.resolve(invocation.ruleId()), "resolved plan snapshot");
        } catch (RuntimeException exception) {
            return planResolutionFailure(invocation.ruleId(), startedAt);
        }

        GuardPlan plan = snapshot.plan();
        if (!plan.enabled() || plan.execution().mode() == GuardMode.DISABLED) {
            return disabledAdmission(invocation.ruleId(), snapshot, startedAt);
        }

        GuardKeyResolution keyResolution;
        try {
            keyResolution = keyResolver.resolve(invocation, plan.key());
        } catch (RuntimeException exception) {
            return admission(
                    applyMode(resolveKeyFailure(invocation.ruleId(), snapshot, exception, startedAt), plan),
                    snapshot, startedAt, null, null);
        }

        String clientIp = extractClientIp(keyResolution);
        String rawSubject = extractRawSubject(keyResolution);
        GuardContext context = GuardContext.forPolicy(
                invocation.ruleId(),
                snapshot.version(),
                plan.stateVersion(),
                keyResolution.keyHash(),
                clientIp,
                rawSubject);
        GuardExecutionState state = GuardExecutionState.initial(snapshot, context);

        for (GuardPolicy policy : policies) {
            GuardPolicyType policyType = policy.type();
            if (policyType == GuardPolicyType.DENY_LIST
                    && plan.execution().emergencyBlockAll()
                    && !state.bypassedPolicies().contains(GuardPolicyType.DENY_LIST)) {
                GuardOutcome emergency = new GuardOutcome(
                        GuardOutcomeType.REJECTED,
                        GuardDecision.EMERGENCY_BLOCKED,
                        GuardResolution.THROWN,
                        invocation.ruleId(),
                        "emergency-block",
                        snapshot.version(),
                        storage,
                        engine,
                        elapsed(startedAt),
                        Duration.ZERO,
                        null);
                return admission(applyMode(emergency, plan), snapshot, startedAt, keyResolution.keyHash(), clientIp);
            }
            if (state.bypassedPolicies().contains(policyType)) {
                continue;
            }
            PolicyResult result;
            try {
                result = policy.evaluate(state.context(), plan.admission());
            } catch (StoreOperationException exception) {
                FailureResolution resolution = resolveStoreFailure(policyType, plan);
                GuardOutcome terminal = terminalFailureOutcome(
                        invocation.ruleId(), snapshot, policyType, resolution, startedAt);
                if (terminal != null) {
                    return admission(applyMode(terminal, plan), snapshot, startedAt, keyResolution.keyHash(), clientIp);
                }
                continue;
            }
            state = state.withBypassedPolicies(result.bypassedPolicies());
            if (!result.allowed()) {
                GuardOutcome rejected = new GuardOutcome(
                        GuardOutcomeType.REJECTED,
                        result.decision(),
                        GuardResolution.THROWN,
                        invocation.ruleId(),
                        policyType.id(),
                        snapshot.version(),
                        storage,
                        engine,
                        elapsed(startedAt),
                        result.retryAfter(),
                        null);
                return admission(applyMode(rejected, plan), snapshot, startedAt, keyResolution.keyHash(), clientIp);
            }
        }

        return admission(
                new GuardOutcome(
                        GuardOutcomeType.ALLOWED,
                        GuardDecision.PASS,
                        GuardResolution.NONE,
                        invocation.ruleId(),
                        "",
                        snapshot.version(),
                        storage,
                        engine,
                        elapsed(startedAt),
                        Duration.ZERO,
                        null),
                snapshot, startedAt, keyResolution.keyHash(), clientIp);
    }

    public CompletionStage<GuardAdmission> evaluateAsync(GuardInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        long startedAt = ticker.getAsLong();
        if (!globalEnabledSupplier.getAsBoolean()) {
            return CompletableFuture.completedFuture(globalBypassAdmission(invocation.ruleId(), startedAt));
        }
        GuardPlanSnapshot snapshot;
        try {
            snapshot = Objects.requireNonNull(
                    planResolver.resolve(invocation.ruleId()), "resolved plan snapshot");
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(planResolutionFailure(invocation.ruleId(), startedAt));
        }

        GuardPlan plan = snapshot.plan();
        if (!plan.enabled() || plan.execution().mode() == GuardMode.DISABLED) {
            return CompletableFuture.completedFuture(disabledAdmission(invocation.ruleId(), snapshot, startedAt));
        }

        GuardKeyResolution keyResolution;
        try {
            keyResolution = keyResolver.resolve(invocation, plan.key());
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(admission(
                    applyMode(resolveKeyFailure(invocation.ruleId(), snapshot, exception, startedAt), plan),
                    snapshot, startedAt, null, null));
        }

        String clientIp = extractClientIp(keyResolution);
        String rawSubject = extractRawSubject(keyResolution);
        GuardContext context = GuardContext.forPolicy(
                invocation.ruleId(),
                snapshot.version(),
                plan.stateVersion(),
                keyResolution.keyHash(),
                clientIp,
                rawSubject);
        GuardExecutionState state = GuardExecutionState.initial(snapshot, context);
        return evaluatePoliciesAsync(invocation.ruleId(), snapshot, state, 0, startedAt, keyResolution.keyHash(), clientIp);
    }

    private CompletionStage<GuardAdmission> evaluatePoliciesAsync(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            int index,
            long startedAt,
            String keyHash,
            String clientIp
    ) {
        GuardPlan plan = snapshot.plan();
        if (index >= policies.size()) {
            return CompletableFuture.completedFuture(admission(
                    new GuardOutcome(
                            GuardOutcomeType.ALLOWED,
                            GuardDecision.PASS,
                            GuardResolution.NONE,
                            ruleId,
                            "",
                            snapshot.version(),
                            storage,
                            engine,
                            elapsed(startedAt),
                            Duration.ZERO,
                            null),
                    snapshot, startedAt, keyHash, clientIp));
        }

        GuardPolicy policy = policies.get(index);
        GuardPolicyType policyType = policy.type();
        if (policyType == GuardPolicyType.DENY_LIST
                && plan.execution().emergencyBlockAll()
                && !state.bypassedPolicies().contains(GuardPolicyType.DENY_LIST)) {
            GuardOutcome emergency = new GuardOutcome(
                    GuardOutcomeType.REJECTED,
                    GuardDecision.EMERGENCY_BLOCKED,
                    GuardResolution.THROWN,
                    ruleId,
                    "emergency-block",
                    snapshot.version(),
                    storage,
                    engine,
                    elapsed(startedAt),
                    Duration.ZERO,
                    null);
            return CompletableFuture.completedFuture(
                    admission(applyMode(emergency, plan), snapshot, startedAt, keyHash, clientIp));
        }
        if (state.bypassedPolicies().contains(policyType)) {
            return evaluatePoliciesAsync(ruleId, snapshot, state, index + 1, startedAt, keyHash, clientIp);
        }

        CompletionStage<PolicyResult> stage;
        try {
            stage = policy.evaluateAsync(state.context(), plan.admission());
        } catch (StoreOperationException exception) {
            stage = CompletableFuture.failedFuture(exception);
        }

        return stage.handle((result, throwable) -> {
            if (throwable == null) {
                GuardExecutionState next = state.withBypassedPolicies(result.bypassedPolicies());
                if (!result.allowed()) {
                    GuardOutcome rejected = new GuardOutcome(
                            GuardOutcomeType.REJECTED,
                            result.decision(),
                            GuardResolution.THROWN,
                            ruleId,
                            policyType.id(),
                            snapshot.version(),
                            storage,
                            engine,
                            elapsed(startedAt),
                            result.retryAfter(),
                            null);
                    return CompletableFuture.completedFuture(
                            admission(applyMode(rejected, plan), snapshot, startedAt, keyHash, clientIp));
                }
                return evaluatePoliciesAsync(ruleId, snapshot, next, index + 1, startedAt, keyHash, clientIp);
            }
            Throwable cause = unwrap(throwable);
            if (!(cause instanceof StoreOperationException)) {
                return CompletableFuture.<GuardAdmission>failedFuture(cause);
            }
            FailureResolution resolution = resolveStoreFailure(policyType, plan);
            GuardOutcome terminal = terminalFailureOutcome(ruleId, snapshot, policyType, resolution, startedAt);
            if (terminal != null) {
                return CompletableFuture.completedFuture(
                        admission(applyMode(terminal, plan), snapshot, startedAt, keyHash, clientIp));
            }
            return evaluatePoliciesAsync(ruleId, snapshot, state, index + 1, startedAt, keyHash, clientIp);
        }).thenCompose(next -> next);
    }

    private GuardOutcome applyMode(GuardOutcome outcome, GuardPlan plan) {
        if (plan.execution().mode() == GuardMode.OBSERVE_ONLY
                && outcome.type() == GuardOutcomeType.REJECTED) {
            return new GuardOutcome(
                    GuardOutcomeType.ALLOWED,
                    outcome.decision(),
                    GuardResolution.SHADOW_OBSERVED,
                    outcome.ruleId(),
                    outcome.policy(),
                    outcome.planVersion(),
                    outcome.storage(),
                    outcome.engine(),
                    outcome.elapsed(),
                    outcome.retryAfter(),
                    outcome.failure());
        }
        return outcome;
    }

    private GuardAdmission globalBypassAdmission(String ruleId, long startedAt) {
        GuardOutcome outcome = new GuardOutcome(
                GuardOutcomeType.ALLOWED,
                GuardDecision.PASS,
                GuardResolution.NONE,
                ruleId,
                "",
                0L,
                storage,
                engine,
                elapsed(startedAt),
                Duration.ZERO,
                null);
        return new GuardAdmission(
                outcome,
                new ExecutionConfig(GuardMode.DISABLED, false),
                new ObservabilityConfig(false, false, false, false, false, false, 0.0d),
                startedAt);
    }

    private GuardAdmission planResolutionFailure(String ruleId, long startedAt) {
        GuardOutcome outcome = new GuardOutcome(
                GuardOutcomeType.FAILED,
                GuardDecision.CONFIG_FAILED,
                GuardResolution.THROWN,
                ruleId,
                "config",
                0L,
                storage,
                engine,
                elapsed(startedAt),
                Duration.ZERO,
                new GuardFailure("CONFIG", "PLAN_RESOLUTION_FAILED"));
        return new GuardAdmission(outcome, ExecutionConfig.defaults(), ObservabilityConfig.defaults(), startedAt);
    }

    private GuardAdmission disabledAdmission(String ruleId, GuardPlanSnapshot snapshot, long startedAt) {
        GuardOutcome outcome = new GuardOutcome(
                GuardOutcomeType.ALLOWED,
                GuardDecision.PASS,
                GuardResolution.NONE,
                ruleId,
                "",
                snapshot.version(),
                storage,
                engine,
                elapsed(startedAt),
                Duration.ZERO,
                null);
        return admission(outcome, snapshot, startedAt, null, null);
    }

    private GuardOutcome resolveKeyFailure(
            String ruleId,
            GuardPlanSnapshot snapshot,
            RuntimeException exception,
            long startedAt
    ) {
        String code = exception instanceof GuardKeyResolutionException keyException
                ? keyException.getStatus()
                : "KEY_RESOLUTION_FAILED";
        GuardFailure guardFailure = new GuardFailure("KEY_RESOLUTION", code);
        FailureResolution resolution = failurePolicyResolver.resolve(
                FailurePoint.KEY_RESOLUTION, snapshot.plan().failurePolicies(), guardFailure, null);
        if (resolution.policy() == top.egon.cola.component.accessguard.core.failure.FailurePolicy.FAIL_OPEN) {
            return new GuardOutcome(
                    GuardOutcomeType.ALLOWED,
                    GuardDecision.KEY_RESOLUTION_FAILED,
                    GuardResolution.FAIL_OPEN,
                    ruleId,
                    "key",
                    snapshot.version(),
                    storage,
                    engine,
                    elapsed(startedAt),
                    Duration.ZERO,
                    new GuardFailure("KEY_RESOLUTION", code));
        }
        return new GuardOutcome(
                GuardOutcomeType.FAILED,
                GuardDecision.KEY_RESOLUTION_FAILED,
                GuardResolution.THROWN,
                ruleId,
                "key",
                snapshot.version(),
                storage,
                engine,
                elapsed(startedAt),
                Duration.ZERO,
                new GuardFailure("KEY_RESOLUTION", code));
    }

    private FailureResolution resolveStoreFailure(GuardPolicyType policyType, GuardPlan plan) {
        return failurePolicyResolver.resolve(
                policyType.failurePoint(),
                plan.failurePolicies(),
                new GuardFailure("STORE", "STORE_UNAVAILABLE"),
                null);
    }

    private GuardOutcome terminalFailureOutcome(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardPolicyType policyType,
            FailureResolution resolution,
            long startedAt
    ) {
        if (resolution.policy() == top.egon.cola.component.accessguard.core.failure.FailurePolicy.FAIL_OPEN) {
            return null;
        }
        return new GuardOutcome(
                GuardOutcomeType.FAILED,
                GuardDecision.STORE_FAILED,
                GuardResolution.THROWN,
                ruleId,
                policyType.id(),
                snapshot.version(),
                storage,
                engine,
                elapsed(startedAt),
                Duration.ZERO,
                new GuardFailure(policyType.failurePoint().name(), "STORE_UNAVAILABLE"));
    }

    private GuardAdmission admission(
            GuardOutcome outcome,
            GuardPlanSnapshot snapshot,
            long startedAt,
            String keyHash,
            String clientIp
    ) {
        GuardPlan plan = snapshot.plan();
        return new GuardAdmission(outcome, plan.execution(), plan.observability(), startedAt, keyHash, clientIp);
    }

    private Duration elapsed(long startedAt) {
        return Duration.ofNanos(Math.max(0L, ticker.getAsLong() - startedAt));
    }

    private static String extractClientIp(GuardKeyResolution keyResolution) {
        for (GuardKeyPart part : keyResolution.parts()) {
            if ("CLIENT_IP".equalsIgnoreCase(part.name()) && !part.value().isBlank()) {
                return part.value().trim();
            }
        }
        return null;
    }

    private static String extractRawSubject(GuardKeyResolution keyResolution) {
        if (keyResolution.parts().size() == 1) {
            return keyResolution.parts().get(0).value();
        }
        for (GuardKeyPart part : keyResolution.parts()) {
            if (!"CLIENT_IP".equalsIgnoreCase(part.name()) && !part.value().isBlank()) {
                return part.value().trim();
            }
        }
        return null;
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static List<GuardPolicy> validatePolicies(List<GuardPolicy> policies) {
        Objects.requireNonNull(policies, "policies");
        Map<GuardPolicyType, GuardPolicy> byType = new EnumMap<>(GuardPolicyType.class);
        for (GuardPolicy policy : policies) {
            Objects.requireNonNull(policy, "policy");
            GuardPolicyType type = Objects.requireNonNull(policy.type(), "policy type");
            if (byType.putIfAbsent(type, policy) != null) {
                throw new IllegalArgumentException("Duplicate guard policy: " + type);
            }
        }
        for (GuardPolicyType type : BUILT_IN_POLICY_TYPES) {
            if (!byType.containsKey(type)) {
                throw new IllegalArgumentException("Missing guard policy: " + type);
            }
        }
        return BUILT_IN_POLICY_TYPES.stream().map(byType::get).toList();
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.trim();
    }
}
