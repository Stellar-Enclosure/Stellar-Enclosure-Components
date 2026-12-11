package top.egon.cola.component.dtp.config;

import top.egon.cola.component.dtp.exception.LoggingDtpTaskExceptionHandler;
import top.egon.cola.component.dtp.exception.DtpTaskExceptionHandler;
import top.egon.cola.component.dtp.context.DtpTaskContextManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import org.redisson.Redisson;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.beans.factory.ObjectProvider;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.dtp.executor.ThreadManage;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import top.egon.cola.component.dtp.domain.DynamicThreadPoolService;
import top.egon.cola.component.dtp.domain.IDynamicThreadPoolService;
import top.egon.cola.component.dtp.executor.ManagedExecutorRegistry;
import top.egon.cola.component.dtp.metrics.DtpMeterBinder;
import top.egon.cola.component.dtp.registry.IRegistry;
import top.egon.cola.component.dtp.registry.model.DtpConfigChangeMessage;
import top.egon.cola.component.dtp.registry.model.DtpRedisKeys;
import top.egon.cola.component.dtp.registry.redis.DtpRedisCodecFactory;
import top.egon.cola.component.dtp.registry.redis.RedisRegistry;
import top.egon.cola.component.dtp.trigger.job.ThreadPoolDataReportJob;
import top.egon.cola.component.dtp.trigger.listener.ThreadPoolConfigAdjustListener;

import java.lang.management.ManagementFactory;

/**
 * @ClassName: DynamicThreadPoolAutoConfig
 * @description: 动态配置入口
 * @author: 有罗敷的马同学
 * @datetime: 2025Year-01Month-05Day-21:14
 * @Version: 1.0
 */
@AutoConfiguration(
        after = ValidationAutoConfiguration.class,
        afterName = "top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusAutoConfiguration"
)
@EnableConfigurationProperties(DynamicThreadPoolAutoProperties.class)
@ConditionalOnProperty(prefix = "egon.cola.component.dtp", name = "enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class DynamicThreadPoolAutoConfig {

    @Bean("dynamicThreadRedissonClient")
    @ConditionalOnMissingBean(name = "dynamicThreadRedissonClient")
    @ConditionalOnProperty(prefix = "egon.cola.component.dtp.registry", name = "type", havingValue = "redis", matchIfMissing = true)
    public RedissonClient redissonClient(DynamicThreadPoolAutoProperties properties) {
        DynamicThreadPoolAutoProperties.Redis redis = properties.getRegistry().getRedis();
        Config config = DtpRedisCodecFactory.createConfig(
                redis.getHost(),
                redis.getPort(),
                redis.getUsername(),
                redis.getPassword(),
                redis.getDatabase(),
                redis.isSsl(),
                redis.isCluster(),
                redis.getPoolSize(),
                redis.getMinIdleSize(),
                redis.getIdleTimeout(),
                redis.getConnectTimeout(),
                redis.getRetryAttempts(),
                redis.getRetryInterval(),
                redis.getPingInterval(),
                redis.isKeepAlive()
        );

        RedissonClient redissonClient = Redisson.create(config);
        log.info("动态线程池，注册器（redis）链接初始化完成。{} {} {}", redis.getHost(), redis.getPoolSize(), !redissonClient.isShutdown());
        return redissonClient;
    }

    static ObjectMapper createRedisObjectMapper() {
        return DtpRedisCodecFactory.createRedisObjectMapper();
    }

    @Bean("redisRegistry")
    @ConditionalOnMissingBean(IRegistry.class)
    @ConditionalOnBean(name = "dynamicThreadRedissonClient")
    public IRegistry redisRegistry(@Qualifier("dynamicThreadRedissonClient") RedissonClient dynamicThreadRedissonClient,
                                   DynamicThreadPoolAutoProperties properties) {
        return new RedisRegistry(dynamicThreadRedissonClient, properties.getReport().getInterval());
    }

    public ManagedExecutorRegistry managedExecutorRegistry(ApplicationContext applicationContext,
                                                            DynamicThreadPoolAutoProperties properties) {
        String appName = resolveAppName(applicationContext, properties);
        return new ManagedExecutorRegistry(appName, resolveInstanceId(applicationContext, properties, appName), properties);
    }

    @Bean("managedExecutorRegistry")
    public ManagedExecutorRegistry managedExecutorRegistry(ApplicationContext context, DynamicThreadPoolAutoProperties properties,
            @Qualifier("dtpTaskContextManager") ObjectProvider<DtpTaskContextManager> contexts,
            @Qualifier("dtpTaskExceptionHandler") ObjectProvider<DtpTaskExceptionHandler> handlers,
            ObjectProvider<ValidationUtils> validation) {
        String appName = resolveAppName(context, properties);
        var fallback = new DtpTaskContextManager();
        return new ManagedExecutorRegistry(appName, resolveInstanceId(context, properties, appName), properties,
                () -> contexts.getIfAvailable(() -> fallback),
                () -> handlers.getIfAvailable(LoggingDtpTaskExceptionHandler::new),
                validation::getIfAvailable);
    }

    /** 保留手工调用自动配置工厂的历史签名；正常自动发现使用初始化后登记。 */
    public ManagedExecutorRegistry managedExecutorRegistry(ApplicationContext context, DynamicThreadPoolAutoProperties properties,
            java.util.Map<String, java.util.concurrent.ThreadPoolExecutor> platform,
            java.util.Map<String, org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor> spring,
            java.util.Map<String, top.egon.cola.component.dtp.executor.virtual.BoundedVirtualThreadExecutor> virtual) {
        ManagedExecutorRegistry registry = managedExecutorRegistry(context, properties);
        platform.forEach(registry::registerBean);
        spring.forEach(registry::registerBean);
        virtual.forEach(registry::registerBean);
        return registry;
    }

    @Bean("dtpExecutorBeanPostProcessor")
    public static DtpExecutorBeanPostProcessor dtpExecutorBeanPostProcessor(
            @Qualifier("managedExecutorRegistry") ObjectProvider<ManagedExecutorRegistry> registry,
            ObjectProvider<DynamicThreadPoolAutoProperties> properties) {
        return new DtpExecutorBeanPostProcessor(registry, properties);
    }

    @Bean("dtpValidationUtils")
    @ConditionalOnMissingBean(ValidationUtils.class)
    public ValidationUtils dtpValidationUtils(ObjectProvider<Validator> validators) {
        return new ValidationUtils(validators.getIfAvailable(
                () -> Validation.buildDefaultValidatorFactory().getValidator()));
    }

    @Bean("threadManage")
    @ConditionalOnMissingBean(name = "threadManage")
    public ThreadManage threadManage(@Qualifier("managedExecutorRegistry") ManagedExecutorRegistry registry,
                                      @Qualifier("dynamicThreadPollService") IDynamicThreadPoolService service,
                                      ValidationUtils validation) {
        return new ThreadManage(registry, service, validation);
    }

    @Bean({"dynamicThreadPollService", "dynamicThreadPoolService"})
    @ConditionalOnMissingBean(IDynamicThreadPoolService.class)
    public DynamicThreadPoolService dynamicThreadPollService(
            @Qualifier("managedExecutorRegistry") ManagedExecutorRegistry managedExecutorRegistry,
            ValidationUtils validation) {
        return new DynamicThreadPoolService(managedExecutorRegistry, validation);
    }

    public DynamicThreadPoolService dynamicThreadPollService(ManagedExecutorRegistry registry) {
        return new DynamicThreadPoolService(registry);
    }

    public ThreadPoolConfigAdjustListener threadPoolConfigAdjustListener(IDynamicThreadPoolService service, IRegistry registry) {
        return new ThreadPoolConfigAdjustListener(service, registry);
    }

    @Bean("threadPoolConfigAdjustListener")
    public ThreadPoolConfigAdjustListener threadPoolConfigAdjustListener(
            @Qualifier("dynamicThreadPollService") IDynamicThreadPoolService dynamicThreadPoolService,
            @Qualifier("redisRegistry") IRegistry registry, ApplicationContext context, DynamicThreadPoolAutoProperties properties) {
        String appName = resolveAppName(context, properties);
        return new ThreadPoolConfigAdjustListener(dynamicThreadPoolService, registry, appName, resolveInstanceId(context, properties, appName));
    }

    @Bean(name = "dynamicThreadPoolRedisTopic")
    @ConditionalOnBean(name = "dynamicThreadRedissonClient")
    public RTopic dynamicThreadPoolRedisTopic(ApplicationContext applicationContext,
                                             DynamicThreadPoolAutoProperties properties,
                                             @Qualifier("dynamicThreadRedissonClient") RedissonClient redissonClient,
                                             ThreadPoolConfigAdjustListener threadPoolConfigAdjustListener) {
        String appName = resolveAppName(applicationContext, properties);
        RTopic topic = redissonClient.getTopic(DtpRedisKeys.changeTopic(appName));
        topic.addListener(DtpConfigChangeMessage.class, threadPoolConfigAdjustListener);
        return topic;
    }

    String resolveAppName(ApplicationContext applicationContext, DynamicThreadPoolAutoProperties properties) {
        return resolveAppName(applicationContext.getEnvironment(), properties);
    }

    public static String resolveAppName(Environment environment, DynamicThreadPoolAutoProperties properties) {
        if (properties != null && StringUtils.hasText(properties.getAppName())) {
            return properties.getAppName();
        }
        String springApplicationName = environment == null ? null : environment.getProperty("spring.application.name");
        if (StringUtils.hasText(springApplicationName)) {
            return springApplicationName;
        }
        return "default-app";
    }

    String resolveInstanceId(ApplicationContext applicationContext, DynamicThreadPoolAutoProperties properties, String appName) {
        return resolveInstanceId(applicationContext.getEnvironment(), properties, appName);
    }

    public static String resolveInstanceId(Environment environment, DynamicThreadPoolAutoProperties properties, String appName) {
        if (properties != null && StringUtils.hasText(properties.getInstanceId())) {
            return properties.getInstanceId();
        }
        String serverPort = environment == null ? null : environment.getProperty("server.port");
        if (StringUtils.hasText(serverPort) && !"0".equals(serverPort.trim())) {
            return appName + "-" + serverPort.trim();
        }
        return appName + "-" + ManagementFactory.getRuntimeMXBean().getName();
    }

    @Configuration
    @EnableConfigurationProperties(DynamicThreadPoolAutoProperties.class)
    @EnableScheduling
    @ConditionalOnProperty(prefix = "egon.cola.component.dtp.report", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class DtpReportConfiguration {

        @Bean("dtpReportTaskScheduler")
        @ConditionalOnMissingBean(name = "dtpReportTaskScheduler")
        public TaskScheduler dtpReportTaskScheduler() {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setPoolSize(1);
            scheduler.setThreadNamePrefix("dtp-report-");
            scheduler.setDaemon(true);
            scheduler.setWaitForTasksToCompleteOnShutdown(false);
            return scheduler;
        }

        @Bean("threadPoolDataReportJob")
        public ThreadPoolDataReportJob threadPoolDataReportJob(IDynamicThreadPoolService dynamicThreadPoolService,
                                                               IRegistry registry, DynamicThreadPoolAutoProperties properties) {
            return new ThreadPoolDataReportJob(dynamicThreadPoolService, registry, properties);
        }

    }

    @Configuration
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class DtpMetricsConfiguration {

        @Bean("dtpMeterBinder")
        @ConditionalOnBean(MeterRegistry.class)
        public DtpMeterBinder dtpMeterBinder(ManagedExecutorRegistry managedExecutorRegistry) {
            return new DtpMeterBinder(managedExecutorRegistry);
        }

    }

}
