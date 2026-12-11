package top.egon.cola.component.accessguard.core;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuardExecutionCoordinatorTest {

    @Test
    void rethrowsBusinessExceptionUnchangedAndRejectsDeniedAdmission() {
        GuardExecutionCoordinator coordinator = new GuardExecutionCoordinator(
                System::nanoTime, GuardEventPublisher.noop());

        GuardInvocation failingBiz = new GuardInvocation(
                "withdraw", null, Object.class, null, new Object[0], Map.of(),
                GuardEntryType.PROGRAMMATIC, GuardInvocationKind.OPERATION, () -> {
            throw new IllegalStateException("insufficient balance");
        });
        GuardAdmission allowed = new GuardAdmission(
                GuardOutcome.allowed("withdraw", 1L),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                ObservabilityConfig.defaults(),
                System.nanoTime());

        PreparedGuardExecution prepared = coordinator.prepare(failingBiz, allowed);
        assertThatThrownBy(() -> coordinator.execute(prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("insufficient balance");

        GuardAdmission rejected = new GuardAdmission(
                GuardOutcome.rejected("withdraw", GuardDecision.DENY_LIST_HIT, "deny-list", 1L),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                ObservabilityConfig.defaults(),
                System.nanoTime());
        PreparedGuardExecution rejectedPrepared = coordinator.prepare(failingBiz, rejected);
        assertThatThrownBy(() -> coordinator.execute(rejectedPrepared))
                .isInstanceOf(AccessGuardRejectedException.class)
                .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                        .isEqualTo(GuardDecision.DENY_LIST_HIT));
    }
}
