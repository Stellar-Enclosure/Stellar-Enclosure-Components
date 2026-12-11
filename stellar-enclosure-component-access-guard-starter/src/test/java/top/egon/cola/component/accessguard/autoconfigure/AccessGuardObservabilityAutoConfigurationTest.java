package top.egon.cola.component.accessguard.autoconfigure;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.accessguard.observability.AccessGuardEndpoint;
import top.egon.cola.component.accessguard.observability.MicrometerGuardEventListener;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardObservabilityAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AccessGuardObservabilityAutoConfiguration.class,
                    AccessGuardLocalStoreAutoConfiguration.class,
                    AccessGuardCoreAutoConfiguration.class,
                    AccessGuardAopAutoConfiguration.class));

    @Test
    void wiresMicrometerListenerAndActuatorEndpoint() {
        runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues(
                        "egon.cola.component.access-guard.key.hmac-secret=secret",
                        "egon.cola.component.access-guard.rules.withdraw.deny-list.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(MicrometerGuardEventListener.class);
                    assertThat(context).hasSingleBean(AccessGuardEndpoint.class);
                });
    }
}
