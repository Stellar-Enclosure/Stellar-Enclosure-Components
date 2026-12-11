package top.egon.cola.component.accessguard.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Fallback;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;

@AutoConfiguration
@ConditionalOnProperty(
        prefix = AccessGuardProperties.PREFIX,
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AccessGuardLocalStoreAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Clock accessGuardClock() {
        return Clock.systemUTC();
    }

    @Bean
    @Fallback
    @ConditionalOnMissingBean(name = "accessGuardLocalDenyListStore")
    public LocalDenyListStore accessGuardLocalDenyListStore(Clock accessGuardClock, AccessGuardProperties properties) {
        return new LocalDenyListStore(accessGuardClock, properties.getLocal().getMaxEntries());
    }

    @Bean
    @Fallback
    @ConditionalOnMissingBean(name = "accessGuardLocalAllowListStore")
    public LocalAllowListStore accessGuardLocalAllowListStore(Clock accessGuardClock, AccessGuardProperties properties) {
        return new LocalAllowListStore(accessGuardClock, properties.getLocal().getMaxEntries());
    }
}
