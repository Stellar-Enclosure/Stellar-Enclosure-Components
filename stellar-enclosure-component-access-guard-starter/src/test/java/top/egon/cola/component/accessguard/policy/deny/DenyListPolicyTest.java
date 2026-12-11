package top.egon.cola.component.accessguard.policy.deny;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DenyListPolicyTest {

    private static final String KEY_HASH =
            "2222222222222222222222222222222222222222222222222222222222222222";

    @Test
    void rejectsBothStaticAndDynamicDenyListHits() {
        LocalDenyListStore store = new LocalDenyListStore(Clock.systemUTC(), 100);
        DenyListPolicy policy = new DenyListPolicy(store);
        GuardContext ctx = GuardContext.forPolicy("withdraw", 1L, "s1", KEY_HASH, "198.51.100.7", "u_bad");

        AdmissionConfig staticHit = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(true, "v1", List.of("u_bad"), List.of()),
                new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1"));
        assertThat(policy.evaluate(ctx, staticHit).decision()).isEqualTo(GuardDecision.DENY_LIST_HIT);

        AdmissionConfig dynamicConfig = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(true, "v1"),
                new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1"));
        assertThat(policy.evaluate(ctx, dynamicConfig).allowed()).isTrue();
        store.add("withdraw", "v1", KEY_HASH, null);
        assertThat(policy.evaluate(ctx, dynamicConfig).decision()).isEqualTo(GuardDecision.DENY_LIST_HIT);
    }
}
