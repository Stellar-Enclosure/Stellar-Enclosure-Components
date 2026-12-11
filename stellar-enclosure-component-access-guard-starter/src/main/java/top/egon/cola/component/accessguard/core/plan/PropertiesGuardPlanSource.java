package top.egon.cola.component.accessguard.core.plan;

import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Property-backed {@link GuardPlanSource} with atomic hot-refresh support (for Tianshu dynamic switches).
 */
public final class PropertiesGuardPlanSource implements GuardPlanSource {

    private final AtomicReference<AccessGuardProperties> propertiesRef;
    private final AtomicLong versionCounter = new AtomicLong(0L);
    private final Map<String, GuardPlanSnapshot> cache = new ConcurrentHashMap<>();
    private final List<Consumer<GuardPlanSnapshot>> listeners = new CopyOnWriteArrayList<>();

    public PropertiesGuardPlanSource(AccessGuardProperties properties) {
        this.propertiesRef = new AtomicReference<>(Objects.requireNonNull(properties, "properties"));
    }

    @Override
    public String name() {
        return "properties";
    }

    @Override
    public int priority() {
        return 0;
    }

    public AccessGuardProperties currentProperties() {
        return propertiesRef.get();
    }

    public boolean isGlobalEnabled() {
        return propertiesRef.get().isEnabled();
    }

    /**
     * Atomically replaces the active properties snapshot and pushes updated plans to all subscribers.
     */
    public synchronized long refresh(AccessGuardProperties updated) {
        Objects.requireNonNull(updated, "updated");
        long nextVersion = versionCounter.incrementAndGet();
        propertiesRef.set(updated);
        cache.clear();
        updated.getRules().forEach((rawId, rule) -> {
            if (rawId == null || rawId.isBlank() || rule == null) {
                return;
            }
            String ruleId = rawId.trim();
            GuardPlanSnapshot snapshot = compile(updated, ruleId, rule, nextVersion);
            cache.put(ruleId, snapshot);
            for (Consumer<GuardPlanSnapshot> listener : listeners) {
                listener.accept(snapshot);
            }
        });
        return nextVersion;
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
        AccessGuardProperties properties = propertiesRef.get();
        AccessGuardProperties.Rule rule = properties.getRules().get(normalized);
        if (rule == null) {
            return Optional.empty();
        }
        GuardPlanSnapshot compiled = compile(properties, normalized, rule, versionCounter.get());
        GuardPlanSnapshot existing = cache.putIfAbsent(normalized, compiled);
        return Optional.of(existing != null ? existing : compiled);
    }

    @Override
    public AutoCloseable subscribe(Consumer<GuardPlanSnapshot> listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private GuardPlanSnapshot compile(
            AccessGuardProperties properties,
            String ruleId,
            AccessGuardProperties.Rule rule,
            long version
    ) {
        GuardPlan plan = toPlan(properties, ruleId, rule);
        String secret = properties.getKey().getHmacSecret();
        String stateVersion = stateFingerprint(plan, secret);
        String configFingerprint = configFingerprint(plan, secret);
        GuardPlan versionedPlan = new GuardPlan(
                plan.id(), plan.enabled(), plan.key(), plan.admission(), plan.execution(),
                plan.failurePolicies(), plan.observability(), stateVersion);
        return new GuardPlanSnapshot(
                ruleId, version, Instant.now(), name(), versionedPlan, configFingerprint);
    }

    private GuardPlan toPlan(AccessGuardProperties properties, String ruleId, AccessGuardProperties.Rule rule) {
        List<String> contributors = rule.getKey().getContributors().isEmpty()
                ? properties.getKey().getContributors()
                : rule.getKey().getContributors();
        KeyConfig key = new KeyConfig(
                contributors,
                properties.getKey().getTrustedProxies(),
                properties.getKey().getHmacSecret(),
                properties.getKey().getHeaders(),
                properties.getKey().getMaxPartLength());

        List<String> mergedDenyKeys = new ArrayList<>();
        if (properties.getGlobalStaticDeny() != null && properties.getGlobalStaticDeny().getKeys() != null) {
            mergedDenyKeys.addAll(properties.getGlobalStaticDeny().getKeys());
        }
        if (rule.getDenyList().getStaticKeys() != null) {
            mergedDenyKeys.addAll(rule.getDenyList().getStaticKeys());
        }
        List<String> mergedDenyCidrs = new ArrayList<>();
        if (properties.getGlobalStaticDeny() != null && properties.getGlobalStaticDeny().getCidrs() != null) {
            mergedDenyCidrs.addAll(properties.getGlobalStaticDeny().getCidrs());
        }
        if (rule.getDenyList().getStaticCidrs() != null) {
            mergedDenyCidrs.addAll(rule.getDenyList().getStaticCidrs());
        }
        boolean effectiveDenyEnabled = rule.getDenyList().isEnabled()
                || !mergedDenyKeys.isEmpty()
                || !mergedDenyCidrs.isEmpty();

        AdmissionConfig admission = new AdmissionConfig(
                new AdmissionConfig.DenyListConfig(
                        effectiveDenyEnabled,
                        rule.getDenyList().getDataVersion(),
                        mergedDenyKeys,
                        mergedDenyCidrs),
                new AdmissionConfig.AllowListConfig(
                        rule.getAllowList().isEnabled(),
                        rule.getAllowList().getMode(),
                        rule.getAllowList().getDataVersion(),
                        rule.getAllowList().getStaticKeys(),
                        rule.getAllowList().getStaticCidrs()));

        GuardMode mode = rule.getMode() == null ? properties.getDefaultMode() : rule.getMode();
        ExecutionConfig execution = new ExecutionConfig(mode, rule.isEmergencyBlockAll());

        AccessGuardProperties.Failures failure = rule.getFailurePolicies();
        EnumMap<FailurePoint, FailurePolicy> policies = new EnumMap<>(FailurePoint.class);
        policies.put(FailurePoint.KEY_RESOLUTION, failure.getKeyResolution());
        policies.put(FailurePoint.DENY_LIST_STORE, failure.getDenyListStore());
        policies.put(FailurePoint.ALLOW_LIST_STORE, failure.getAllowListStore());

        AccessGuardProperties.Observability observability = rule.getObservability();
        double sampleRate = observability.getRiskSuccessSampleRate() != null
                ? observability.getRiskSuccessSampleRate()
                : properties.getRiskAudit().getDefaultSuccessSampleRate();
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
                        observability.isEndpoint(),
                        observability.isRiskAudit(),
                        sampleRate),
                "pending");
    }

    public static String stateFingerprint(GuardPlan plan, String secret) {
        String stateDescriptor = plan.id()
                + "|key=" + plan.key().contributors()
                + "|headers=" + plan.key().headers()
                + "|maxPart=" + plan.key().maxPartLength();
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
