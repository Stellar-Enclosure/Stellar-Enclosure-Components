package top.egon.cola.component.accessguard.core;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.failure.DefaultFailurePolicyResolver;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.key.GuardKeyResolution;
import top.egon.cola.component.accessguard.key.GuardKeyScope;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListPolicy;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.store.DenyListStore;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GuardAdmissionPipelineTest {

    private static final String KEY_HASH =
            "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    @Test
    void denyListStoreFailureHonorsFailOpenAndFailClosed() {
        DenyListStore failingDeny = mock(DenyListStore.class);
        when(failingDeny.containsEffective(any(), any(), any(), any()))
                .thenThrow(new StoreOperationException("redis down"));
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);

        GuardAdmission open = evaluateWith(failingDeny, allowStore, FailurePolicy.FAIL_OPEN);
        assertThat(open.outcome().type()).isEqualTo(GuardOutcomeType.ALLOWED);

        GuardAdmission closed = evaluateWith(failingDeny, allowStore, FailurePolicy.FAIL_CLOSED);
        assertThat(closed.outcome().type()).isEqualTo(GuardOutcomeType.FAILED);
        assertThat(closed.outcome().decision()).isEqualTo(GuardDecision.STORE_FAILED);
    }

    private static GuardAdmission evaluateWith(
            DenyListStore denyStore,
            LocalAllowListStore allowStore,
            FailurePolicy denyFailurePolicy
    ) {
        EnumMap<FailurePoint, FailurePolicy> failures = new EnumMap<>(FailurePoint.class);
        failures.put(FailurePoint.KEY_RESOLUTION, FailurePolicy.FAIL_CLOSED);
        failures.put(FailurePoint.DENY_LIST_STORE, denyFailurePolicy);
        failures.put(FailurePoint.ALLOW_LIST_STORE, FailurePolicy.FAIL_CLOSED);
        GuardPlan plan = new GuardPlan(
                "withdraw", true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(true, "v1"),
                        new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1")),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                new FailurePolicies(failures),
                ObservabilityConfig.defaults(),
                "state-1");
        GuardAdmissionPipeline pipeline = new GuardAdmissionPipeline(
                ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", plan, "fp"),
                (inv, cfg) -> new GuardKeyResolution(GuardKeyScope.GLOBAL, List.of(), KEY_HASH),
                List.of(new AllowListPolicy(allowStore), new DenyListPolicy(denyStore)),
                new DefaultFailurePolicyResolver(),
                System::nanoTime,
                "LOCAL",
                "AOP");
        return pipeline.evaluate(new GuardInvocation(
                "withdraw", null, Object.class, null, new Object[0], Map.of(),
                GuardEntryType.PROGRAMMATIC, GuardInvocationKind.OPERATION, () -> "ok"));
    }
}
