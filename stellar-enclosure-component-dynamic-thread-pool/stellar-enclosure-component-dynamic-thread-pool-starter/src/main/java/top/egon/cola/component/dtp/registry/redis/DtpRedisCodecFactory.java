package top.egon.cola.component.dtp.registry.redis;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.config.ClusterServersConfig;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.util.StringUtils;

/**
 * Shared Redisson codec and single-server configuration factory for starter and admin.
 * Restricts polymorphic deserialization to DTP and core JDK packages.
 */
public final class DtpRedisCodecFactory {

    private DtpRedisCodecFactory() {
    }

    public static ObjectMapper createRedisObjectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        PolymorphicTypeValidator typeValidator = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("top.egon.cola.component.dtp.")
                .allowIfSubType("java.util.")
                .allowIfSubType("java.time.")
                .build();
        objectMapper.activateDefaultTyping(
                typeValidator,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );
        objectMapper.setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.ANY);
        return objectMapper;
    }

    public static JsonJacksonCodec createCodec() {
        return new JsonJacksonCodec(createRedisObjectMapper());
    }

    public static Config createSingleServerConfig(String host,
                                                  int port,
                                                  String password,
                                                  int database,
                                                  int poolSize,
                                                  int minIdleSize,
                                                  int idleTimeout,
                                                  int connectTimeout,
                                                  int retryAttempts,
                                                  int retryInterval,
                                                  int pingInterval,
                                                  boolean keepAlive) {
        if (!StringUtils.hasText(host)) {
            throw new IllegalArgumentException("redis host must not be blank");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("redis port must be in range 1..65535");
        }
        Config config = new Config();
        config.setCodec(createCodec());
        SingleServerConfig singleServerConfig = config.useSingleServer()
                .setAddress("redis://" + host + ":" + port)
                .setDatabase(database)
                .setConnectionPoolSize(poolSize)
                .setConnectionMinimumIdleSize(minIdleSize)
                .setIdleConnectionTimeout(idleTimeout)
                .setConnectTimeout(connectTimeout)
                .setRetryAttempts(retryAttempts)
                .setRetryInterval(retryInterval)
                .setPingConnectionInterval(pingInterval)
                .setKeepAlive(keepAlive);
        if (StringUtils.hasText(password)) {
            singleServerConfig.setPassword(password);
        }
        return config;
    }

    public static Config createConfig(String host,
                                      int port,
                                      String username,
                                      String password,
                                      int database,
                                      boolean ssl,
                                      boolean cluster,
                                      int poolSize,
                                      int minIdleSize,
                                      int idleTimeout,
                                      int connectTimeout,
                                      int retryAttempts,
                                      int retryInterval,
                                      int pingInterval,
                                      boolean keepAlive) {
        if (!StringUtils.hasText(host)) {
            throw new IllegalArgumentException("redis host must not be blank");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("redis port must be in range 1..65535");
        }
        String scheme = ssl ? "rediss://" : "redis://";
        if (cluster) {
            Config config = new Config();
            config.setCodec(createCodec());
            ClusterServersConfig clusterConfig = config.useClusterServers()
                    .setMasterConnectionPoolSize(poolSize)
                    .setMasterConnectionMinimumIdleSize(minIdleSize)
                    .setSlaveConnectionPoolSize(poolSize)
                    .setSlaveConnectionMinimumIdleSize(minIdleSize)
                    .setIdleConnectionTimeout(idleTimeout)
                    .setConnectTimeout(connectTimeout)
                    .setRetryAttempts(retryAttempts)
                    .setRetryInterval(retryInterval)
                    .setPingConnectionInterval(pingInterval)
                    .setKeepAlive(keepAlive);
            for (String rawNode : host.split(",")) {
                String node = rawNode.trim();
                if (!StringUtils.hasText(node)) {
                    continue;
                }
                if (node.startsWith("redis://") || node.startsWith("rediss://")) {
                    clusterConfig.addNodeAddress(node);
                } else if (node.contains(":")) {
                    clusterConfig.addNodeAddress(scheme + node);
                } else {
                    clusterConfig.addNodeAddress(scheme + node + ":" + port);
                }
            }
            if (StringUtils.hasText(username)) {
                clusterConfig.setUsername(username);
            }
            if (StringUtils.hasText(password)) {
                clusterConfig.setPassword(password);
            }
            return config;
        }
        Config config = createSingleServerConfig(
                host, port, password, database,
                poolSize, minIdleSize, idleTimeout, connectTimeout,
                retryAttempts, retryInterval, pingInterval, keepAlive
        );
        String singleAddress = (host.startsWith("redis://") || host.startsWith("rediss://"))
                ? host
                : scheme + host + ":" + port;
        SingleServerConfig single = config.useSingleServer().setAddress(singleAddress);
        if (StringUtils.hasText(username)) {
            single.setUsername(username);
        }
        return config;
    }
}
