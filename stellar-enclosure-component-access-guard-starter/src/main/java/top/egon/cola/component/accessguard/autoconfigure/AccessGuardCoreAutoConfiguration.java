package top.egon.cola.component.accessguard.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import top.egon.cola.component.accessguard.adapter.aop.GuardBindingResolver;
import top.egon.cola.component.accessguard.adapter.aop.GuardInvocationAttributeEnricher;
import top.egon.cola.component.accessguard.adapter.programmatic.DefaultAccessGuardClient;
import top.egon.cola.component.accessguard.adapter.programmatic.DefaultAccessListManager;
import top.egon.cola.component.accessguard.api.AccessGuardClient;
import top.egon.cola.component.accessguard.api.AccessListManager;
import top.egon.cola.component.accessguard.core.DefaultGuardEngine;
import top.egon.cola.component.accessguard.core.GuardAdmissionPipeline;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.GuardExecutionCoordinator;
import top.egon.cola.component.accessguard.core.failure.DefaultFailurePolicyResolver;
import top.egon.cola.component.accessguard.core.failure.FailurePolicyResolver;
import top.egon.cola.component.accessguard.core.plan.AccessGuardRuntimeRefresher;
import top.egon.cola.component.accessguard.core.plan.DefaultGuardPlanResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlanResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSource;
import top.egon.cola.component.accessguard.core.plan.GuardPlanValidator;
import top.egon.cola.component.accessguard.core.plan.PropertiesGuardPlanSource;
import top.egon.cola.component.accessguard.execution.async.CompletionStageGuardExecutor;
import top.egon.cola.component.accessguard.execution.reactive.ReactiveGuardExecutor;
import top.egon.cola.component.accessguard.key.CompositeGuardKeyResolver;
import top.egon.cola.component.accessguard.key.GuardKeyResolver;
import top.egon.cola.component.accessguard.key.HmacSha256KeyHasher;
import top.egon.cola.component.accessguard.key.KeyHasher;
import top.egon.cola.component.accessguard.key.TrustedProxyMatcher;
import top.egon.cola.component.accessguard.key.contributor.ArgumentKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.AttributeKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.BindingKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.ClientIpKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.GlobalKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.GuardKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.HttpHeaderKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.PrincipalKeyContributor;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.allow.AllowListPolicy;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.risk.LoggingRiskEventSink;
import top.egon.cola.component.accessguard.risk.RiskAuditEmitter;
import top.egon.cola.component.accessguard.risk.RiskEventSink;
import top.egon.cola.component.accessguard.risk.RiskFieldExtractor;
import top.egon.cola.component.accessguard.store.AccessGuardStorageIntegration;
import top.egon.cola.component.accessguard.store.AllowListStore;
import top.egon.cola.component.accessguard.store.DenyListStore;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.net.InetAddress;
import java.util.List;

@AutoConfiguration(
        after = ValidationAutoConfiguration.class,
        afterName = "top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusAutoConfiguration")
@EnableConfigurationProperties(AccessGuardProperties.class)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AccessGuardCoreAutoConfiguration {

    @Bean(name = "egonColaValidationUtils")
    @ConditionalOnMissingBean(name = "egonColaValidationUtils")
    public ValidationUtils egonColaValidationUtils(ObjectProvider<Validator> validators) {
        return new ValidationUtils(validators.getIfAvailable(
                () -> Validation.buildDefaultValidatorFactory().getValidator()));
    }

    @Bean
    @ConditionalOnMissingBean
    public GuardPlanValidator accessGuardPlanValidator(
            @Qualifier("egonColaValidationUtils") ValidationUtils validationUtils) {
        return new GuardPlanValidator(validationUtils);
    }

    @Bean
    @ConditionalOnMissingBean
    public PropertiesGuardPlanSource accessGuardPropertiesPlanSource(AccessGuardProperties properties) {
        return new PropertiesGuardPlanSource(properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public AccessGuardRuntimeRefresher accessGuardRuntimeRefresher(
            Environment environment,
            PropertiesGuardPlanSource planSource
    ) {
        return new AccessGuardRuntimeRefresher(environment, planSource);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(GuardPlanResolver.class)
    public DefaultGuardPlanResolver accessGuardPlanResolver(
            List<GuardPlanSource> sources,
            GuardPlanValidator validator,
            PropertiesGuardPlanSource propertiesSource,
            ObjectProvider<GuardEventPublisher> eventPublishers
    ) {
        GuardEventPublisher eventPublisher = eventPublishers.getIfAvailable(GuardEventPublisher::noop);
        return new DefaultGuardPlanResolver(sources, validator, event -> {
            AccessGuardProperties.Rule rule = propertiesSource.currentProperties().getRules().get(event.ruleId());
            if (rule == null || rule.getObservability().isMetrics()) {
                try {
                    eventPublisher.publishPlanChanged(event);
                } catch (RuntimeException ignored) {
                    // Plan activation is independent from optional observability delivery.
                }
            }
        });
    }

    @Bean
    @ConditionalOnMissingBean
    public TrustedProxyMatcher accessGuardTrustedProxyMatcher(AccessGuardProperties properties) {
        return new TrustedProxyMatcher(properties.getKey().getTrustedProxies());
    }

    @Bean
    @ConditionalOnMissingBean
    public ArgumentKeyContributor accessGuardArgumentKeyContributor() {
        return new ArgumentKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public AttributeKeyContributor accessGuardAttributeKeyContributor() {
        return new AttributeKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public GlobalKeyContributor accessGuardGlobalKeyContributor() {
        return new GlobalKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public PrincipalKeyContributor accessGuardPrincipalKeyContributor() {
        return new PrincipalKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public BindingKeyContributor accessGuardBindingKeyContributor() {
        return new BindingKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public HttpHeaderKeyContributor accessGuardHttpHeaderKeyContributor() {
        return new HttpHeaderKeyContributor();
    }

    @Bean
    @ConditionalOnMissingBean
    public ClientIpKeyContributor accessGuardClientIpKeyContributor(TrustedProxyMatcher trustedProxyMatcher) {
        return new ClientIpKeyContributor(trustedProxyMatcher);
    }

    @Bean
    @ConditionalOnMissingBean(KeyHasher.class)
    public HmacSha256KeyHasher accessGuardKeyHasher() {
        return new HmacSha256KeyHasher();
    }

    @Bean
    @ConditionalOnMissingBean(GuardKeyResolver.class)
    public CompositeGuardKeyResolver accessGuardKeyResolver(
            List<GuardKeyContributor> contributors,
            KeyHasher keyHasher
    ) {
        return new CompositeGuardKeyResolver(contributors, keyHasher);
    }

    @Bean
    @ConditionalOnMissingBean
    public FailurePolicyResolver accessGuardFailurePolicyResolver() {
        return new DefaultFailurePolicyResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    public AllowListPolicy accessGuardAllowListPolicy(AllowListStore allowListStore) {
        return new AllowListPolicy(allowListStore);
    }

    @Bean
    @ConditionalOnMissingBean
    public DenyListPolicy accessGuardDenyListPolicy(DenyListStore denyListStore) {
        return new DenyListPolicy(denyListStore);
    }

    @Bean
    @ConditionalOnMissingBean
    public RiskFieldExtractor accessGuardRiskFieldExtractor() {
        return new RiskFieldExtractor();
    }

    @Bean
    @ConditionalOnMissingBean(RiskEventSink.class)
    public LoggingRiskEventSink accessGuardRiskEventSink(ObjectProvider<ObjectMapper> objectMappers) {
        ObjectMapper mapper = objectMappers.getIfAvailable(ObjectMapper::new);
        return new LoggingRiskEventSink(mapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public RiskAuditEmitter accessGuardRiskAuditEmitter(
            RiskEventSink riskEventSink,
            RiskFieldExtractor fieldExtractor,
            PropertiesGuardPlanSource propertiesSource,
            Environment environment
    ) {
        String instanceId = resolveInstanceId(environment);
        return new RiskAuditEmitter(riskEventSink, fieldExtractor, propertiesSource::currentProperties, instanceId);
    }

    @Bean
    @ConditionalOnMissingBean
    public GuardAdmissionPipeline accessGuardAdmissionPipeline(
            GuardPlanResolver planResolver,
            GuardKeyResolver keyResolver,
            List<GuardPolicy> policies,
            FailurePolicyResolver failurePolicyResolver,
            PropertiesGuardPlanSource propertiesSource,
            AccessGuardProperties properties
    ) {
        return new GuardAdmissionPipeline(
                planResolver,
                keyResolver,
                policies,
                failurePolicyResolver,
                propertiesSource::isGlobalEnabled,
                System::nanoTime,
                properties.getStorage().name(),
                properties.getEngine().name());
    }

    @Bean
    @ConditionalOnMissingBean
    public GuardExecutionCoordinator accessGuardExecutionCoordinator(
            ObjectProvider<GuardEventPublisher> eventPublishers,
            ObjectProvider<RiskAuditEmitter> riskAuditEmitters
    ) {
        return new GuardExecutionCoordinator(
                System::nanoTime,
                eventPublishers.getIfAvailable(GuardEventPublisher::noop),
                riskAuditEmitters.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(GuardEngine.class)
    public DefaultGuardEngine accessGuardEngine(
            GuardAdmissionPipeline admissionPipeline,
            GuardExecutionCoordinator executionCoordinator
    ) {
        return new DefaultGuardEngine(admissionPipeline, executionCoordinator);
    }

    @Bean
    @ConditionalOnMissingBean
    public CompletionStageGuardExecutor accessGuardCompletionStageExecutor(GuardEngine engine) {
        return new CompletionStageGuardExecutor(engine);
    }

    @Bean
    @ConditionalOnMissingBean(AccessGuardClient.class)
    public DefaultAccessGuardClient accessGuardClient(GuardEngine engine) {
        return new DefaultAccessGuardClient(engine);
    }

    @Bean
    @ConditionalOnMissingBean(AccessListManager.class)
    public DefaultAccessListManager accessGuardListManager(
            DenyListStore denyListStore,
            AllowListStore allowListStore,
            KeyHasher keyHasher,
            AccessGuardProperties properties
    ) {
        return new DefaultAccessListManager(denyListStore, allowListStore, keyHasher, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public GuardBindingResolver accessGuardBindingResolver() {
        return new GuardBindingResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    public AccessGuardStartupValidator accessGuardStartupValidator(
            AccessGuardProperties properties,
            GuardPlanResolver planResolver,
            GuardBindingResolver bindingResolver,
            ListableBeanFactory beanFactory,
            ObjectProvider<AccessGuardStorageIntegration> storageIntegrations,
            ObjectProvider<ReactiveGuardExecutor> reactiveExecutors,
            @Qualifier("egonColaValidationUtils") ValidationUtils validationUtils
    ) {
        return new AccessGuardStartupValidator(
                properties,
                planResolver,
                bindingResolver,
                beanFactory,
                storageIntegrations,
                reactiveExecutors,
                validationUtils);
    }

    private static String resolveInstanceId(Environment environment) {
        String pod = environment.getProperty("HOSTNAME");
        if (pod != null && !pod.isBlank()) {
            return pod.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "local";
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.web.context.request.RequestContextHolder")
    static class ServletEnricherConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "accessGuardServletInvocationEnricher")
        GuardInvocationAttributeEnricher accessGuardServletInvocationEnricher() {
            return new top.egon.cola.component.accessguard.adapter.aop.ServletGuardInvocationEnricher();
        }
    }
}
