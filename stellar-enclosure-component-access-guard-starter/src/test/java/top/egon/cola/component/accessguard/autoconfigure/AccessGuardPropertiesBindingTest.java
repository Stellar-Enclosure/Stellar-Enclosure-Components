package top.egon.cola.component.accessguard.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardPropertiesBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AccessGuardCoreAutoConfiguration.class,
                    AccessGuardLocalStoreAutoConfiguration.class));

    @Test
    void bindsSlimV2Properties() {
        runner.withPropertyValues(
                        "egon.cola.component.access-guard.key.hmac-secret=secret",
                        "egon.cola.component.access-guard.default-mode=OBSERVE_ONLY",
                        "egon.cola.component.access-guard.risk-audit.default-success-sample-rate=0.25",
                        "egon.cola.component.access-guard.global-static-deny.keys[0]=u_bad",
                        "egon.cola.component.access-guard.rules.withdraw.mode=ENFORCE",
                        "egon.cola.component.access-guard.rules.withdraw.emergency-block-all=true",
                        "egon.cola.component.access-guard.rules.withdraw.allow-list.enabled=true",
                        "egon.cola.component.access-guard.rules.withdraw.allow-list.mode=VIP_BYPASS")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AccessGuardProperties properties = context.getBean(AccessGuardProperties.class);
                    assertThat(properties.getDefaultMode()).isEqualTo(GuardMode.OBSERVE_ONLY);
                    assertThat(properties.getRiskAudit().getDefaultSuccessSampleRate()).isEqualTo(0.25d);
                    assertThat(properties.getGlobalStaticDeny().getKeys()).containsExactly("u_bad");
                    AccessGuardProperties.Rule rule = properties.getRules().get("withdraw");
                    assertThat(rule.getMode()).isEqualTo(GuardMode.ENFORCE);
                    assertThat(rule.isEmergencyBlockAll()).isTrue();
                    assertThat(rule.getAllowList().getMode()).isEqualTo(AllowListMode.VIP_BYPASS);
                });
    }
}
