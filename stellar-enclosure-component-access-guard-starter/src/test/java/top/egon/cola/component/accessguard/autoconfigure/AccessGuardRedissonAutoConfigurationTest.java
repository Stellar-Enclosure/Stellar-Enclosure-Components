package top.egon.cola.component.accessguard.autoconfigure;

import org.junit.jupiter.api.Test;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.accessguard.store.AllowListStore;
import top.egon.cola.component.accessguard.store.DenyListStore;
import top.egon.cola.component.accessguard.store.redisson.RedissonAllowListStore;
import top.egon.cola.component.accessguard.store.redisson.RedissonDenyListStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccessGuardRedissonAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AccessGuardRedissonAutoConfiguration.class,
                    AccessGuardLocalStoreAutoConfiguration.class,
                    AccessGuardCoreAutoConfiguration.class));

    @Test
    void installsRedissonListStoresWhenStorageIsRedisson() {
        RedissonClient client = mock(RedissonClient.class);
        RTopic topic = mock(RTopic.class);
        when(client.getTopic(anyString(), any())).thenReturn(topic);

        runner.withBean("redissonClient", RedissonClient.class, () -> client)
                .withPropertyValues(
                        "spring.application.name=payment-server",
                        "egon.cola.component.access-guard.storage=REDISSON",
                        "egon.cola.component.access-guard.redisson.list-mirror-enabled=true",
                        "egon.cola.component.access-guard.redisson.list-mirror-max-entries=200000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(DenyListStore.class)).isInstanceOf(RedissonDenyListStore.class);
                    assertThat(context.getBean(AllowListStore.class)).isInstanceOf(RedissonAllowListStore.class);
                });
    }
}
