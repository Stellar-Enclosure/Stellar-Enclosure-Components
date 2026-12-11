package top.egon.cola.component.accessguard.risk;

/**
 * Extension point for shipping {@link RiskAccessEventV1} records to Data Warehouse / Kafka pipelines.
 *
 * <p>The default implementation ({@link LoggingRiskEventSink}) emits single-line JSON to a dedicated
 * SLF4J logger ({@code egon.access.guard.risk.audit}) picked up by the node Grafana Alloy DaemonSet.
 * Services requiring direct Kafka streaming can register a custom async {@code RiskEventSink} bean.</p>
 */
@FunctionalInterface
public interface RiskEventSink {

    void emit(RiskAccessEventV1 event);
}
