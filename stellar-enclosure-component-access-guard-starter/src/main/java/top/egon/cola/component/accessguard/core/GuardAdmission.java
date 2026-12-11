package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;

import java.util.Objects;

/**
 * Immutable handoff from admission evaluation to execution coordination and risk auditing.
 */
public record GuardAdmission(
        GuardOutcome outcome,
        ExecutionConfig execution,
        ObservabilityConfig observability,
        long startedAtNanos,
        String keyHash,
        String clientIp
) {

    public GuardAdmission {
        outcome = Objects.requireNonNull(outcome, "outcome");
        execution = Objects.requireNonNull(execution, "execution");
        observability = Objects.requireNonNull(observability, "observability");
    }

    public GuardAdmission(
            GuardOutcome outcome,
            ExecutionConfig execution,
            ObservabilityConfig observability,
            long startedAtNanos
    ) {
        this(outcome, execution, observability, startedAtNanos, null, null);
    }
}
