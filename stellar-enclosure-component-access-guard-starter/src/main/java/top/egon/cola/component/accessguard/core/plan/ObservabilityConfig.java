package top.egon.cola.component.accessguard.core.plan;

public record ObservabilityConfig(
        boolean finalEvents,
        boolean stageEvents,
        boolean metrics,
        boolean logging,
        boolean endpoint,
        boolean riskAudit,
        double riskSuccessSampleRate
) {

    public ObservabilityConfig {
        if (Double.isNaN(riskSuccessSampleRate) || riskSuccessSampleRate < 0.0d || riskSuccessSampleRate > 1.0d) {
            throw new IllegalArgumentException("riskSuccessSampleRate must be between 0.0 and 1.0");
        }
    }

    public ObservabilityConfig(
            boolean finalEvents,
            boolean stageEvents,
            boolean metrics,
            boolean logging,
            boolean endpoint
    ) {
        this(finalEvents, stageEvents, metrics, logging, endpoint, true, 1.0d);
    }

    public static ObservabilityConfig defaults() {
        return new ObservabilityConfig(true, false, true, true, true, true, 1.0d);
    }
}
