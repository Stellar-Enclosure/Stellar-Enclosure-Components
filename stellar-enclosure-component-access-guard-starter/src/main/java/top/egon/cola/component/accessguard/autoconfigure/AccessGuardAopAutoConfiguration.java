package top.egon.cola.component.accessguard.autoconfigure;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Role;
import top.egon.cola.component.accessguard.adapter.aop.GuardBindingResolver;
import top.egon.cola.component.accessguard.adapter.aop.GuardInvocationAttributeEnricher;
import top.egon.cola.component.accessguard.adapter.aop.SpringAopAccessGuardAdvisor;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.execution.async.CompletionStageGuardExecutor;
import top.egon.cola.component.accessguard.execution.reactive.ReactiveGuardExecutor;

@AutoConfiguration(after = AccessGuardCoreAutoConfiguration.class)
@EnableAspectJAutoProxy(proxyTargetClass = true)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "engine",
        havingValue = "AOP",
        matchIfMissing = true)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AccessGuardAopAutoConfiguration {

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnMissingBean
    public SpringAopAccessGuardAdvisor accessGuardAdvisor(
            GuardBindingResolver bindingResolver,
            ObjectProvider<GuardEngine> engineProvider,
            ObjectProvider<CompletionStageGuardExecutor> completionStageExecutorProvider,
            ObjectProvider<ReactiveGuardExecutor> reactiveExecutorProvider,
            ObjectProvider<GuardInvocationAttributeEnricher> enrichersProvider
    ) {
        return new SpringAopAccessGuardAdvisor(
                bindingResolver,
                engineProvider,
                completionStageExecutorProvider,
                reactiveExecutorProvider,
                enrichersProvider);
    }
}
