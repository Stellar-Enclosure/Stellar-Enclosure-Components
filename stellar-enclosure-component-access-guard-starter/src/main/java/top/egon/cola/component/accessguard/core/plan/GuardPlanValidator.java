package top.egon.cola.component.accessguard.core.plan;

import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.common.core.validation.BaseValidator;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.util.Objects;

public final class GuardPlanValidator extends BaseValidator {

    private final ValidationUtils validationUtils;

    public GuardPlanValidator(ValidationUtils validationUtils) {
        this.validationUtils = Objects.requireNonNull(validationUtils, "validationUtils");
    }

    @Override
    protected ValidationUtils getValidationUtils() {
        return validationUtils;
    }

    public void validate(GuardPlanSnapshot snapshot) {
        validateBean(snapshot);
        GuardPlan plan = snapshot.plan();
        if (!snapshot.ruleId().equals(plan.id())) {
            throw new IllegalArgumentException("snapshot ruleId must match plan id");
        }
        double sampleRate = plan.observability().riskSuccessSampleRate();
        if (Double.isNaN(sampleRate) || sampleRate < 0.0d || sampleRate > 1.0d) {
            throw new IllegalArgumentException("riskSuccessSampleRate must be between 0.0 and 1.0");
        }
        for (FailurePoint point : FailurePoint.values()) {
            FailurePolicy policy = plan.failurePolicies().policyFor(point);
            if (policy == FailurePolicy.LOCAL_FALLBACK) {
                throw new IllegalArgumentException(
                        "LOCAL_FALLBACK is not supported for " + point + "; use FAIL_OPEN or FAIL_CLOSED");
            }
        }
    }
}
