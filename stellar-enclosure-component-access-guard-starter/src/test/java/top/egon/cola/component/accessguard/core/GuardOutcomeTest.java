package top.egon.cola.component.accessguard.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuardOutcomeTest {

    @Test
    void constructsAllowedAndRejectedOutcomes() {
        GuardOutcome allowed = GuardOutcome.allowed("withdraw", 1L);
        assertThat(allowed.type()).isEqualTo(GuardOutcomeType.ALLOWED);
        assertThat(allowed.decision()).isEqualTo(GuardDecision.PASS);
        assertThat(allowed.elapsed()).isEqualTo(Duration.ZERO);

        GuardOutcome rejected = GuardOutcome.rejected("withdraw", GuardDecision.EMERGENCY_BLOCKED, "emergency-block", 2L);
        assertThat(rejected.type()).isEqualTo(GuardOutcomeType.REJECTED);
        assertThat(rejected.decision()).isEqualTo(GuardDecision.EMERGENCY_BLOCKED);
        assertThat(rejected.resolution()).isEqualTo(GuardResolution.THROWN);

        assertThatThrownBy(() -> GuardOutcome.allowed(" ", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
