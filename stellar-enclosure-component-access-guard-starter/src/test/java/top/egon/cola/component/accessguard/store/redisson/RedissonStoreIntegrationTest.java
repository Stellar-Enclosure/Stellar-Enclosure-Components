package top.egon.cola.component.accessguard.store.redisson;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "egon.access.guard.redis.it", matches = "true")
class RedissonStoreIntegrationTest {

    private static final String HASH_A =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HASH_B =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private static RedissonClient client;

    @BeforeAll
    static void startClient() {
        String url = System.getProperty("egon.access.guard.redis.url", "redis://127.0.0.1:6379");
        Config config = new Config();
        config.useSingleServer().setAddress(url);
        client = Redisson.create(config);
    }

    @AfterAll
    static void stopClient() {
        if (client != null) {
            client.shutdown();
        }
    }

    @Test
    void denyListMirrorSynchronizesAcrossTwoInstancesViaRTopicAndExpiresByTtl() throws Exception {
        AccessGuardRedisKeyFactory keys = new AccessGuardRedisKeyFactory("egon:it:v2", "payment");
        try (RedissonDenyListStore writer = new RedissonDenyListStore(
                client, keys, true, 10_000, Duration.ofSeconds(60), Duration.ofSeconds(10), 1_000);
             RedissonDenyListStore reader = new RedissonDenyListStore(
                     client, keys, true, 10_000, Duration.ofSeconds(60), Duration.ofSeconds(10), 1_000)) {

            writer.replace("withdraw", "v1", Set.of(), null);
            assertThat(reader.contains("withdraw", "v1", HASH_A)).isFalse();

            // Writer adds HASH_A with short TTL -> reader mirror receives RTopic ADD in milliseconds
            writer.add("withdraw", "v1", HASH_A, Duration.ofMillis(400));
            awaitCondition(() -> reader.contains("withdraw", "v1", HASH_A), 2_000);
            assertThat(reader.contains("withdraw", "v1", HASH_A)).isTrue();

            // Wait for TTL expiry in both Redis and local mirror
            Thread.sleep(500);
            assertThat(reader.contains("withdraw", "v1", HASH_A)).isFalse();

            // Writer adds permanent HASH_B then removes it -> reader mirror updates via RTopic REM
            writer.add("withdraw", "v1", HASH_B, null);
            awaitCondition(() -> reader.contains("withdraw", "v1", HASH_B), 2_000);
            writer.remove("withdraw", "v1", HASH_B);
            awaitCondition(() -> !reader.contains("withdraw", "v1", HASH_B), 2_000);
            assertThat(reader.contains("withdraw", "v1", HASH_B)).isFalse();
        }
    }

    @Test
    void allowListCidrRadixTrieMatchesIpv4AndIpv6() {
        AccessGuardRedisKeyFactory keys = new AccessGuardRedisKeyFactory("egon:it:v2", "partner");
        try (RedissonAllowListStore store = new RedissonAllowListStore(
                client, keys, true, 10_000, Duration.ofSeconds(60), Duration.ofSeconds(10), 1_000)) {

            store.addCidr("callback", "v1", "203.0.113.0/24", Duration.ofMinutes(5));
            store.addCidr("callback", "v1", "2001:db8:abcd::/48", Duration.ofMinutes(5));

            assertThat(store.matchesCidr("callback", "v1", "203.0.113.42")).isTrue();
            assertThat(store.matchesCidr("callback", "v1", "198.51.100.1")).isFalse();
            assertThat(store.matchesCidr("callback", "v1", "2001:db8:abcd:0001::5")).isTrue();

            store.removeCidr("callback", "v1", "203.0.113.0/24");
            assertThat(store.matchesCidr("callback", "v1", "203.0.113.42")).isFalse();
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
    }
}
