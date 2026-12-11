package top.egon.cola.component.accessguard.core.failure;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.core.GuardFailure;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultFailurePolicyResolverTest {

    @Test
    void resolvesFailOpenAndFailClosedForConfiguredFailurePoints() {
        DefaultFailurePolicyResolver resolver = new DefaultFailurePolicyResolver();
        FailurePolicies defaults = FailurePolicies.defaults();
        GuardFailure failure = new GuardFailure("STORE", "REDIS_DOWN");

        assertThat(resolver.resolve(FailurePoint.DENY_LIST_STORE, defaults, failure, null).policy())
                .isEqualTo(FailurePolicy.FAIL_OPEN);
        assertThat(resolver.resolve(FailurePoint.ALLOW_LIST_STORE, defaults, failure, null).policy())
                .isEqualTo(FailurePolicy.FAIL_CLOSED);
        assertThat(resolver.resolve(FailurePoint.KEY_RESOLUTION, defaults, failure, null).policy())
                .isEqualTo(FailurePolicy.FAIL_CLOSED);
    }
}
