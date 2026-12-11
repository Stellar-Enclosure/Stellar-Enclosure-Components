package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.observability.GuardInvocationFinalizer;
import top.egon.cola.component.accessguard.risk.RiskAuditEmitter;

import java.util.Objects;

public final class PreparedGuardExecution {

    private final GuardInvocation invocation;
    private final GuardOutcome admission;
    private final ExecutionConfig execution;
    private final ObservabilityConfig observability;
    private final String keyHash;
    private final String clientIp;
    private final FailureFactory failureFactory;
    private final CompletionResolver completionResolver;
    private final GuardInvocationFinalizer finalizer;
    private final RiskAuditEmitter riskAuditEmitter;

    PreparedGuardExecution(
            GuardInvocation invocation,
            GuardOutcome admission,
            ExecutionConfig execution,
            ObservabilityConfig observability,
            String keyHash,
            String clientIp,
            FailureFactory failureFactory,
            CompletionResolver completionResolver,
            GuardInvocationFinalizer finalizer,
            RiskAuditEmitter riskAuditEmitter
    ) {
        this.invocation = Objects.requireNonNull(invocation, "invocation");
        this.admission = Objects.requireNonNull(admission, "admission");
        this.execution = Objects.requireNonNull(execution, "execution");
        this.observability = Objects.requireNonNull(observability, "observability");
        this.keyHash = keyHash;
        this.clientIp = clientIp;
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.completionResolver = Objects.requireNonNull(completionResolver, "completionResolver");
        this.finalizer = Objects.requireNonNull(finalizer, "finalizer");
        this.riskAuditEmitter = riskAuditEmitter;
    }

    public GuardInvocation invocation() {
        return invocation;
    }

    public GuardOutcome admission() {
        return admission;
    }

    public ExecutionConfig execution() {
        return execution;
    }

    public boolean admitted() {
        return admission.type() != GuardOutcomeType.REJECTED
                && admission.type() != GuardOutcomeType.FAILED;
    }

    public GuardOutcome recordFailure(GuardDecision decision, String code, Throwable businessFailure) {
        GuardOutcome outcome = failureFactory.create(decision, code);
        if (finalizer.finish(outcome)) {
            emitRisk(outcome, true, businessFailure);
        }
        return outcome;
    }

    public GuardOutcome recordFailure(GuardDecision decision, String code) {
        return recordFailure(decision, code, null);
    }

    public GuardExecutionResult<Object> complete(Object value) {
        return completionResolver.complete(value);
    }

    public GuardOutcome cancel() {
        GuardOutcome outcome = failureFactory.create(GuardDecision.CANCELLED, "CANCELLED");
        if (finalizer.finish(outcome)) {
            emitRisk(outcome, true, null);
        }
        return outcome;
    }

    public boolean finish(GuardOutcome outcome) {
        return finish(outcome, false, null);
    }

    public boolean finish(GuardOutcome outcome, boolean executed, Throwable businessFailure) {
        boolean finished = finalizer.finish(outcome);
        if (finished) {
            emitRisk(outcome, executed, businessFailure);
        }
        return finished;
    }

    public boolean finish(GuardExecutionResult<?> result) {
        return finish(Objects.requireNonNull(result, "result").outcome(), true, null);
    }

    public void stage(String stage, GuardOutcome outcome) {
        finalizer.stage(stage, outcome);
    }

    private void emitRisk(GuardOutcome outcome, boolean executed, Throwable businessFailure) {
        if (riskAuditEmitter != null) {
            riskAuditEmitter.emit(
                    invocation, outcome, execution.mode(), observability,
                    keyHash, clientIp, executed, businessFailure);
        }
    }

    @FunctionalInterface
    interface FailureFactory {
        GuardOutcome create(GuardDecision decision, String code);
    }

    @FunctionalInterface
    interface CompletionResolver {
        GuardExecutionResult<Object> complete(Object value);
    }
}
