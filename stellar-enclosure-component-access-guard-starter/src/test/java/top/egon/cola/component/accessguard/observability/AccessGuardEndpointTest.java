package top.egon.cola.component.accessguard.observability;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardEndpointTest {

    @Test
    void reportsStorageHealthAndRuleModeSummary() {
        AccessGuardProperties properties = new AccessGuardProperties();
        AccessGuardProperties.Rule rule = new AccessGuardProperties.Rule();
        rule.setMode(GuardMode.OBSERVE_ONLY);
        properties.getRules().put("withdraw", rule);

        GuardPlan plan = new GuardPlan(
                "withdraw", true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(true, "v1"),
                        new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1")),
                new ExecutionConfig(GuardMode.OBSERVE_ONLY, false),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-1");
        AccessGuardEndpoint endpoint = new AccessGuardEndpoint(
                properties,
                ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "properties", plan, "fp"));

        Map<String, Object> body = endpoint.accessguard();
        assertThat(body.get("storage")).isEqualTo("LOCAL");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) body.get("rules");
        assertThat(rules).hasSize(1);
        assertThat(rules.get(0).get("mode")).isEqualTo("OBSERVE_ONLY");
    }
}
