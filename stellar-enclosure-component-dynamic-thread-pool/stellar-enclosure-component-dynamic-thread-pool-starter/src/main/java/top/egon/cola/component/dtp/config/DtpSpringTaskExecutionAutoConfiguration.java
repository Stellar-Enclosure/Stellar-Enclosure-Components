package top.egon.cola.component.dtp.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;
import top.egon.cola.component.dtp.executor.ManagedExecutorRegistry;
import top.egon.cola.component.dtp.executor.support.ResizableCapacityBlockingQueue;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Replaces Spring Boot's default {@code applicationTaskExecutor} with a DTP-managed
 * {@link ThreadPoolTaskExecutor} backed by {@link ResizableCapacityBlockingQueue}.
 */
@AutoConfiguration(after = DynamicThreadPoolAutoConfig.class, before = TaskExecutionAutoConfiguration.class)
@ConditionalOnClass(ThreadPoolTaskExecutor.class)
@ConditionalOnBean(ManagedExecutorRegistry.class)
@ConditionalOnProperty(prefix = "egon.cola.component.dtp", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(prefix = "egon.cola.component.dtp.spring-default-executor", name = "enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class DtpSpringTaskExecutionAutoConfiguration {

    @Bean(name = {"applicationTaskExecutor", "taskExecutor"})
    @ConditionalOnMissingBean(name = "applicationTaskExecutor")
    public ThreadPoolTaskExecutor applicationTaskExecutor(DynamicThreadPoolAutoProperties properties,
                                                          Environment environment) {
        DynamicThreadPoolAutoProperties.SpringDefaultExecutor cfg = properties.getSpringDefaultExecutor();
        int coreSize = environment.getProperty("spring.task.execution.pool.core-size", Integer.class, cfg.getCorePoolSize());
        int maxSize = Math.max(coreSize,
                environment.getProperty("spring.task.execution.pool.max-size", Integer.class, cfg.getMaxPoolSize()));
        int queueCapacity = environment.getProperty("spring.task.execution.pool.queue-capacity", Integer.class, cfg.getQueueCapacity());
        String prefix = environment.getProperty("spring.task.execution.thread-name-prefix", cfg.getThreadNamePrefix());
        if (!StringUtils.hasText(prefix)) {
            prefix = "dtp-app-async-";
        }
        int resolvedQueueCapacity = Math.max(1, queueCapacity);

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
            @Override
            protected BlockingQueue<Runnable> createQueue(int capacity) {
                return new ResizableCapacityBlockingQueue<>(Math.max(1, capacity));
            }
        };
        executor.setCorePoolSize(Math.max(1, coreSize));
        executor.setMaxPoolSize(Math.max(1, maxSize));
        executor.setQueueCapacity(resolvedQueueCapacity);
        executor.setKeepAliveSeconds(Math.max(0, cfg.getKeepAliveSeconds()));
        executor.setAllowCoreThreadTimeOut(cfg.isAllowCoreThreadTimeOut());
        executor.setThreadNamePrefix(prefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(Math.max(0, cfg.getAwaitTerminationSeconds()));
        log.info("DTP 已接管 Spring 默认线程池 applicationTaskExecutor: core={}, max={}, queueCapacity={}, prefix={}",
                executor.getCorePoolSize(), executor.getMaxPoolSize(), resolvedQueueCapacity, prefix);
        return executor;
    }
}
