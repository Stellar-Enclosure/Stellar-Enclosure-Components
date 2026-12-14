package top.egon.cola.component.common.mybatis.sharding.algorithm;

import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.sharding.api.sharding.standard.PreciseShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.RangeShardingValue;
import org.apache.shardingsphere.sharding.api.sharding.standard.StandardShardingAlgorithm;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/** Routes one-level tenant sharding over the target names supplied by ShardingSphere. */
@Slf4j
public final class EgonColaStandardTenantIdShardingAlgorithm implements StandardShardingAlgorithm<Comparable<?>> {

    private volatile List<String> targetOrder = List.of();
    private int tablesPerTarget = 1;
    private boolean requireCompleteTargets;

    @Override
    public void init(Properties properties) {
        String configuredOrder = properties == null ? null : properties.getProperty("target-order");
        if (configuredOrder == null || configuredOrder.isBlank()) {
            throw new IllegalArgumentException("STANDARD_TARGET_ORDER_REQUIRED");
        }
        Set<String> orderedTargets = new LinkedHashSet<>();
        for (String candidate : configuredOrder.split(",", -1)) {
            String target = candidate.trim();
            if (target.isBlank() || !orderedTargets.add(target)) {
                throw new IllegalArgumentException("STANDARD_TARGET_ORDER_INVALID");
            }
        }
        int parsedTablesPerTarget = Integer.parseInt(properties.getProperty("tables-per-target", "1"));
        if (parsedTablesPerTarget < 1 || parsedTablesPerTarget > 1024) {
            throw new IllegalArgumentException("STANDARD_TABLES_PER_TARGET_INVALID");
        }
        targetOrder = List.copyOf(orderedTargets);
        tablesPerTarget = parsedTablesPerTarget;
        requireCompleteTargets = Boolean.parseBoolean(properties.getProperty("require-complete-targets", "false"));
    }

    @Override
    public String doSharding(Collection<String> available, PreciseShardingValue<Comparable<?>> value) {
        if (value == null || available == null) {
            throw new IllegalArgumentException("SHARDING_KEY");
        }
        long tenant = EgonColaShardingValue.positive(value.getValue());
        if (requireCompleteTargets && !available.containsAll(targetOrder)) {
            throw new IllegalArgumentException("SHARDING_TARGET_UNAVAILABLE");
        }
        int totalSlots = Math.multiplyExact(targetOrder.size(), tablesPerTarget);
        int globalSlot = (int) Long.remainderUnsigned(tenant, totalSlots);
        String chosen = targetOrder.get(globalSlot / tablesPerTarget);
        if (!available.contains(chosen)) {
            throw new IllegalArgumentException("SHARDING_TARGET_UNAVAILABLE");
        }
        return chosen;
    }

    @Override
    public Collection<String> doSharding(Collection<String> available, RangeShardingValue<Comparable<?>> value) {
        throw new UnsupportedOperationException("TENANT_RANGE_FORBIDDEN");
    }
}
