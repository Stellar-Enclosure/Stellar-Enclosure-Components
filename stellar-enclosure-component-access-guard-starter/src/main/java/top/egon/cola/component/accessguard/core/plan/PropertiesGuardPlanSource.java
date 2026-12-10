package top.egon.cola.component.accessguard.core.plan;

import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.execution.RejectionMode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public final class PropertiesGuardPlanSource implements GuardPlanSource {

    private final AccessGuardProperties properties;
    private final Map<String, GuardPlanSnapshot> cache = new ConcurrentHashMap<>();

    public PropertiesGuardPlanSource(AccessGuardProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public String name() {
        return "properties";
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public Optional<GuardPlanSnapshot> current(String ruleId) {
        if (ruleId == null || ruleId.isBlank()) {
            return Optional.empty();
        }
        String normalized = ruleId.trim();
        GuardPlanSnapshot cached = cache.get(normalized);
        if (cached != null) {
            return Optional.of(cached);
        }
        AccessGuardProperties.Rule rule = properties.getRules().get(normalized);
        if (rule == null) {
            return Optional.empty();
        }
        GuardPlanSnapshot compiled = compile(normalized, rule);
        GuardPlanSnapshot existing = cache.putIfAbsent(normalized, compiled);
        return Optional.of(existing != null ? existing : compiled);
    }

    @Override
    public AutoCloseable subscribe(Consumer<GuardPlanSnapshot> listener) {
        return () -> {
        };
    }

    private GuardPlanSnapshot compile(String ruleId, AccessGuardProperties.Rule rule) {
        GuardPlan plan = toPlan(ruleId, rule);
        String secret = properties.getKey().getHmacSecret();
        String stateVersion = stateFingerprint(plan, secret);
        String configFingerprint = configFingerprint(plan, secret);
        GuardPlan versionedPlan = new GuardPlan(
                plan.id(), plan.enabled(), plan.key(), plan.admission(), plan.execution(),
                plan.failurePolicies(), plan.observability(), stateVersion);
        return new GuardPlanSnapshot(
                ruleId, 0L, Instant.now(), name(), versionedPlan, configFingerprint);
    }

    private GuardPlan toPlan(String ruleId, AccessGuardProperties.Rule rule) {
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
        AccessGuardProperties.Observability observability = rule.getObservability();
        return new GuardPlan(
                ruleId,
                rule.isEnabled(),
                key,
                admission,
                execution,
                new FailurePolicies(policies),
                new ObservabilityConfig(
                        observability.isFinalEvents(),
                        observability.isStageEvents(),
                        observability.isMetrics(),
                        observability.isLogging(),
                        observability.isEndpoint()),
                "pending");
    }

    /**
     * State version only includes state-affecting fields (identity key, penalty, rate-limit, secret)
     * so toggling logging/metrics/rejection/timeout never invalidates active distributed buckets or bans.
     */
    public static String stateFingerprint(GuardPlan plan, String secret) {
        String stateDescriptor = plan.id()
                + "|key=" + plan.key().contributors()
                + "|headers=" + plan.key().headers()
                + "|maxPart=" + plan.key().maxPartLength()
                + "|penalty=" + plan.admission().penaltyBox()
                + "|rateLimit=" + plan.admission().rateLimit();
        return sha256(stateDescriptor, secret);
    }

    public static String configFingerprint(GuardPlan plan, String secret) {
        return sha256(plan.toString(), secret);
    }

    private static String sha256(String payload, String secret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(payload.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            if (secret != null) {
                digest.update(secret.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
