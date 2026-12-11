package top.egon.cola.component.accessguard.api;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardOutcome;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardApiTest {

    @Test
    void annotationsAndRejectionExceptionExposeSlimV2Contract() {
        GuardOutcome outcome = GuardOutcome.rejected("withdraw", GuardDecision.DENY_LIST_HIT, "deny-list", 1L);
        AccessGuardRejectedException exception = new AccessGuardRejectedException(outcome);
        assertThat(exception.outcome()).isSameAs(outcome);
        assertThat(exception.getStatus()).isEqualTo("ACCESS_GUARD_REJECTED");
        assertThat(AccessGuard.class.isAnnotation()).isTrue();
        assertThat(AllowListGuard.class.isAnnotation()).isTrue();
        assertThat(GuardKey.class.isAnnotation()).isTrue();
        assertThat(RiskField.class.isAnnotation()).isTrue();
    }
}
