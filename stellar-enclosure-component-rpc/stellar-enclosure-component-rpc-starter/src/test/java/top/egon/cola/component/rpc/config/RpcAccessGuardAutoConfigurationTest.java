package top.egon.cola.component.rpc.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.rpc.provider.server.RpcAccessGuardExceptionMapper;
import top.egon.cola.component.rpc.provider.server.RpcAdmissionIdentityResolver;
import top.egon.cola.component.rpc.provider.server.RpcProviderAdmissionComponent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RpcAccessGuardAutoConfigurationTest {

    private static final String METHOD = "egon.tianquan.shoubing.v1.IdentityDirectoryService/GetTenantMembership";
    private static final String METHOD_PREFIX = "egon.cola.component.rpc.provider.admission.methods[" + METHOD + "].";

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            RpcAccessGuardAutoConfiguration.class));

    @Test
    void providerEnabledInstallsOptionalGuardMapper() {
        contextRunner
                .withPropertyValues("egon.cola.component.rpc.provider.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RpcAccessGuardExceptionMapper.class);
                });
    }

    @Test
    void disabledOrConsumerOnlyDoesNotInstallProviderMapper() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RpcAccessGuardExceptionMapper.class);
        });
        contextRunner
                .withPropertyValues(
                        "egon.cola.component.rpc.provider.enabled=false",
                        "egon.cola.component.rpc.consumer.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(RpcAccessGuardExceptionMapper.class);
                });
    }

    @Test
    void admissionWorksStandaloneWithoutAccessGuardDependency() {
        var withoutGuard = new FilteredClassLoader("top.egon.cola.component.accessguard");
        new ApplicationContextRunner()
                .withClassLoader(withoutGuard)
                .withConfiguration(AutoConfigurations.of(EgonRpcAutoConfig.class, RpcAccessGuardAutoConfiguration.class))
                .withBean(RpcAdmissionIdentityResolver.class, () -> mock(RpcAdmissionIdentityResolver.class))
                .withPropertyValues(
                        "egon.cola.component.rpc.enabled=true",
                        "egon.cola.component.rpc.provider.enabled=false",
                        "egon.cola.component.rpc.provider.admission.enabled=true",
                        METHOD_PREFIX + "physical-capacity=20")
                .run(context -> {
                    // provider.enabled=false triggers validation failure on admissionActivationValid,
                    // proving EgonRpcAutoConfig itself no longer requires AccessGuard on classpath.
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("admissionActivationValid");
                });
        new ApplicationContextRunner()
                .withClassLoader(withoutGuard)
                .withConfiguration(AutoConfigurations.of(EgonRpcAutoConfig.class, RpcAccessGuardAutoConfiguration.class))
                .withPropertyValues("egon.cola.component.rpc.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("rpcAccessGuardExceptionMapper");
                });
    }
}
