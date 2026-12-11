package top.egon.cola.component.accessguard.risk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Default {@link RiskEventSink} that writes single-line JSONL records to a dedicated logger
 * ({@value #LOGGER_NAME}) so node log collectors (Grafana Alloy) can route risk events without
 * pulling Kafka client dependencies into every microservice.
 */
public final class LoggingRiskEventSink implements RiskEventSink {

    public static final String LOGGER_NAME = "egon.access.guard.risk.audit";

    private final Logger auditLogger;
    private final Logger errorLogger = LoggerFactory.getLogger(LoggingRiskEventSink.class);
    private final ObjectMapper objectMapper;

    public LoggingRiskEventSink(ObjectMapper objectMapper) {
        this(LoggerFactory.getLogger(LOGGER_NAME), objectMapper);
    }

    public LoggingRiskEventSink(Logger auditLogger, ObjectMapper objectMapper) {
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @Override
    public void emit(RiskAccessEventV1 event) {
        if (event == null || !auditLogger.isInfoEnabled()) {
            return;
        }
        try {
            auditLogger.info(objectMapper.writeValueAsString(event));
        } catch (Exception exception) {
            errorLogger.warn("Failed to serialize RiskAccessEventV1 scene={} eventId={}: {}",
                    event.scene(), event.eventId(), exception.getClass().getSimpleName());
        }
    }
}
