package top.egon.cola.component.dtp.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import top.egon.cola.component.dtp.executor.ManagedExecutorRegistry;
import top.egon.cola.component.dtp.executor.virtual.BoundedVirtualThreadExecutor;

import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * @description 初始化后登记原执行器对象，避免收集全部 Bean 带来的创建循环
 */
@Slf4j
public class DtpExecutorBeanPostProcessor implements BeanPostProcessor, BeanFactoryAware {

    private final ObjectProvider<ManagedExecutorRegistry> registry;
    private final ObjectProvider<DynamicThreadPoolAutoProperties> propertiesProvider;

    private BeanFactory beanFactory;

    public DtpExecutorBeanPostProcessor(@Qualifier("managedExecutorRegistry") ObjectProvider<ManagedExecutorRegistry> registry) {
        this(registry, null);
    }

    @Autowired
    public DtpExecutorBeanPostProcessor(@Qualifier("managedExecutorRegistry") ObjectProvider<ManagedExecutorRegistry> registry,
                                        ObjectProvider<DynamicThreadPoolAutoProperties> propertiesProvider) {
        this.registry = registry;
        this.propertiesProvider = propertiesProvider;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) { this.beanFactory = beanFactory; }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof ThreadPoolExecutor || bean instanceof ThreadPoolTaskExecutor
                || bean instanceof BoundedVirtualThreadExecutor) {
            if (!shouldManage(beanName)) {
                return bean;
            }
            registry.getObject().registerBean(beanName, bean);
            if (beanFactory != null) {
                for (String alias : beanFactory.getAliases(beanName)) {
                    if (shouldManage(alias)) {
                        registry.getObject().registerBean(alias, bean);
                    }
                }
            }
        }
        return bean;
    }

    private boolean shouldManage(String name) {
        DynamicThreadPoolAutoProperties properties = propertiesProvider == null ? null : propertiesProvider.getIfAvailable();
        if (properties == null) {
            return true;
        }
        List<String> excludes = properties.getExcludeExecutors();
        if (excludes != null && excludes.contains(name)) {
            return false;
        }
        List<String> includes = properties.getIncludeExecutors();
        return includes == null || includes.isEmpty() || includes.contains(name);
    }
}
