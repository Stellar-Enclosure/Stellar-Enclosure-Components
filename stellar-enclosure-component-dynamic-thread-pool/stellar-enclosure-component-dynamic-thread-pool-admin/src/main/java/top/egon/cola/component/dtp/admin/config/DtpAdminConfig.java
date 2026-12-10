package top.egon.cola.component.dtp.admin.config;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.dtp.registry.IRegistry;
import top.egon.cola.component.dtp.registry.redis.RedisRegistry;

/**
 * Admin infrastructure beans decoupled from controller classes.
 */
@Configuration(proxyBeanMethods = false)
public class DtpAdminConfig {

    @Bean("dtpAdminValidationUtils")
    @ConditionalOnMissingBean(name = "dtpAdminValidationUtils")
    public ValidationUtils dtpAdminValidationUtils(ObjectProvider<Validator> validators) {
        return new ValidationUtils(validators.getIfAvailable(
                () -> Validation.buildDefaultValidatorFactory().getValidator()));
    }

    @Bean("dtpAdminRegistry")
    @ConditionalOnMissingBean(name = "dtpAdminRegistry")
    public IRegistry dtpAdminRegistry(@Qualifier("redissonClient") RedissonClient redissonClient) {
        return new RedisRegistry(redissonClient);
    }
}
