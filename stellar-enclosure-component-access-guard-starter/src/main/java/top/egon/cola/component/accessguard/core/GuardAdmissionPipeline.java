package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.core.failure.FailurePolicyResolver;
import top.egon.cola.component.accessguard.core.failure.FailureResolution;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.execution.RejectionMode;
import top.egon.cola.component.accessguard.execution.TimeLimitMode;
import top.egon.cola.component.accessguard.execution.TimeLimiterType;
import top.egon.cola.component.accessguard.key.GuardKeyPart;
import top.egon.cola.component.accessguard.key.GuardKeyResolution;
import top.egon.cola.component.accessguard.key.GuardKeyResolver;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;
import top.egon.cola.component.accessguard.policy.penalty.PenaltyService;
import top.egon.cola.component.accessguard.store.CombinedPenaltyRateLimitBackend;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Resolves one immutable plan snapshot and evaluates the typed admission policies.
 */
public final class GuardAdmissionPipeline {

    private static final List<GuardPolicyType> BUILT_IN_POLICY_TYPES =
            GuardPolicyType.canonicalOrder();

    private final GuardPlanResolver planResolver;
    private final GuardKeyResolver keyResolver;
    private final List<GuardPolicy> policies;
    private final Map<GuardPolicyType, GuardPolicy> localPolicies;
    private final FailurePolicyResolver failurePolicyResolver;
    private final PenaltyService penaltyService;
    private final PenaltyService localPenaltyService;
    private final CombinedPenaltyRateLimitBackend combinedBackend;
    private final LongSupplier ticker;
    private final String storage;
    private final String engine;

    public GuardAdmissionPipeline(
            GuardPlanResolver planResolver,
            GuardKeyResolver keyResolver,
            List<GuardPolicy> policies,
            Map<GuardPolicyType, GuardPolicy> localPolicies,
            FailurePolicyResolver failurePolicyResolver,
            PenaltyService penaltyService,
            LongSupplier ticker,
            String storage,
            String engine
    ) {
        this(planResolver, keyResolver, policies, localPolicies, failurePolicyResolver,
                penaltyService, null, null, ticker, storage, engine);
    }

    public GuardAdmissionPipeline(
            GuardPlanResolver planResolver,
            GuardKeyResolver keyResolver,
            List<GuardPolicy> policies,
            Map<GuardPolicyType, GuardPolicy> localPolicies,
            FailurePolicyResolver failurePolicyResolver,
            PenaltyService penaltyService,
            PenaltyService localPenaltyService,
            CombinedPenaltyRateLimitBackend combinedBackend,
            LongSupplier ticker,
            String storage,
            String engine
    ) {
        this.planResolver = Objects.requireNonNull(planResolver, "planResolver");
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
        this.policies = validatePolicies(policies);
        this.localPolicies = validateLocalPolicies(localPolicies);
        this.failurePolicyResolver = Objects.requireNonNull(failurePolicyResolver, "failurePolicyResolver");
        this.penaltyService = Objects.requireNonNull(penaltyService, "penaltyService");
        this.localPenaltyService = localPenaltyService;
        this.combinedBackend = combinedBackend;
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.storage = requireText(storage, "storage");
        this.engine = requireText(engine, "engine");
    }

    public GuardAdmission evaluate(GuardInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        long startedAt = ticker.getAsLong();
        GuardPlanSnapshot snapshot;
        try {
            snapshot = Objects.requireNonNull(
                    planResolver.resolve(invocation.ruleId()), "resolved plan snapshot");
        } catch (RuntimeException exception) {
            return planResolutionFailure(invocation.ruleId(), startedAt);
        }

        GuardPlan plan = snapshot.plan();
        if (!plan.enabled()) {
            return disabledAdmission(invocation.ruleId(), snapshot, startedAt);
        }

        GuardKeyResolution keyResolution;
        try {
            keyResolution = keyResolver.resolve(invocation, plan.key());
        } catch (RuntimeException exception) {
            return admission(
                    resolveKeyFailure(invocation.ruleId(), snapshot, exception, startedAt),
                    snapshot,
                    startedAt);
        }

        GuardContext context = GuardContext.forPolicy(
                invocation.ruleId(),
                snapshot.version(),
                plan.stateVersion(),
                keyResolution.keyHash(),
                extractClientIp(keyResolution));
        GuardExecutionState state = GuardExecutionState.initial(snapshot, context);
        long remainingTokens = -1L;

        for (int index = 0; index < policies.size(); index++) {
            GuardPolicy policy = policies.get(index);
            GuardPolicyType policyType = policy.type();
            if (state.bypassedPolicies().contains(policyType)) {
                continue;
            }
            if (canUseCombined(policyType, state, plan.admission())) {
                GuardAdmission combinedResult = evaluateCombinedSync(
                        invocation.ruleId(), snapshot, state, plan, startedAt);
                if (combinedResult != null) {
                    return combinedResult;
                }
                // Combined backend succeeded and allowed; skip remaining RATE_LIMIT policy.
                break;
            }

            PolicyResult result;
            try {
                result = policy.evaluate(state.context(), plan.admission());
            } catch (StoreOperationException exception) {
                FailureResolution resolution = resolveStoreFailure(policy, state.context(), plan);
                GuardOutcome terminal = terminalFailureOutcome(
                        invocation.ruleId(), snapshot, policyType, resolution, startedAt);
                if (terminal != null) {
                    if (resolution.policy() == FailurePolicy.LOCAL_FALLBACK
                            && policyType == GuardPolicyType.RATE_LIMIT
                            && resolution.localResult().decision() == GuardDecision.RATE_LIMITED) {
                        recordLocalPenaltyViolation(state.context(), plan.admission().penaltyBox());
                    }
                    return admission(terminal, snapshot, startedAt);
                }
                result = resolution.policy() == FailurePolicy.FAIL_OPEN
                        ? PolicyResult.pass()
                        : resolution.localResult();
                GuardResolution guardResolution = resolution.policy() == FailurePolicy.FAIL_OPEN
                        ? GuardResolution.FAIL_OPEN
                        : GuardResolution.LOCAL_FALLBACK;
                state = state.degraded(
                        GuardDecision.STORE_FAILED,
                        guardResolution,
                        policyType.id(),
                        resolution.failure());
            }
            if (result.remainingTokens() >= 0) {
                remainingTokens = result.remainingTokens();
            }
            if (!result.allowed()) {
                recordRateLimitViolation(policyType, result, state.context(), plan.admission().penaltyBox());
                return admission(
                        outcome(
                                GuardOutcomeType.REJECTED,
                                result.decision(),
                                GuardResolution.THROWN,
                                invocation.ruleId(),
                                policyType.id(),
                                snapshot.version(),
                                result.retryAfter(),
                                state.failure(),
                                startedAt,
                                remainingTokens),
                        snapshot,
                        startedAt);
            }
            state = state.withBypassedPolicies(result.bypassedPolicies());
        }
        return finishAllowedOrDegraded(invocation.ruleId(), snapshot, state, startedAt, remainingTokens);
    }

    public CompletionStage<GuardAdmission> evaluateAsync(GuardInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        long startedAt = ticker.getAsLong();
        GuardPlanSnapshot snapshot;
        try {
            snapshot = Objects.requireNonNull(
                    planResolver.resolve(invocation.ruleId()), "resolved plan snapshot");
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(planResolutionFailure(invocation.ruleId(), startedAt));
        }

        GuardPlan plan = snapshot.plan();
        if (!plan.enabled()) {
            return CompletableFuture.completedFuture(disabledAdmission(invocation.ruleId(), snapshot, startedAt));
        }

        GuardKeyResolution keyResolution;
        try {
            keyResolution = keyResolver.resolve(invocation, plan.key());
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(admission(
                    resolveKeyFailure(invocation.ruleId(), snapshot, exception, startedAt),
                    snapshot,
                    startedAt));
        }

        GuardContext context = GuardContext.forPolicy(
                invocation.ruleId(),
                snapshot.version(),
                plan.stateVersion(),
                keyResolution.keyHash(),
                extractClientIp(keyResolution));
        GuardExecutionState state = GuardExecutionState.initial(snapshot, context);
        return evaluatePolicyAtAsync(invocation.ruleId(), snapshot, plan, state, 0, -1L, startedAt);
    }

    private CompletionStage<GuardAdmission> evaluatePolicyAtAsync(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardPlan plan,
            GuardExecutionState state,
            int index,
            long remainingTokens,
            long startedAt
    ) {
        if (index >= policies.size()) {
            return CompletableFuture.completedFuture(
                    finishAllowedOrDegraded(ruleId, snapshot, state, startedAt, remainingTokens));
        }
        GuardPolicy policy = policies.get(index);
        GuardPolicyType policyType = policy.type();
        if (state.bypassedPolicies().contains(policyType)) {
            return evaluatePolicyAtAsync(ruleId, snapshot, plan, state, index + 1, remainingTokens, startedAt);
        }
        if (canUseCombined(policyType, state, plan.admission())) {
            return evaluateCombinedAsync(ruleId, snapshot, state, plan, startedAt);
        }
        return policy.evaluateAsync(state.context(), plan.admission())
                .handle((result, throwable) -> new AsyncStepOutcome(result, unwrap(throwable)))
                .thenCompose(step -> {
                    GuardExecutionState nextState = state;
                    PolicyResult result = step.result();
                    if (step.failure() != null) {
                        if (!(step.failure() instanceof StoreOperationException)) {
                            return CompletableFuture.failedFuture(step.failure());
                        }
                        FailureResolution resolution = resolveStoreFailure(policy, nextState.context(), plan);
                        GuardOutcome terminal = terminalFailureOutcome(
                                ruleId, snapshot, policyType, resolution, startedAt);
                        if (terminal != null) {
                            if (resolution.policy() == FailurePolicy.LOCAL_FALLBACK
                                    && policyType == GuardPolicyType.RATE_LIMIT
                                    && resolution.localResult().decision() == GuardDecision.RATE_LIMITED) {
                                recordLocalPenaltyViolation(nextState.context(), plan.admission().penaltyBox());
                            }
                            return CompletableFuture.completedFuture(admission(terminal, snapshot, startedAt));
                        }
                        result = resolution.policy() == FailurePolicy.FAIL_OPEN
                                ? PolicyResult.pass()
                                : resolution.localResult();
                        GuardResolution guardResolution = resolution.policy() == FailurePolicy.FAIL_OPEN
                                ? GuardResolution.FAIL_OPEN
                                : GuardResolution.LOCAL_FALLBACK;
                        nextState = nextState.degraded(
                                GuardDecision.STORE_FAILED,
                                guardResolution,
                                policyType.id(),
                                resolution.failure());
                    }
                    long nextRemaining = result.remainingTokens() >= 0 ? result.remainingTokens() : remainingTokens;
                    if (!result.allowed()) {
                        recordRateLimitViolation(policyType, result, nextState.context(), plan.admission().penaltyBox());
                        return CompletableFuture.completedFuture(admission(
                                outcome(
                                        GuardOutcomeType.REJECTED,
                                        result.decision(),
                                        GuardResolution.THROWN,
                                        ruleId,
                                        policyType.id(),
                                        snapshot.version(),
                                        result.retryAfter(),
                                        nextState.failure(),
                                        startedAt,
                                        nextRemaining),
                                snapshot,
                                startedAt));
                    }
                    nextState = nextState.withBypassedPolicies(result.bypassedPolicies());
                    return evaluatePolicyAtAsync(
                            ruleId, snapshot, plan, nextState, index + 1, nextRemaining, startedAt);
                });
    }

    private boolean canUseCombined(
            GuardPolicyType currentType,
            GuardExecutionState state,
            AdmissionConfig admission
    ) {
        return combinedBackend != null
                && currentType == GuardPolicyType.PENALTY_BOX
                && admission.penaltyBox().enabled()
                && admission.rateLimit().enabled()
                && !state.bypassedPolicies().contains(GuardPolicyType.RATE_LIMIT);
    }

    private GuardAdmission evaluateCombinedSync(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            GuardPlan plan,
            long startedAt
    ) {
        try {
            CombinedPenaltyRateLimitBackend.CombinedDecision decision = combinedBackend.evaluate(
                    state.context(), plan.admission().penaltyBox(), plan.admission().rateLimit());
            return interpretCombinedDecision(ruleId, snapshot, state, decision, startedAt);
        } catch (StoreOperationException exception) {
            return fallbackCombined(ruleId, snapshot, state, plan, startedAt);
        }
    }

    private CompletionStage<GuardAdmission> evaluateCombinedAsync(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            GuardPlan plan,
            long startedAt
    ) {
        return combinedBackend.evaluateAsync(
                        state.context(), plan.admission().penaltyBox(), plan.admission().rateLimit())
                .handle((decision, throwable) -> {
                    Throwable cause = unwrap(throwable);
                    if (cause == null) {
                        GuardAdmission terminal = interpretCombinedDecision(ruleId, snapshot, state, decision, startedAt);
                        return terminal != null
                                ? terminal
                                : finishAllowedOrDegraded(ruleId, snapshot, state, startedAt, decision.remainingTokens());
                    }
                    if (cause instanceof StoreOperationException) {
                        return fallbackCombined(ruleId, snapshot, state, plan, startedAt);
                    }
                    throw cause instanceof RuntimeException runtime ? runtime : new CompletionException(cause);
                });
    }

    private GuardAdmission interpretCombinedDecision(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            CombinedPenaltyRateLimitBackend.CombinedDecision decision,
            long startedAt
    ) {
        if (!decision.allowed()) {
            String policyId = decision.decision() == GuardDecision.PENALTY_ACTIVE
                    ? GuardPolicyType.PENALTY_BOX.id()
                    : GuardPolicyType.RATE_LIMIT.id();
            return admission(
                    outcome(
                            GuardOutcomeType.REJECTED,
                            decision.decision(),
                            GuardResolution.THROWN,
                            ruleId,
                            policyId,
                            snapshot.version(),
                            decision.retryAfter(),
                            state.failure(),
                            startedAt,
                            decision.remainingTokens()),
                    snapshot,
                    startedAt);
        }
        return finishAllowedOrDegraded(ruleId, snapshot, state, startedAt, decision.remainingTokens());
    }

    private GuardAdmission fallbackCombined(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            GuardPlan plan,
            long startedAt
    ) {
        GuardExecutionState current = state;
        long remainingTokens = -1L;
        for (GuardPolicyType policyType : List.of(GuardPolicyType.PENALTY_BOX, GuardPolicyType.RATE_LIMIT)) {
            GuardPolicy localPolicy = localPolicies.get(policyType);
            GuardFailure failure = new GuardFailure("STORE", "OPERATION_FAILED");
            GuardContext ctx = current.context();
            Supplier<PolicyResult> fallback = localPolicy == null
                    ? null
                    : () -> localPolicy.evaluate(ctx, plan.admission());
            FailureResolution resolution = failurePolicyResolver.resolve(
                    policyType.failurePoint(), plan.failurePolicies(), failure, fallback);
            GuardOutcome terminal = terminalFailureOutcome(ruleId, snapshot, policyType, resolution, startedAt);
            if (terminal != null) {
                if (resolution.policy() == FailurePolicy.LOCAL_FALLBACK
                        && policyType == GuardPolicyType.RATE_LIMIT
                        && resolution.localResult().decision() == GuardDecision.RATE_LIMITED) {
                    recordLocalPenaltyViolation(current.context(), plan.admission().penaltyBox());
                }
                return admission(terminal, snapshot, startedAt);
            }
            PolicyResult result = resolution.policy() == FailurePolicy.FAIL_OPEN
                    ? PolicyResult.pass()
                    : resolution.localResult();
            if (result.remainingTokens() >= 0) {
                remainingTokens = result.remainingTokens();
            }
            GuardResolution guardResolution = resolution.policy() == FailurePolicy.FAIL_OPEN
                    ? GuardResolution.FAIL_OPEN
                    : GuardResolution.LOCAL_FALLBACK;
            current = current.degraded(
                    GuardDecision.STORE_FAILED, guardResolution, policyType.id(), resolution.failure());
        }
        return finishAllowedOrDegraded(ruleId, snapshot, current, startedAt, remainingTokens);
    }

    private GuardAdmission finishAllowedOrDegraded(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardExecutionState state,
            long startedAt,
            long remainingTokens
    ) {
        if (state.isDegraded()) {
            return admission(
                    outcome(
                            GuardOutcomeType.DEGRADED,
                            state.degradedDecision(),
                            state.degradedResolution(),
                            ruleId,
                            state.degradedPolicy(),
                            snapshot.version(),
                            Duration.ZERO,
                            state.failure(),
                            startedAt,
                            remainingTokens),
                    snapshot,
                    startedAt);
        }
        return admission(
                outcome(
                        GuardOutcomeType.ALLOWED,
                        GuardDecision.PASS,
                        GuardResolution.NONE,
                        ruleId,
                        "",
                        snapshot.version(),
                        Duration.ZERO,
                        null,
                        startedAt,
                        remainingTokens),
                snapshot,
                startedAt);
    }

    private GuardAdmission planResolutionFailure(String ruleId, long startedAt) {
        GuardOutcome outcome = outcome(
                GuardOutcomeType.FAILED,
                GuardDecision.CONFIG_FAILED,
                GuardResolution.THROWN,
                ruleId,
                "",
                0,
                Duration.ZERO,
                new GuardFailure("CONFIG", "PLAN_RESOLUTION_FAILED"),
                startedAt,
                -1L);
        return new GuardAdmission(
                outcome, unavailableExecution(), ObservabilityConfig.defaults(), startedAt);
    }

    private GuardAdmission disabledAdmission(String ruleId, GuardPlanSnapshot snapshot, long startedAt) {
        return admission(
                outcome(
                        GuardOutcomeType.ALLOWED,
                        GuardDecision.PASS,
                        GuardResolution.NONE,
                        ruleId,
                        "",
                        snapshot.version(),
                        Duration.ZERO,
                        null,
                        startedAt,
                        -1L),
                snapshot,
                startedAt);
    }

    private GuardAdmission admission(
            GuardOutcome outcome,
            GuardPlanSnapshot snapshot,
            long startedAt
    ) {
        return new GuardAdmission(
                outcome,
                snapshot.plan().execution(),
                snapshot.plan().observability(),
                startedAt);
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
        GuardFailure failure = new GuardFailure("KEY", code);
        FailureResolution resolution = failurePolicyResolver.resolve(
                FailurePoint.KEY_RESOLUTION,
                snapshot.plan().failurePolicies(),
                failure,
                null);
        if (resolution.policy() == FailurePolicy.FAIL_OPEN) {
            return outcome(
                    GuardOutcomeType.DEGRADED,
                    GuardDecision.KEY_RESOLUTION_FAILED,
                    GuardResolution.FAIL_OPEN,
                    ruleId,
                    "key",
                    snapshot.version(),
                    Duration.ZERO,
                    failure,
                    startedAt,
                    -1L);
        }
        return outcome(
                GuardOutcomeType.FAILED,
                GuardDecision.KEY_RESOLUTION_FAILED,
                GuardResolution.THROWN,
                ruleId,
                "key",
                snapshot.version(),
                Duration.ZERO,
                resolution.failure(),
                startedAt,
                -1L);
    }

    private FailureResolution resolveStoreFailure(
            GuardPolicy policy,
            GuardContext context,
            GuardPlan plan
    ) {
        GuardFailure failure = new GuardFailure("STORE", "OPERATION_FAILED");
        Supplier<PolicyResult> localFallback = null;
        GuardPolicy localPolicy = localPolicies.get(policy.type());
        if (localPolicy != null) {
            localFallback = () -> localPolicy.evaluate(context, plan.admission());
        }
        return failurePolicyResolver.resolve(
                policy.type().failurePoint(),
                plan.failurePolicies(),
                failure,
                localFallback);
    }

    private GuardOutcome terminalFailureOutcome(
            String ruleId,
            GuardPlanSnapshot snapshot,
            GuardPolicyType policyType,
            FailureResolution resolution,
            long startedAt
    ) {
        if (resolution.policy() == FailurePolicy.FAIL_CLOSED) {
            return outcome(
                    GuardOutcomeType.FAILED,
                    GuardDecision.STORE_FAILED,
                    GuardResolution.THROWN,
                    ruleId,
                    policyType.id(),
                    snapshot.version(),
                    Duration.ZERO,
                    resolution.failure(),
                    startedAt,
                    -1L);
        }
        if (resolution.policy() == FailurePolicy.LOCAL_FALLBACK && !resolution.localResult().allowed()) {
            return outcome(
                    GuardOutcomeType.REJECTED,
                    resolution.localResult().decision(),
                    GuardResolution.LOCAL_FALLBACK,
                    ruleId,
                    policyType.id(),
                    snapshot.version(),
                    resolution.localResult().retryAfter(),
                    resolution.failure(),
                    startedAt,
                    resolution.localResult().remainingTokens());
        }
        return null;
    }

    private void recordRateLimitViolation(
            GuardPolicyType policyType,
            PolicyResult result,
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig config
    ) {
        if (policyType != GuardPolicyType.RATE_LIMIT
                || result.decision() != GuardDecision.RATE_LIMITED || !config.enabled()) {
            return;
        }
        try {
            penaltyService.recordViolation(context, config);
        } catch (StoreOperationException ignored) {
            // The real rate-limit rejection remains terminal even if penalty recording is unavailable.
        }
    }

    private void recordLocalPenaltyViolation(
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig config
    ) {
        if (localPenaltyService == null || !config.enabled()) {
            return;
        }
        try {
            localPenaltyService.recordViolation(context, config);
        } catch (StoreOperationException ignored) {
            // Best-effort local penalty recording when operating in LOCAL_FALLBACK mode.
        }
    }

    private GuardOutcome outcome(
            GuardOutcomeType type,
            GuardDecision decision,
            GuardResolution resolution,
            String ruleId,
            String policy,
            long planVersion,
            Duration retryAfter,
            GuardFailure failure,
            long startedAt,
            long remainingTokens
    ) {
        return new GuardOutcome(
                type,
                decision,
                resolution,
                ruleId,
                policy,
                planVersion,
                storage,
                engine,
                elapsed(startedAt),
                retryAfter,
                failure,
                remainingTokens);
    }

    private Duration elapsed(long startedAt) {
        return Duration.ofNanos(Math.max(0, ticker.getAsLong() - startedAt));
    }

    private static String extractClientIp(GuardKeyResolution keyResolution) {
        for (GuardKeyPart part : keyResolution.parts()) {
            if ("ip".equals(part.name())) {
                return part.value();
            }
        }
        return null;
    }

    private static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException && throwable.getCause() != null) {
            return throwable.getCause();
        }
        return throwable;
    }

    private static ExecutionConfig unavailableExecution() {
        return new ExecutionConfig(
                new ExecutionConfig.TimeLimitConfig(
                        false,
                        TimeLimitMode.DISABLED,
                        TimeLimiterType.CALLER_THREAD,
                        Duration.ofSeconds(1),
                        true),
                new ExecutionConfig.RejectionConfig(RejectionMode.THROW, "", ""));
    }

    private static List<GuardPolicy> validatePolicies(List<GuardPolicy> policies) {
        Objects.requireNonNull(policies, "policies");
        EnumMap<GuardPolicyType, GuardPolicy> indexed = new EnumMap<>(GuardPolicyType.class);
        for (GuardPolicy policy : policies) {
            GuardPolicy nonNullPolicy = Objects.requireNonNull(policy, "policy");
            GuardPolicyType type = Objects.requireNonNull(nonNullPolicy.type(), "policy.type");
            if (indexed.put(type, nonNullPolicy) != null) {
                throw new IllegalArgumentException("duplicate built-in policy type " + type);
            }
        }
        List<GuardPolicyType> types = policies.stream().map(GuardPolicy::type).toList();
        if (!types.equals(BUILT_IN_POLICY_TYPES)
                || !indexed.keySet().equals(Set.copyOf(BUILT_IN_POLICY_TYPES))) {
            throw new IllegalArgumentException(
                    "built-in policies must use the fixed order " + BUILT_IN_POLICY_TYPES);
        }
        return List.copyOf(policies);
    }

    private static Map<GuardPolicyType, GuardPolicy> validateLocalPolicies(
            Map<GuardPolicyType, GuardPolicy> localPolicies
    ) {
        Objects.requireNonNull(localPolicies, "localPolicies");
        EnumMap<GuardPolicyType, GuardPolicy> indexed = new EnumMap<>(GuardPolicyType.class);
        for (Map.Entry<GuardPolicyType, GuardPolicy> entry : localPolicies.entrySet()) {
            GuardPolicyType key = Objects.requireNonNull(entry.getKey(), "local policy type");
            GuardPolicy policy = Objects.requireNonNull(entry.getValue(), "local policy");
            if (policy.type() != key) {
                throw new IllegalArgumentException(
                        "local policy key does not match policy type: " + key);
            }
            if (indexed.put(key, policy) != null) {
                throw new IllegalArgumentException("duplicate local policy type " + key);
            }
        }
        Set<GuardPolicyType> expected = Set.of(GuardPolicyType.PENALTY_BOX, GuardPolicyType.RATE_LIMIT);
        if (!indexed.keySet().equals(expected)) {
            throw new IllegalArgumentException("local policies must provide exactly " + expected);
        }
        return Map.copyOf(indexed);
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.trim();
    }

    private record AsyncStepOutcome(PolicyResult result, Throwable failure) {
    }
}
