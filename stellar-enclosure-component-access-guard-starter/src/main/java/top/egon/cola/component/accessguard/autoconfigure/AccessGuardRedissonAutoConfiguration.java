package top.egon.cola.component.accessguard.autoconfigure;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import top.egon.cola.component.accessguard.store.AccessGuardStorageIntegration;
import top.egon.cola.component.accessguard.store.AllowListStore;
import top.egon.cola.component.accessguard.store.DenyListStore;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;
import top.egon.cola.component.accessguard.store.redisson.AccessGuardRedisKeyFactory;
import top.egon.cola.component.accessguard.store.redisson.RedissonAllowListStore;
import top.egon.cola.component.accessguard.store.redisson.RedissonDenyListStore;

import java.util.Arrays;

@AutoConfiguration(before = {
        AccessGuardLocalStoreAutoConfiguration.class,
        AccessGuardCoreAutoConfiguration.class
})
@EnableConfigurationProperties(AccessGuardProperties.class)
@ConditionalOnClass(RedissonClient.class)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "storage",
        havingValue = "REDISSON")
public class AccessGuardRedissonAutoConfiguration {

    @Bean
    SelectedRedissonClient accessGuardSelectedRedissonClient(
            ListableBeanFactory beanFactory,
            AccessGuardProperties properties
    ) {
        return new SelectedRedissonClient(resolveClient(beanFactory, properties.getRedisson().getClientBeanName()));
    }

    @Bean
    @ConditionalOnMissingBean
    AccessGuardRedisKeyFactory accessGuardRedisKeyFactory(
            AccessGuardProperties properties,
            Environment environment
    ) {
        String application = properties.getRedisson().getApplication();
        if (application == null || application.isBlank()) {
            application = environment.getProperty("spring.application.name", "");
        }
        if (application.isBlank()) {
            throw new IllegalStateException(
                    "REDISSON storage requires spring.application.name or access-guard.redisson.application");
        }
        return new AccessGuardRedisKeyFactory(properties.getRedisson().getKeyPrefix(), application);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(value = DenyListStore.class, ignored = LocalDenyListStore.class)
    RedissonDenyListStore accessGuardRedissonDenyListStore(
            SelectedRedissonClient selected,
            AccessGuardRedisKeyFactory keyFactory,
            AccessGuardProperties properties
    ) {
        AccessGuardProperties.Redisson redisson = properties.getRedisson();
        return new RedissonDenyListStore(
                selected.client(),
                keyFactory,
                redisson.isListMirrorEnabled(),
                redisson.getListMirrorMaxEntries(),
                redisson.getListMirrorSyncInterval(),
                redisson.getListCacheTtl(),
                redisson.getListCacheMaxEntries());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(value = AllowListStore.class, ignored = LocalAllowListStore.class)
    RedissonAllowListStore accessGuardRedissonAllowListStore(
            SelectedRedissonClient selected,
            AccessGuardRedisKeyFactory keyFactory,
            AccessGuardProperties properties
    ) {
        AccessGuardProperties.Redisson redisson = properties.getRedisson();
        return new RedissonAllowListStore(
                selected.client(),
                keyFactory,
                redisson.isListMirrorEnabled(),
                redisson.getListMirrorMaxEntries(),
                redisson.getListMirrorSyncInterval(),
                redisson.getListCacheTtl(),
                redisson.getListCacheMaxEntries());
    }

    @Bean
    AccessGuardStorageIntegration accessGuardRedissonStorageIntegration() {
        return () -> AccessGuardProperties.Storage.REDISSON.name();
    }

    private static RedissonClient resolveClient(ListableBeanFactory beanFactory, String configuredName) {
        if (configuredName == null || configuredName.isBlank()) {
            String[] names = beanFactory.getBeanNamesForType(RedissonClient.class, false, false);
            if (names.length != 1) {
                throw new IllegalStateException(
                        "REDISSON storage requires exactly one RedissonClient when client-bean-name is blank; found "
                                + names.length + " " + Arrays.toString(names));
            }
            return beanFactory.getBean(names[0], RedissonClient.class);
        }
        if (!beanFactory.containsBean(configuredName)) {
            throw new IllegalStateException(
                    "REDISSON storage could not find RedissonClient bean '" + configuredName + "'");
        }
        return beanFactory.getBean(configuredName, RedissonClient.class);
    }

    static final class SelectedRedissonClient {

        private final RedissonClient client;

        private SelectedRedissonClient(RedissonClient client) {
            this.client = client;
        }

        RedissonClient client() {
            return client;
        }
    }
}
