package top.egon.cola.component.accessguard.store.redisson;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RMap;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSource;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.core.plan.PropertiesGuardPlanSource;
import top.egon.cola.component.accessguard.execution.RejectionMode;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Optional Redis-backed dynamic {@link GuardPlanSource} (priority 100, overriding static properties).
 * Reads rule definitions from a Redis Hash and listens for live updates over Redisson {@code RTopic}.
 */
@Slf4j
public final class RedissonGuardPlanSource implements GuardPlanSource {

    private final RedissonClient client;
    private final AccessGuardRedisKeyFactory keyFactory;
    private final AccessGuardProperties properties;
    private final ObjectMapper objectMapper;

    public RedissonGuardPlanSource(
            RedissonClient client,
            AccessGuardRedisKeyFactory keyFactory,
            AccessGuardProperties properties,
            ObjectMapper objectMapper
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.keyFactory = Objects.requireNonNull(keyFactory, "keyFactory");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy()
                .findAndRegisterModules();
    }

    @Override
    public String name() {
        return "redisson-dynamic";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public Optional<GuardPlanSnapshot> current(String ruleId) {
        if (ruleId == null || ruleId.isBlank()) {
            return Optional.empty();
        }
        try {
            RMap<String, String> map = client.getMap(keyFactory.dynamicPlansHash(), StringCodec.INSTANCE);
            String payload = map.get(ruleId.trim());
            if (payload == null || payload.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(decode(ruleId.trim(), payload));
        } catch (RuntimeException exception) {
            log.warn("Failed to load dynamic GuardPlan from Redis for rule={}: {}", ruleId, exception.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public AutoCloseable subscribe(Consumer<GuardPlanSnapshot> listener) {
        Objects.requireNonNull(listener, "listener");
        RTopic topic = client.getTopic(keyFactory.dynamicPlansTopic(), StringCodec.INSTANCE);
        int listenerId = topic.addListener(String.class, (channel, ruleId) -> {
            if (ruleId == null || ruleId.isBlank()) {
                return;
            }
            current(ruleId).ifPresent(snapshot -> {
                try {
                    listener.accept(snapshot);
                } catch (RuntimeException exception) {
                    log.warn("Rejected dynamic GuardPlan update for rule={}: {}", ruleId, exception.getMessage());
                }
            });
        });
        return () -> topic.removeListener(listenerId);
    }

    /**
     * Publishes a versioned rule definition into Redis and broadcasts the update to all subscribed nodes.
     */
    public void publish(String ruleId, long version, AccessGuardProperties.Rule rule) {
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(rule, "rule");
        try {
            String json = objectMapper.writeValueAsString(new DynamicRuleEnvelope(version, rule));
            client.getMap(keyFactory.dynamicPlansHash(), StringCodec.INSTANCE).put(ruleId.trim(), json);
            client.getTopic(keyFactory.dynamicPlansTopic(), StringCodec.INSTANCE).publish(ruleId.trim());
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to publish dynamic GuardPlan for rule " + ruleId, exception);
        }
    }

    private GuardPlanSnapshot decode(String ruleId, String payload) {
        try {
            DynamicRuleEnvelope envelope = objectMapper.readValue(payload, DynamicRuleEnvelope.class);
            AccessGuardProperties.Rule rule = Objects.requireNonNull(envelope.rule(), "rule");
            List<String> contributors = rule.getKey().getContributors().isEmpty()
                    ? properties.getKey().getContributors()
                    : rule.getKey().getContributors();
            KeyConfig key = new KeyConfig(
                    contributors,
                    properties.getKey().getTrustedProxies(),
                    properties.getKey().getHmacSecret(),
                    properties.getKey().getHeaders(),
                    properties.getKey().getMaxPartLength());
            AdmissionConfig admission = new AdmissionConfig(
                    new AdmissionConfig.DenyListConfig(
                            rule.getDenyList().isEnabled(), rule.getDenyList().getDataVersion()),
                    new AdmissionConfig.AllowListConfig(
                            rule.getAllowList().isEnabled(),
                            rule.getAllowList().getMode(),
                            rule.getAllowList().getDataVersion()),
                    new AdmissionConfig.PenaltyBoxConfig(
                            rule.getPenaltyBox().isEnabled(),
                            rule.getPenaltyBox().getThreshold(),
                            rule.getPenaltyBox().getViolationTtl(),
                            rule.getPenaltyBox().getPenaltyTtl()),
                    new AdmissionConfig.RateLimitConfig(
                            rule.getRateLimit().isEnabled(),
                            rule.getRateLimit().getAlgorithm(),
                            rule.getRateLimit().getCapacity(),
                            rule.getRateLimit().getRefillTokens(),
                            rule.getRateLimit().getRefillPeriod(),
                            rule.getRateLimit().getRequestedTokens()));
            RejectionMode rejectionMode = rule.getRejection().getMode() == null
                    ? properties.getDefaults().getRejection()
                    : rule.getRejection().getMode();
            ExecutionConfig execution = new ExecutionConfig(
                    new ExecutionConfig.TimeLimitConfig(
                            rule.getTimeLimit().isEnabled(),
                            rule.getTimeLimit().getMode(),
                            rule.getTimeLimit().getExecutor(),
                            rule.getTimeLimit().getTimeout(),
                            rule.getTimeLimit().isCancelRunningTask()),
                    new ExecutionConfig.RejectionConfig(
                            rejectionMode,
                            rule.getRejection().getFallbackMethod(),
                            rule.getRejection().getReturnJson(),
                            rule.getRejection().isHandleBusinessException()));
            AccessGuardProperties.Failures failure = rule.getFailurePolicies();
            EnumMap<FailurePoint, FailurePolicy> policies = new EnumMap<>(FailurePoint.class);
            policies.put(FailurePoint.KEY_RESOLUTION, failure.getKeyResolution());
            policies.put(FailurePoint.DENY_LIST_STORE, failure.getDenyListStore());
            policies.put(FailurePoint.ALLOW_LIST_STORE, failure.getAllowListStore());
            policies.put(FailurePoint.PENALTY_STORE, failure.getPenaltyStore());
            policies.put(FailurePoint.RATE_LIMIT_BACKEND, failure.getRateLimitBackend());
            AccessGuardProperties.Observability obs = rule.getObservability();
            GuardPlan basePlan = new GuardPlan(
                    ruleId, rule.isEnabled(), key, admission, execution,
                    new FailurePolicies(policies),
                    new ObservabilityConfig(
                            obs.isFinalEvents(), obs.isStageEvents(), obs.isMetrics(), obs.isLogging(), obs.isEndpoint()),
                    "pending");
            String secret = properties.getKey().getHmacSecret();
            String stateVersion = PropertiesGuardPlanSource.stateFingerprint(basePlan, secret);
            String configFingerprint = PropertiesGuardPlanSource.configFingerprint(basePlan, secret);
            GuardPlan plan = new GuardPlan(
                    basePlan.id(), basePlan.enabled(), basePlan.key(), basePlan.admission(), basePlan.execution(),
                    basePlan.failurePolicies(), basePlan.observability(), stateVersion);
            return new GuardPlanSnapshot(ruleId, envelope.version(), Instant.now(), name(), plan, configFingerprint);
        } catch (Exception exception) {
            throw new IllegalArgumentException("Invalid dynamic GuardPlan payload for rule " + ruleId, exception);
        }
    }

    public record DynamicRuleEnvelope(long version, AccessGuardProperties.Rule rule) {
    }
}
