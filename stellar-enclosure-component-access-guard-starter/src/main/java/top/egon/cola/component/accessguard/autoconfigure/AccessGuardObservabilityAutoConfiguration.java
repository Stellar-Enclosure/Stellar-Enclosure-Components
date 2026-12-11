package top.egon.cola.component.accessguard.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.component.accessguard.core.plan.GuardPlanResolver;
import top.egon.cola.component.accessguard.observability.CompositeGuardEventPublisher;
import top.egon.cola.component.accessguard.observability.GuardEventListener;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;
import top.egon.cola.component.accessguard.observability.LoggingGuardEventListener;

import java.util.List;

@AutoConfiguration(after = AccessGuardCoreAutoConfiguration.class)
@EnableConfigurationProperties(AccessGuardProperties.class)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AccessGuardObservabilityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public LoggingGuardEventListener accessGuardLoggingEventListener() {
        return new LoggingGuardEventListener();
    }

    @Bean
    @ConditionalOnMissingBean(GuardEventPublisher.class)
    public CompositeGuardEventPublisher accessGuardEventPublisher(List<GuardEventListener> listeners) {
        return new CompositeGuardEventPublisher(listeners);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class MicrometerConfiguration {

        @Bean
        @ConditionalOnBean(type = "io.micrometer.core.instrument.MeterRegistry")
        @ConditionalOnMissingBean(type = "top.egon.cola.component.accessguard.observability.MicrometerGuardEventListener")
        top.egon.cola.component.accessguard.observability.MicrometerGuardEventListener
                accessGuardMicrometerEventListener(
                        io.micrometer.core.instrument.MeterRegistry registry
                ) {
            return new top.egon.cola.component.accessguard.observability.MicrometerGuardEventListener(
                    registry, null, null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    static class ActuatorConfiguration {

        @Bean
        @ConditionalOnBean(GuardPlanResolver.class)
        @ConditionalOnMissingBean(type = "top.egon.cola.component.accessguard.observability.AccessGuardEndpoint")
        top.egon.cola.component.accessguard.observability.AccessGuardEndpoint accessGuardEndpoint(
                AccessGuardProperties properties,
                GuardPlanResolver resolver
        ) {
            return new top.egon.cola.component.accessguard.observability.AccessGuardEndpoint(properties, resolver);
        }
    }
}
