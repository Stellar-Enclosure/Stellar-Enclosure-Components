package top.egon.cola.component.accessguard.store.redisson;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccessGuardRedisKeyFactoryTest {

    @Test
    void buildsCanonicalListAndSyncTopicKeys() {
        AccessGuardRedisKeyFactory factory = new AccessGuardRedisKeyFactory("egon:access-guard", "payment-server");
        assertThat(factory.allowList("withdraw", "v1"))
                .isEqualTo("egon:access-guard:payment-server:withdraw:allow-list:v1");
        assertThat(factory.denyList("withdraw", "v1"))
                .isEqualTo("egon:access-guard:payment-server:withdraw:deny-list:v1");
        assertThat(factory.allowListCidr("withdraw", "v1"))
                .isEqualTo("egon:access-guard:payment-server:withdraw:allow-list-cidr:v1");
        assertThat(factory.denyListCidr("withdraw", "v1"))
                .isEqualTo("egon:access-guard:payment-server:withdraw:deny-list-cidr:v1");
        assertThat(factory.listInvalidationTopic())
                .isEqualTo("egon:access-guard:payment-server:list-sync");
    }

    @Test
    void rejectsBlankOrInvalidKeySegments() {
        assertThatThrownBy(() -> new AccessGuardRedisKeyFactory(" ", "app"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccessGuardRedisKeyFactory("prefix", "bad:app"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
