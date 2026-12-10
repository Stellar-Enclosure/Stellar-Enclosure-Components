package top.egon.cola.component.dtp.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.component.dtp.config.DtpTaskContextAutoConfiguration;
import top.egon.cola.component.dtp.config.DynamicThreadPoolAutoConfig;
import top.egon.cola.component.dtp.registry.redis.DtpRedisCodecFactory;

@SpringBootApplication(
        exclude = {
                DynamicThreadPoolAutoConfig.class,
                DtpTaskContextAutoConfiguration.class
        },
        scanBasePackages = {
                "top.egon.cola.component.dtp.admin.config",
                "top.egon.cola.component.dtp.admin.trigger",
                "top.egon.cola.component.dtp.admin.manifest"
        }
)
public class AdminApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }

    @Configuration
    @EnableConfigurationProperties(RedisClientConfigProperties.class)
    public static class RedisClientConfig {

        @Bean("redissonClient")
        public RedissonClient redissonClient(ConfigurableApplicationContext applicationContext, RedisClientConfigProperties properties) {
            Config config = DtpRedisCodecFactory.createSingleServerConfig(
                    properties.getHost(),
                    properties.getPort(),
                    properties.getPassword(),
                    properties.getDatabase(),
                    properties.getPoolSize(),
                    properties.getMinIdleSize(),
                    properties.getIdleTimeout(),
                    properties.getConnectTimeout(),
                    properties.getRetryAttempts(),
                    properties.getRetryInterval(),
                    properties.getPingInterval(),
                    properties.isKeepAlive()
            );

            return Redisson.create(config);
        }

        static ObjectMapper createRedisObjectMapper() {
            return DtpRedisCodecFactory.createRedisObjectMapper();
        }

    }


    @Data
    @ConfigurationProperties(prefix = "egon.cola.component.dtp.registry.redis", ignoreInvalidFields = true)
    public static class RedisClientConfigProperties {
        /**
         * host:ip
         */
        private String host = "127.0.0.1";
        /**
         * 端口
         */
        private int port = 6379;
        /**
         * 账密
         */
        private String password;
        /**
         * Redis database
         */
        private int database = 0;
        /**
         * 设置连接池的大小，默认为 64
         */
        private int poolSize = 64;
        /**
         * 设置连接池的最小空闲连接数，默认为 10
         */
        private int minIdleSize = 10;
        /**
         * 设置连接的最大空闲时间（单位：毫秒），超过该时间的空闲连接将被关闭，默认为 10000
         */
        private int idleTimeout = 10000;
        /**
         * 设置连接超时时间（单位：毫秒），默认为 10000
         */
        private int connectTimeout = 10000;
        /**
         * 设置连接重试次数，默认为 3
         */
        private int retryAttempts = 3;
        /**
         * 设置连接重试的间隔时间（单位：毫秒），默认为 1000
         */
        private int retryInterval = 1000;
        /**
         * 设置定期检查连接是否可用的时间间隔（单位：毫秒），默认为 0，表示不进行定期检查
         */
        private int pingInterval = 0;
        /**
         * 设置是否保持长连接，默认为 true
         */
        private boolean keepAlive = true;
    }

}
