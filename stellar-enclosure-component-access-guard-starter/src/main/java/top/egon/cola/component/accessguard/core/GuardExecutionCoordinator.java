package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;
import top.egon.cola.component.accessguard.observability.GuardInvocationFinalizer;
import top.egon.cola.component.accessguard.risk.RiskAuditEmitter;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Builds and executes the shared prepared Guard lifecycle with integrated risk telemetry.
 */
public final class GuardExecutionCoordinator {

    private final LongSupplier ticker;
    private final GuardEventPublisher eventPublisher;
    private final RiskAuditEmitter riskAuditEmitter;

    public GuardExecutionCoordinator(
            LongSupplier ticker,
            GuardEventPublisher eventPublisher
    ) {
        this(ticker, eventPublisher, null);
    }

    public GuardExecutionCoordinator(
            LongSupplier ticker,
            GuardEventPublisher eventPublisher,
            RiskAuditEmitter riskAuditEmitter
    ) {
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher");
        this.riskAuditEmitter = riskAuditEmitter;
    }

    public PreparedGuardExecution prepare(
            GuardInvocation invocation,
            GuardAdmission admission
    ) {
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(admission, "admission");
        GuardInvocationFinalizer finalizer =
                new GuardInvocationFinalizer(eventPublisher, admission.observability());
        return new PreparedGuardExecution(
                invocation,
                admission.outcome(),
                admission.execution(),
                admission.observability(),
                admission.keyHash(),
                admission.clientIp(),
                (decision, code) -> executionFailure(
                        admission.outcome(), decision, code, admission.startedAtNanos()),
                value -> new GuardExecutionResult<>(
                        value, withElapsed(admission.outcome(), admission.startedAtNanos())),
                finalizer,
                riskAuditEmitter);
    }

    public GuardExecutionResult<Object> execute(PreparedGuardExecution prepared) throws Throwable {
        Objects.requireNonNull(prepared, "prepared");
        prepared.stage("admission", prepared.admission());
        if (!prepared.admitted()) {
            GuardOutcome rejected = prepared.admission();
            prepared.finish(rejected, false, null);
            throw new AccessGuardRejectedException(rejected);
        }
        try {
            Object value = prepared.invocation().continuation().execute();
            GuardExecutionResult<Object> result = prepared.complete(value);
            prepared.finish(result);
            return result;
        } catch (AccessGuardRejectedException exception) {
            prepared.finish(exception.outcome(), true, exception);
            throw exception;
        } catch (Throwable throwable) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", throwable);
            throw throwable;
        }
    }

    private GuardOutcome executionFailure(
            GuardOutcome admitted,
            GuardDecision decision,
            String code,
            long startedAt
    ) {
        return new GuardOutcome(
                GuardOutcomeType.FAILED,
                decision,
                GuardResolution.THROWN,
                admitted.ruleId(),
                "execution",
                admitted.planVersion(),
                admitted.storage(),
                admitted.engine(),
                elapsed(startedAt),
                Duration.ZERO,
                new GuardFailure("EXECUTION", code));
    }

    private GuardOutcome withElapsed(GuardOutcome admitted, long startedAt) {
        return new GuardOutcome(
                admitted.type(),
                admitted.decision(),
                admitted.resolution(),
                admitted.ruleId(),
                admitted.policy(),
                admitted.planVersion(),
                admitted.storage(),
                admitted.engine(),
                elapsed(startedAt),
                admitted.retryAfter(),
                admitted.failure());
    }

    private Duration elapsed(long startedAt) {
        return Duration.ofNanos(Math.max(0L, ticker.getAsLong() - startedAt));
    }
}
