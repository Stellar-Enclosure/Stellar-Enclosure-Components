package top.egon.cola.component.accessguard.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.accessguard.api.AccessGuardClient;
import top.egon.cola.component.accessguard.api.AccessListManager;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.plan.AccessGuardRuntimeRefresher;
import top.egon.cola.component.accessguard.risk.RiskAuditEmitter;
import top.egon.cola.component.accessguard.risk.RiskEventSink;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AccessGuardObservabilityAutoConfiguration.class,
                    AccessGuardLocalStoreAutoConfiguration.class,
                    AccessGuardCoreAutoConfiguration.class,
                    AccessGuardReactiveAutoConfiguration.class,
                    AccessGuardAopAutoConfiguration.class));

    @Test
    void wiresSlimV2CoreBeansByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(GuardEngine.class);
            assertThat(context).hasSingleBean(AccessGuardClient.class);
            assertThat(context).hasSingleBean(AccessListManager.class);
            assertThat(context).hasSingleBean(AccessGuardRuntimeRefresher.class);
            assertThat(context).hasSingleBean(RiskEventSink.class);
            assertThat(context).hasSingleBean(RiskAuditEmitter.class);
        });
    }

    @Test
    void backsOffWhenDisabled() {
        runner.withPropertyValues("egon.cola.component.access-guard.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(GuardEngine.class);
                });
    }
}
