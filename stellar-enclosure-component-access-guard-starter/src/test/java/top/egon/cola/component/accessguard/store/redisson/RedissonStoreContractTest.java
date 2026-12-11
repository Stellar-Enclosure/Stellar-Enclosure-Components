package top.egon.cola.component.accessguard.store.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedissonStoreContractTest {

    private static final String KEY_HASH =
            "1111111111111111111111111111111111111111111111111111111111111111";

    @Test
    void mirrorServesSubsequentLookupsFromLocalMemoryWithZeroRedisCalls() {
        RedissonClient client = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        RTopic topic = mock(RTopic.class);
        when(client.getScript(any(org.redisson.client.codec.Codec.class))).thenReturn(script);
        when(client.getTopic(anyString(), any(org.redisson.client.codec.Codec.class))).thenReturn(topic);
        when(script.evalSha(any(), anyString(), any(), anyList(), any(Object[].class)))
                .thenReturn(List.of(KEY_HASH, String.valueOf(System.currentTimeMillis() + 60_000L)));

        AccessGuardRedisKeyFactory keyFactory = new AccessGuardRedisKeyFactory("egon:access-guard", "app");
        try (RedissonDenyListStore store = new RedissonDenyListStore(
                client, keyFactory, true, 10_000, Duration.ofSeconds(60), Duration.ofSeconds(15), 1_000)) {

            // First call loads active ZSET entries into local memory mirror
            assertThat(store.contains("withdraw", "v1", KEY_HASH)).isTrue();
            // Next 100 calls hit local memory mirror with zero Redis RTT
            for (int i = 0; i < 100; i++) {
                assertThat(store.contains("withdraw", "v1", KEY_HASH)).isTrue();
            }
            verify(script, times(1)).evalSha(any(), anyString(), any(), anyList(), any(Object[].class));
        }
    }
}
