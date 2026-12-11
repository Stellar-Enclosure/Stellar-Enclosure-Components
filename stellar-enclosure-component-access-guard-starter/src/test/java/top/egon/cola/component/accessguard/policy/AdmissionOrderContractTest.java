package top.egon.cola.component.accessguard.policy;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.core.GuardAdmission;
import top.egon.cola.component.accessguard.core.GuardAdmissionPipeline;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEntryType;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.GuardInvocationKind;
import top.egon.cola.component.accessguard.core.GuardOutcomeType;
import top.egon.cola.component.accessguard.core.failure.DefaultFailurePolicyResolver;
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
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AdmissionOrderContractTest {

    private static final String KEY_HASH =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Test
    void allowListRunsBeforeEmergencyBlockAndDenyList() {
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);
        LocalDenyListStore denyStore = new LocalDenyListStore(Clock.systemUTC(), 100);
        allowStore.add("order", "v1", KEY_HASH, null);
        denyStore.add("order", "v1", KEY_HASH, null);

        GuardPlan vipPlan = new GuardPlan(
                "order", true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(true, "v1"),
                        new AdmissionConfig.AllowListConfig(true, AllowListMode.VIP_BYPASS, "v1")),
                new ExecutionConfig(GuardMode.ENFORCE, true),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-1");
        GuardAdmissionPipeline pipeline = new GuardAdmissionPipeline(
                ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", vipPlan, "fp"),
                (inv, cfg) -> new GuardKeyResolution(GuardKeyScope.GLOBAL, List.of(), KEY_HASH),
                List.of(new DenyListPolicy(denyStore), new AllowListPolicy(allowStore)),
                new DefaultFailurePolicyResolver(),
                System::nanoTime,
                "LOCAL",
                "AOP");

        GuardAdmission result = pipeline.evaluate(new GuardInvocation(
                "order", null, Object.class, null, new Object[0], Map.of(),
                GuardEntryType.PROGRAMMATIC, GuardInvocationKind.OPERATION, () -> "ok"));
        assertThat(result.outcome().type()).isEqualTo(GuardOutcomeType.ALLOWED);
        assertThat(result.outcome().decision()).isEqualTo(GuardDecision.PASS);
    }
}
