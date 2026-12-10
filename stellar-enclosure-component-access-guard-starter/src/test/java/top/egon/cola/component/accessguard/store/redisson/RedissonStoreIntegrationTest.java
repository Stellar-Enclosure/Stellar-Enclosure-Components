package top.egon.cola.component.accessguard.store.redisson;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.store.CombinedPenaltyRateLimitBackend;
import top.egon.cola.component.accessguard.store.DenyListStore;
import top.egon.cola.component.accessguard.store.PenaltyKey;
import top.egon.cola.component.accessguard.store.RateLimitDecision;
import top.egon.cola.component.accessguard.store.RateLimitRequest;
import top.egon.cola.component.accessguard.store.local.LocalRateLimitBackend;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfSystemProperty(named = "egon.access.guard.redis.it", matches = "true")
class RedissonStoreIntegrationTest {

    private static final String HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HASH_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static String redisAddress;
    private static String redisPassword;
    private static boolean managedContainer;
    private static RedissonClient firstClient;
    private static RedissonClient secondClient;
    private static AccessGuardRedisKeyFactory keyFactory;

    @BeforeAll
    static void startRedis() {
        String externalUrl = System.getProperty("egon.access.guard.redis.url", "").trim();
        redisPassword = System.getProperty("egon.access.guard.redis.password", "").trim();
        if (!externalUrl.isEmpty()) {
            redisAddress = externalUrl;
            managedContainer = false;
        } else {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is unavailable");
            REDIS.start();
            redisAddress = "redis://" + REDIS.getHost() + ':' + REDIS.getMappedPort(6379);
            managedContainer = true;
        }
        firstClient = client();
        secondClient = client();
        keyFactory = new AccessGuardRedisKeyFactory("egon:access-guard:it", "test");
    }

    @AfterEach
    void flushRedis() {
        firstClient.getKeys().flushdb();
    }

    @AfterAll
    static void stopRedis() {
        if (firstClient != null) {
            firstClient.shutdown();
        }
        if (secondClient != null) {
            secondClient.shutdown();
        }
        if (managedContainer && REDIS.isRunning()) {
            REDIS.stop();
        }
    }

    @Test
    void twoClientsShareOneAtomicTokenBucket() {
        RedissonRateLimitBackend first = backend(firstClient);
        RedissonRateLimitBackend second = backend(secondClient);

        assertThat(first.acquire(request("shared", 1)).allowed()).isTrue();
        RateLimitDecision rejected = second.acquire(request("shared", 1));

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfter()).isPositive();
    }

    @Test
    void smoothRefillSupportsCapacitySmallerThanRefillTokens() throws Exception {
        RedissonRateLimitBackend first = backend(firstClient);
        // capacity=2, refillTokens=20 per 1s => 1 token every 50ms
        RateLimitRequest req = new RateLimitRequest(
                "smooth", "v1", HASH, AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET,
                2, 20, Duration.ofSeconds(1), 1);

        assertThat(first.acquire(req).allowed()).isTrue();
        assertThat(first.acquire(req).allowed()).isTrue();
        assertThat(first.acquire(req).allowed()).isFalse();

        Thread.sleep(120);
        assertThat(first.acquire(req).allowed()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(AdmissionConfig.RateLimitAlgorithm.class)
    void twoClientsShareOneAtomicQuotaForEveryAlgorithm(
            AdmissionConfig.RateLimitAlgorithm algorithm) {
        RedissonRateLimitBackend first = backend(firstClient);
        RedissonRateLimitBackend second = backend(secondClient);

        assertThat(first.acquire(request("shared-" + algorithm, algorithm, 1)).allowed()).isTrue();
        RateLimitDecision rejected = second.acquire(request("shared-" + algorithm, algorithm, 1));

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfter()).isPositive();
    }

    @Test
    void algorithmSwitchUsesIndependentSuffixedStateWithoutWrongType() {
        RedissonRateLimitBackend first = backend(firstClient);

        for (AdmissionConfig.RateLimitAlgorithm algorithm : AdmissionConfig.RateLimitAlgorithm.values()) {
            assertThat(first.acquire(request("switch", algorithm, 1)).allowed()).isTrue();
        }
    }

    @Test
    void evalShaRecoversAutomaticallyAfterScriptFlush() {
        RedissonRateLimitBackend first = backend(firstClient);
        assertThat(first.acquire(request("sha-1", 1)).allowed()).isTrue();

        firstClient.getScript().scriptFlush();

        assertThat(first.acquire(request("sha-2", 1)).allowed()).isTrue();
    }

    @Test
    void combinedPenaltyAndRateLimitExecutesAtomicallyInOneRoundTrip() throws Exception {
        RedissonCombinedPenaltyRateLimitBackend combined =
                new RedissonCombinedPenaltyRateLimitBackend(firstClient, keyFactory, Duration.ofMinutes(1));
        GuardContext ctx = GuardContext.forPolicy("draw", 1L, "sv1", HASH);
        AdmissionConfig.PenaltyBoxConfig penalty = new AdmissionConfig.PenaltyBoxConfig(
                true, 2, Duration.ofSeconds(5), Duration.ofSeconds(2));
        AdmissionConfig.RateLimitConfig rate = new AdmissionConfig.RateLimitConfig(
                true, AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET, 1, 1, Duration.ofSeconds(10), 1);

        // 1st call: allowed
        CombinedPenaltyRateLimitBackend.CombinedDecision d1 = combined.evaluate(ctx, penalty, rate);
        assertThat(d1.allowed()).isTrue();
        assertThat(d1.remainingTokens()).isZero();

        // 2nd call: rate limited (violation 1/2)
        CombinedPenaltyRateLimitBackend.CombinedDecision d2 = combined.evaluate(ctx, penalty, rate);
        assertThat(d2.allowed()).isFalse();
        assertThat(d2.decision()).isEqualTo(GuardDecision.RATE_LIMITED);

        // 3rd call: rate limited (violation 2/2 -> activates penalty)
        CombinedPenaltyRateLimitBackend.CombinedDecision d3 = combined.evaluate(ctx, penalty, rate);
        assertThat(d3.allowed()).isFalse();
        assertThat(d3.decision()).isEqualTo(GuardDecision.RATE_LIMITED);

        // 4th call (async): blocked by active penalty with positive retryAfter
        CombinedPenaltyRateLimitBackend.CombinedDecision d4 = combined.evaluateAsync(ctx, penalty, rate)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertThat(d4.allowed()).isFalse();
        assertThat(d4.decision()).isEqualTo(GuardDecision.PENALTY_ACTIVE);
        assertThat(d4.retryAfter()).isPositive();
    }

    @Test
    void denyListZSetSupportsTtlAtomicReplaceCidrAndCrossNodeL1Invalidation() throws Exception {
        try (RedissonDenyListStore first = new RedissonDenyListStore(
                firstClient, keyFactory, true, Duration.ofSeconds(30), 1000);
             RedissonDenyListStore second = new RedissonDenyListStore(
                     secondClient, keyFactory, true, Duration.ofSeconds(30), 1000)) {

            // Populate L1 negative cache on second client
            assertThat(second.contains("login", "v1", HASH)).isFalse();

            // Write on first client -> RTopic invalidates second client's L1 cache
            first.add("login", "v1", HASH, Duration.ofSeconds(10));
            awaitTrue(() -> second.contains("login", "v1", HASH));

            // Atomic replace swaps HASH -> HASH_B
            first.replace("login", "v1", Set.of(HASH_B), Duration.ofSeconds(10));
            awaitTrue(() -> !second.contains("login", "v1", HASH) && second.contains("login", "v1", HASH_B));

            // CIDR matching across clients
            first.addCidr(DenyListStore.GLOBAL_RULE_ID, "v1", "203.0.113.0/24", Duration.ofSeconds(10));
            awaitTrue(() -> second.containsEffective("login", "v1", HASH, "203.0.113.55"));
            assertThat(second.containsEffective("login", "v1", HASH, "198.51.100.1")).isFalse();

            // TTL expiry
            first.add("short", "v1", HASH, Duration.ofMillis(150));
            assertThat(first.contains("short", "v1", HASH)).isTrue();
            Thread.sleep(220);
            assertThat(first.contains("short", "v1", HASH)).isFalse();
        }
    }

    @Test
    void dynamicPlanSourcePublishesAndPushesLiveUpdatesAcrossClients() throws Exception {
        AccessGuardProperties properties = new AccessGuardProperties();
        properties.getKey().setHmacSecret("it-secret");
        ObjectMapper mapper = new ObjectMapper();
        RedissonGuardPlanSource publisher = new RedissonGuardPlanSource(firstClient, keyFactory, properties, mapper);
        RedissonGuardPlanSource subscriber = new RedissonGuardPlanSource(secondClient, keyFactory, properties, mapper);

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<GuardPlanSnapshot> received = new AtomicReference<>();
        try (AutoCloseable ignored = subscriber.subscribe(snapshot -> {
            received.set(snapshot);
            latch.countDown();
        })) {
            AccessGuardProperties.Rule rule = new AccessGuardProperties.Rule();
            rule.getRateLimit().setEnabled(true);
            rule.getRateLimit().setCapacity(42);
            publisher.publish("dynamic-draw", 2L, rule);

            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(received.get()).isNotNull();
            assertThat(received.get().version()).isEqualTo(2L);
            assertThat(received.get().plan().admission().rateLimit().capacity()).isEqualTo(42L);
        }
    }

    @Test
    void penaltyThresholdAndTtlAreSharedAcrossClients() throws Exception {
        RedissonPenaltyStore first = new RedissonPenaltyStore(firstClient, keyFactory);
        RedissonPenaltyStore second = new RedissonPenaltyStore(secondClient, keyFactory);
        PenaltyKey key = new PenaltyKey("draw", "penalty", HASH);

        assertThat(first.recordViolation(key, 2, Duration.ofSeconds(2), Duration.ofMillis(200)).active())
                .isFalse();
        assertThat(second.recordViolation(key, 2, Duration.ofSeconds(2), Duration.ofMillis(200)).active())
                .isTrue();
        Thread.sleep(250);

        assertThat(first.current(key)).isEmpty();
    }

    @Test
    void outageUsesLocalFallbackAndTheNextHealthyCallRetriesRedis() throws Exception {
        Assumptions.assumeTrue(managedContainer, "Outage pause test requires managed Docker container");
        RedissonRateLimitBackend primary = backend(firstClient);
        LocalRateLimitBackend fallback =
                new LocalRateLimitBackend(System::nanoTime, 10, Duration.ofMinutes(1));
        DockerClientFactory.instance().client().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThatThrownBy(() -> primary.acquire(request("outage", 1)))
                    .isInstanceOf(StoreOperationException.class);
            assertThat(fallback.acquire(request("outage", 1)).allowed()).isTrue();
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        RateLimitDecision recovered = retryUntilRedisRecovers(primary);
        assertThat(recovered.allowed()).isTrue();
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static RateLimitDecision retryUntilRedisRecovers(RedissonRateLimitBackend backend) throws Exception {
        StoreOperationException lastFailure = null;
        for (int attempt = 0; attempt < 50; attempt++) {
            try {
                return backend.acquire(request("recovered", 1));
            } catch (StoreOperationException exception) {
                lastFailure = exception;
                Thread.sleep(100);
            }
        }
        throw lastFailure;
    }

    private static RedissonRateLimitBackend backend(RedissonClient client) {
        return new RedissonRateLimitBackend(client, keyFactory, Duration.ofMinutes(1));
    }

    private static RateLimitRequest request(String version, long requested) {
        return new RateLimitRequest(
                "draw", version, HASH, 1, 1, Duration.ofSeconds(1), requested);
    }

    private static RateLimitRequest request(
            String version,
            AdmissionConfig.RateLimitAlgorithm algorithm,
            long requested) {
        return new RateLimitRequest(
                "draw", version, HASH, algorithm, 1, 1,
                Duration.ofSeconds(1), requested);
    }

    private static RedissonClient client() {
        Config config = new Config();
        SingleServerConfig single = config.useSingleServer()
                .setAddress(redisAddress)
                .setConnectTimeout(500)
                .setTimeout(500)
                .setRetryAttempts(0);
        if (redisPassword != null && !redisPassword.isEmpty()) {
            single.setPassword(redisPassword);
        }
        return Redisson.create(config);
    }
}
