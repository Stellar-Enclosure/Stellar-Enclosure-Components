package top.egon.cola.component.accessguard.policy.allow;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AllowListPolicyTest {

    private static final String KEY_HASH =
            "1111111111111111111111111111111111111111111111111111111111111111";

    @Test
    void gateRejectsNonMembersAndVipBypassExemptsDenyList() {
        LocalAllowListStore store = new LocalAllowListStore(Clock.systemUTC(), 100);
        AllowListPolicy policy = new AllowListPolicy(store);
        GuardContext ctx = GuardContext.forPolicy("partner", 1L, "s1", KEY_HASH, "203.0.113.10", "t_partner");

        AdmissionConfig gateConfig = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(false, "v1"),
                new AdmissionConfig.AllowListConfig(true, AllowListMode.GATE, "v1"));
        assertThat(policy.evaluate(ctx, gateConfig).allowed()).isFalse();
        assertThat(policy.evaluate(ctx, gateConfig).decision()).isEqualTo(GuardDecision.ALLOW_LIST_MISS);

        AdmissionConfig staticGate = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(false, "v1"),
                new AdmissionConfig.AllowListConfig(true, AllowListMode.GATE, "v1", List.of(), List.of("203.0.113.0/24")));
        assertThat(policy.evaluate(ctx, staticGate).allowed()).isTrue();

        AdmissionConfig vipConfig = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(true, "v1"),
                new AdmissionConfig.AllowListConfig(true, AllowListMode.VIP_BYPASS, "v1", List.of("t_partner"), List.of()));
        PolicyResult vipResult = policy.evaluate(ctx, vipConfig);
        assertThat(vipResult.allowed()).isTrue();
        assertThat(vipResult.bypassedPolicies()).containsExactly(GuardPolicyType.DENY_LIST);
    }
}
