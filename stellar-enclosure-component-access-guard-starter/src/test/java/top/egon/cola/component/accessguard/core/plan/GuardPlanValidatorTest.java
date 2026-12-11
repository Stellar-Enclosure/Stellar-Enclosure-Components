package top.egon.cola.component.accessguard.core.plan;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuardPlanValidatorTest {

    @Test
    void validatesSlimPlanAndRejectsMismatchedRuleIdOrLocalFallback() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            GuardPlanValidator validator = new GuardPlanValidator(new ValidationUtils(factory.getValidator()));
            GuardPlan validPlan = new GuardPlan(
                    "withdraw", true,
                    new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                    new AdmissionConfig(
                            new AdmissionConfig.DenyListConfig(true, "v1"),
                            new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1")),
                    new ExecutionConfig(GuardMode.ENFORCE, false),
                    FailurePolicies.defaults(),
                    ObservabilityConfig.defaults(),
                    "state-1");
            assertThatCode(() -> validator.validate(
                    new GuardPlanSnapshot("withdraw", 1L, Instant.EPOCH, "test", validPlan, "fp")))
                    .doesNotThrowAnyException();

            assertThatThrownBy(() -> validator.validate(
                    new GuardPlanSnapshot("other", 1L, Instant.EPOCH, "test", validPlan, "fp")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("snapshot ruleId must match plan id");

            EnumMap<FailurePoint, FailurePolicy> badFailures = new EnumMap<>(FailurePoint.class);
            badFailures.put(FailurePoint.KEY_RESOLUTION, FailurePolicy.FAIL_CLOSED);
            badFailures.put(FailurePoint.DENY_LIST_STORE, FailurePolicy.LOCAL_FALLBACK);
            badFailures.put(FailurePoint.ALLOW_LIST_STORE, FailurePolicy.FAIL_CLOSED);
            GuardPlan badPlan = new GuardPlan(
                    "withdraw", true,
                    validPlan.key(), validPlan.admission(), validPlan.execution(),
                    new FailurePolicies(badFailures), validPlan.observability(), "state-1");
            assertThatThrownBy(() -> validator.validate(
                    new GuardPlanSnapshot("withdraw", 1L, Instant.EPOCH, "test", badPlan, "fp")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("LOCAL_FALLBACK is not supported");
        }
    }
}
