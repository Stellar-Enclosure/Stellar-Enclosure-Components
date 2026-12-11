package top.egon.cola.component.accessguard.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.component.accessguard.api.AllowListGuard;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardStartupValidatorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AccessGuardLocalStoreAutoConfiguration.class,
                    AccessGuardCoreAutoConfiguration.class,
                    AccessGuardAopAutoConfiguration.class));

    @Test
    void rejectsBlankHmacSecretWhenRulesConfigured() {
        runner.withPropertyValues("egon.cola.component.access-guard.rules.withdraw.deny-list.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("HMAC secret");
                });
    }

    @Test
    void rejectsAllowListGuardWhenAllowListIsDisabled() {
        runner.withUserConfiguration(AllowListTargetConfig.class)
                .withPropertyValues(
                        "egon.cola.component.access-guard.key.hmac-secret=secret",
                        "egon.cola.component.access-guard.rules.vip.allow-list.enabled=false")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("allow-list to be enabled");
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class AllowListTargetConfig {

        @Bean
        AllowTarget allowTarget() {
            return new AllowTarget();
        }
    }

    static class AllowTarget {

        @AllowListGuard("vip")
        public String call() {
            return "ok";
        }
    }
}
