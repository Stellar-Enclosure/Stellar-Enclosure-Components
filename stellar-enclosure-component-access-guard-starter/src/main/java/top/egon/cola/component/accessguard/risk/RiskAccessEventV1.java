package top.egon.cola.component.accessguard.risk;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Structured business-layer risk audit event v1 for Data Warehouse / Flink risk control pipelines.
 *
 * <p>Aligned with Yuheng's {@code GatewayCallEventV1} envelope so events can be joined by
 * {@code trace.traceId} across network, gateway, and business-method layers.</p>
 */
public record RiskAccessEventV1(
        String schemaVersion,
        String eventType,
        String eventId,
        long occurredAt,
        long durationMs,
        ServiceInfo service,
        TraceInfo trace,
        String scene,
        String entrypoint,
        SubjectInfo subject,
        DecisionInfo guardDecision,
        BusinessOutcome businessOutcome,
        Map<String, Object> riskFeatures
) {

    public static final String SCHEMA_VERSION = "v1";
    public static final String EVENT_TYPE = "egon.risk.access.v1";

    public RiskAccessEventV1 {
        if (!SCHEMA_VERSION.equals(schemaVersion)) {
            throw new IllegalArgumentException("schemaVersion must be v1");
        }
        if (!EVENT_TYPE.equals(eventType)) {
            throw new IllegalArgumentException("eventType must be " + EVENT_TYPE);
        }
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(trace, "trace");
        Objects.requireNonNull(scene, "scene");
        Objects.requireNonNull(entrypoint, "entrypoint");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(guardDecision, "guardDecision");
        Objects.requireNonNull(businessOutcome, "businessOutcome");
        riskFeatures = riskFeatures == null || riskFeatures.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(riskFeatures));
    }

    public record ServiceInfo(
            String bizCode,
            String appName,
            String env,
            String instanceId
    ) {
    }

    public record TraceInfo(
            String traceId,
            String spanId,
            String requestId
    ) {
    }

    public record SubjectInfo(
            String keyHash,
            String principal,
            String tenantId,
            String clientIp,
            String bindingKey
    ) {
    }

    public record DecisionInfo(
            String mode,
            boolean allowed,
            boolean wouldReject,
            String decision,
            String resolution,
            String policy
    ) {
    }

    public record BusinessOutcome(
            boolean executed,
            boolean success,
            String exceptionType,
            String errorCode
    ) {
    }
}
