package top.egon.cola.component.accessguard.risk;

import org.slf4j.MDC;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.GuardOutcome;
import top.egon.cola.component.accessguard.core.GuardOutcomeType;
import top.egon.cola.component.accessguard.core.GuardResolution;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.common.core.exception.CommonException;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Builds and emits {@link RiskAccessEventV1} records with sampling and fail-safe isolation.
 */
public final class RiskAuditEmitter {

    private final RiskEventSink sink;
    private final RiskFieldExtractor fieldExtractor;
    private final Supplier<AccessGuardProperties> propertiesSupplier;
    private final String instanceId;

    public RiskAuditEmitter(
            RiskEventSink sink,
            RiskFieldExtractor fieldExtractor,
            Supplier<AccessGuardProperties> propertiesSupplier,
            String instanceId
    ) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.fieldExtractor = Objects.requireNonNull(fieldExtractor, "fieldExtractor");
        this.propertiesSupplier = Objects.requireNonNull(propertiesSupplier, "propertiesSupplier");
        this.instanceId = instanceId == null ? "" : instanceId;
    }

    public void emit(
            GuardInvocation invocation,
            GuardOutcome outcome,
            GuardMode mode,
            ObservabilityConfig observability,
            String keyHash,
            String clientIp,
            boolean executed,
            Throwable businessFailure
    ) {
        AccessGuardProperties properties = propertiesSupplier.get();
        if (properties == null || !properties.getRiskAudit().isEnabled() || !observability.riskAudit()) {
            return;
        }
        boolean alwaysCapture = outcome.type() != GuardOutcomeType.ALLOWED
                || outcome.resolution() == GuardResolution.SHADOW_OBSERVED
                || businessFailure != null;
        if (!alwaysCapture && !shouldSample(observability.riskSuccessSampleRate())) {
            return;
        }
        try {
            AccessGuardProperties.RiskAudit auditProps = properties.getRiskAudit();
            Map<String, Object> features = fieldExtractor.extract(
                    invocation.executable(),
                    invocation.arguments(),
                    properties.getKey().getHmacSecret(),
                    auditProps.getHmacSecretId());
            RiskAccessEventV1.ServiceInfo serviceInfo = new RiskAccessEventV1.ServiceInfo(
                    auditProps.getBizCode(),
                    auditProps.getAppName(),
                    auditProps.getEnv(),
                    instanceId);
            RiskAccessEventV1.TraceInfo traceInfo = new RiskAccessEventV1.TraceInfo(
                    firstNonBlank(MDC.get("traceId"), MDC.get("trace_id")),
                    firstNonBlank(MDC.get("spanId"), MDC.get("span_id")),
                    firstNonBlank(MDC.get("requestId"), MDC.get("x-egon-request-id")));
            RiskAccessEventV1.SubjectInfo subjectInfo = new RiskAccessEventV1.SubjectInfo(
                    keyHash == null ? "" : keyHash,
                    attributeString(invocation, "principal"),
                    attributeString(invocation, "tenantId"),
                    clientIp == null ? "" : clientIp,
                    attributeString(invocation, "bindingKey"));
            boolean allowed = outcome.type() == GuardOutcomeType.ALLOWED
                    || outcome.resolution() == GuardResolution.SHADOW_OBSERVED
                    || outcome.resolution() == GuardResolution.FAIL_OPEN;
            boolean wouldReject = outcome.type() == GuardOutcomeType.REJECTED
                    || outcome.resolution() == GuardResolution.SHADOW_OBSERVED;
            RiskAccessEventV1.DecisionInfo decisionInfo = new RiskAccessEventV1.DecisionInfo(
                    mode.name(),
                    allowed,
                    wouldReject,
                    outcome.decision().name(),
                    outcome.resolution().name(),
                    outcome.policy());
            RiskAccessEventV1.BusinessOutcome businessOutcome = new RiskAccessEventV1.BusinessOutcome(
                    executed,
                    executed && businessFailure == null,
                    businessFailure == null ? "" : businessFailure.getClass().getSimpleName(),
                    extractErrorCode(businessFailure));
            RiskAccessEventV1 event = new RiskAccessEventV1(
                    RiskAccessEventV1.SCHEMA_VERSION,
                    RiskAccessEventV1.EVENT_TYPE,
                    UUID.randomUUID().toString(),
                    System.currentTimeMillis(),
                    outcome.elapsed().toMillis(),
                    serviceInfo,
                    traceInfo,
                    invocation.ruleId(),
                    invocation.entryType().name(),
                    subjectInfo,
                    decisionInfo,
                    businessOutcome,
                    features);
            sink.emit(event);
        } catch (RuntimeException ignored) {
            // Risk telemetry must never affect business execution.
        }
    }

    private static boolean shouldSample(double sampleRate) {
        if (sampleRate >= 1.0d) {
            return true;
        }
        if (sampleRate <= 0.0d) {
            return false;
        }
        return ThreadLocalRandom.current().nextDouble() < sampleRate;
    }

    private static String attributeString(GuardInvocation invocation, String key) {
        Object value = invocation.attributes().get(key);
        return value == null ? "" : value.toString();
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback == null ? "" : fallback;
    }

    private static String extractErrorCode(Throwable failure) {
        if (failure == null) {
            return "";
        }
        if (failure instanceof CommonException common) {
            return common.getStatus() != null ? common.getStatus() : String.valueOf(common.getCode());
        }
        return failure.getClass().getSimpleName();
    }
}
