package top.egon.cola.component.accessguard;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.adapter.aop.GuardBinding;
import top.egon.cola.component.accessguard.adapter.aop.SpringAopGuardInvocation;
import top.egon.cola.component.accessguard.adapter.programmatic.DefaultAccessListManager;
import top.egon.cola.component.accessguard.api.AccessListManager;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEntryType;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.GuardInvocationKind;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.DefaultGuardPlanResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.GuardPlanValidator;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.PropertiesGuardPlanSource;
import top.egon.cola.component.accessguard.key.CompositeGuardKeyResolver;
import top.egon.cola.component.accessguard.key.GuardKeyResolution;
import top.egon.cola.component.accessguard.key.HmacSha256KeyHasher;
import top.egon.cola.component.accessguard.key.TrustedProxyMatcher;
import top.egon.cola.component.accessguard.key.contributor.AttributeKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.BindingKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.ClientIpKeyContributor;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.policy.penalty.PenaltyBoxPolicy;
import top.egon.cola.component.accessguard.store.CidrRadixTrie;
import top.egon.cola.component.accessguard.store.PenaltyKey;
import top.egon.cola.component.accessguard.store.RateLimitDecision;
import top.egon.cola.component.accessguard.store.RateLimitRequest;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;
import top.egon.cola.component.accessguard.store.local.LocalPenaltyStore;
import top.egon.cola.component.accessguard.store.local.LocalRateLimitBackend;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardOptimizationAndSecurityTest {

    private static final String SECRET = "unit-test-hmac-secret-value";

    @Test
    void clientIpStripsTrustedProxiesRightToLeftPreventingXffSpoofing() {
        TrustedProxyMatcher matcher = new TrustedProxyMatcher(List.of("10.0.0.0/8", "192.168.0.0/16"));
        ClientIpKeyContributor contributor = new ClientIpKeyContributor(matcher);
        FakeHttpRequest request = new FakeHttpRequest(
                "10.1.2.3",
                Map.of("X-Forwarded-For", "1.1.1.1, 198.51.100.77, 192.168.1.10"));
        GuardInvocation invocation = invocation(Map.of(ClientIpKeyContributor.HTTP_REQUEST_ATTRIBUTE, request));

        var parts = contributor.contribute(invocation, new KeyConfig(List.of("CLIENT_IP"), List.of(), SECRET));

        assertThat(parts).hasSize(1);
        assertThat(parts.getFirst().value()).isEqualTo("198.51.100.77");
        // Hex-looking hostnames must never trigger DNS lookups and simply return false
        assertThat(matcher.matches("dead.beef")).isFalse();
    }

    @Test
    void attributeKeyContributorDoesNotDuplicateMultiAttributeKeys() {
        CompositeGuardKeyResolver resolver = new CompositeGuardKeyResolver(
                List.of(new AttributeKeyContributor(), new BindingKeyContributor()),
                new HmacSha256KeyHasher());
        GuardInvocation invocation = invocation(Map.of(
                "tenantId", "t1",
                "userId", "u42",
                SpringAopGuardInvocation.BINDING_KEY_ATTRIBUTE, "draw-op"));
        KeyConfig config = new KeyConfig(
                List.of("ATTRIBUTE:tenantId", "ATTRIBUTE:userId", "BINDING_KEY"), List.of(), SECRET);

        GuardKeyResolution resolution = resolver.resolve(invocation, config);

        assertThat(resolution.parts()).hasSize(3);
        assertThat(resolution.parts()).extracting(part -> part.name() + "=" + part.value())
                .containsExactly("tenantId=t1", "bindingKey=draw-op", "userId=u42");
    }

    @Test
    void stateVersionIgnoresObservabilityAndRejectionChanges() {
        AccessGuardProperties properties = new AccessGuardProperties();
        properties.getKey().setHmacSecret(SECRET);
        AccessGuardProperties.Rule rule = new AccessGuardProperties.Rule();
        rule.getRateLimit().setEnabled(true);
        properties.getRules().put("draw", rule);

        String v1 = new PropertiesGuardPlanSource(properties).current("draw").orElseThrow().plan().stateVersion();

        rule.getObservability().setLogging(false);
        rule.getObservability().setStageEvents(true);
        rule.getRejection().setHandleBusinessException(true);

        String v2 = new PropertiesGuardPlanSource(properties).current("draw").orElseThrow().plan().stateVersion();
        assertThat(v2).isEqualTo(v1);
    }

    @Test
    void concurrentColdStartPlanResolutionDoesNotThrowMonotonicConflict() throws Exception {
        AccessGuardProperties properties = new AccessGuardProperties();
        properties.getKey().setHmacSecret(SECRET);
        AccessGuardProperties.Rule rule = new AccessGuardProperties.Rule();
        rule.getRateLimit().setEnabled(true);
        properties.getRules().put("draw", rule);

        ValidationUtils validationUtils = new ValidationUtils(
                Validation.buildDefaultValidatorFactory().getValidator());
        try (DefaultGuardPlanResolver resolver = new DefaultGuardPlanResolver(
                List.of(new PropertiesGuardPlanSource(properties)),
                new GuardPlanValidator(validationUtils));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<GuardPlanSnapshot>> futures = IntStream.range(0, 16)
                    .mapToObj(ignored -> executor.submit(() -> resolver.resolve("draw")))
                    .toList();
            for (Future<GuardPlanSnapshot> future : futures) {
                assertThat(future.get().ruleId()).isEqualTo("draw");
            }
        }
    }

    @Test
    void slidingWindowCounterProvidesO1WeightedRateLimiting() {
        AtomicLong nanos = new AtomicLong(0L);
        LocalRateLimitBackend backend = new LocalRateLimitBackend(nanos::get, 100, Duration.ofMinutes(10));
        String hash = "d".repeat(64);
        RateLimitRequest request = new RateLimitRequest(
                "hot", "v1", hash, AdmissionConfig.RateLimitAlgorithm.SLIDING_WINDOW_COUNTER,
                4, 4, Duration.ofSeconds(1), 1);

        for (int i = 0; i < 4; i++) {
            assertThat(backend.acquire(request).allowed()).isTrue();
        }
        RateLimitDecision rejected = backend.acquire(request);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfter()).isPositive();

        // Advance 1.5s into next window -> previous window weight is 0.5 (4 * 0.5 = 2.0), so 2 requests fit
        nanos.addAndGet(Duration.ofMillis(1500).toNanos());
        assertThat(backend.acquire(request).allowed()).isTrue();
        assertThat(backend.acquire(request).allowed()).isTrue();
        assertThat(backend.acquire(request).allowed()).isFalse();
    }

    @Test
    void accessListManagerSupportsBusinessKeysGlobalScopeAndIpv4Ipv6CidrTrie() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        LocalDenyListStore denyStore = new LocalDenyListStore(clock, 1000);
        LocalAllowListStore allowStore = new LocalAllowListStore(clock, 1000);
        AccessGuardProperties properties = new AccessGuardProperties();
        properties.getKey().setHmacSecret(SECRET);

        HmacSha256KeyHasher hasher = new HmacSha256KeyHasher();
        AccessListManager manager = new DefaultAccessListManager(denyStore, allowStore, hasher, properties);

        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("tenant", "t1");
        identity.put("user", "u99");
        manager.addDeny(AccessListManager.GLOBAL_SCOPE, "v1", identity, Duration.ofMinutes(5));
        manager.addDenyCidr("login", "v1", "203.0.113.0/24", Duration.ofMinutes(5));
        manager.addDenyCidr(AccessListManager.GLOBAL_SCOPE, "v1", "2001:db8::/32", Duration.ofMinutes(5));

        // Exact hash matches global deny list
        String hash = manager.hashMap(identity);
        DenyListPolicy policy = new DenyListPolicy(denyStore);
        AdmissionConfig admission = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(true, "v1"),
                new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1"),
                new AdmissionConfig.PenaltyBoxConfig(false, 5, Duration.ofMinutes(1), Duration.ofMinutes(10)),
                new AdmissionConfig.RateLimitConfig(false, AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET,
                        10, 10, Duration.ofSeconds(1), 1));

        assertThat(policy.evaluate(GuardContext.forPolicy("draw", 1L, "sv1", hash), admission).decision())
                .isEqualTo(GuardDecision.DENY_LIST_HIT);
        // IPv4 rule CIDR hit
        assertThat(policy.evaluate(
                GuardContext.forPolicy("login", 1L, "sv1", "0".repeat(64), "203.0.113.42"), admission).decision())
                .isEqualTo(GuardDecision.DENY_LIST_HIT);
        // IPv6 global CIDR hit
        assertThat(policy.evaluate(
                GuardContext.forPolicy("other", 1L, "sv1", "0".repeat(64), "2001:db8:abcd::1"), admission).decision())
                .isEqualTo(GuardDecision.DENY_LIST_HIT);
        // Unmatched IP passes
        assertThat(policy.evaluate(
                GuardContext.forPolicy("login", 1L, "sv1", "0".repeat(64), "198.51.100.1"), admission).allowed())
                .isTrue();

        // Direct trie sanity
        CidrRadixTrie trie = CidrRadixTrie.fromEntries(Map.of("10.0.0.0/8", now.plusSeconds(60)), now);
        assertThat(trie.matches("10.255.0.1", now)).isTrue();
        assertThat(trie.matches("11.0.0.1", now)).isFalse();
    }

    @Test
    void penaltyBoxPolicyComputesRealRetryAfterDuration() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        LocalPenaltyStore store = new LocalPenaltyStore(clock, 100);
        String hash = "e".repeat(64);
        store.recordViolation(new PenaltyKey("draw", "sv1", hash), 1, Duration.ofMinutes(1), Duration.ofMinutes(5));

        PenaltyBoxPolicy policy = new PenaltyBoxPolicy(store, clock);
        AdmissionConfig admission = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(false),
                new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE),
                new AdmissionConfig.PenaltyBoxConfig(true, 1, Duration.ofMinutes(1), Duration.ofMinutes(5)),
                new AdmissionConfig.RateLimitConfig(false, AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET,
                        10, 10, Duration.ofSeconds(1), 1));

        var result = policy.evaluate(GuardContext.forPolicy("draw", 1L, "sv1", hash), admission);
        assertThat(result.allowed()).isFalse();
        assertThat(result.decision()).isEqualTo(GuardDecision.PENALTY_ACTIVE);
        assertThat(result.retryAfter()).isEqualTo(Duration.ofMinutes(5));
    }

    private static GuardInvocation invocation(Map<String, Object> attributes) {
        return new GuardInvocation(
                "draw",
                null,
                String.class,
                null,
                new Object[0],
                attributes,
                GuardEntryType.PROGRAMMATIC,
                GuardInvocationKind.OPERATION,
                () -> "ok");
    }

    public static final class FakeHttpRequest {
        private final String remoteAddr;
        private final Map<String, String> headers;

        FakeHttpRequest(String remoteAddr, Map<String, String> headers) {
            this.remoteAddr = remoteAddr;
            this.headers = headers;
        }

        public String getRemoteAddr() {
            return remoteAddr;
        }

        public String getHeader(String name) {
            return headers.get(name);
        }
    }
}
