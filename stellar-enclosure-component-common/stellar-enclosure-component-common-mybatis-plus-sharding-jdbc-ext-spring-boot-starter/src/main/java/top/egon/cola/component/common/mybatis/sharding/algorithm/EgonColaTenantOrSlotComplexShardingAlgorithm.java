package top.egon.cola.component.common.mybatis.sharding.algorithm;

import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.sharding.api.sharding.complex.ComplexKeysShardingAlgorithm;
import org.apache.shardingsphere.sharding.api.sharding.complex.ComplexKeysShardingValue;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * Dual-key routing over (tenant_id, shard_slot): routes by tenant_id mod totalSlots on tenant writes/queries
 * and by exact shard_slot on background technical polling.
 */
@Slf4j
public final class EgonColaTenantOrSlotComplexShardingAlgorithm implements ComplexKeysShardingAlgorithm<Comparable<?>> {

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
    public Collection<String> doSharding(Collection<String> available, ComplexKeysShardingValue<Comparable<?>> value) {
        if (value == null || available == null || value.getColumnNameAndShardingValuesMap() == null) {
            throw new IllegalArgumentException("SHARDING_KEY");
        }
        if (value.getColumnNameAndRangeValuesMap() != null && !value.getColumnNameAndRangeValuesMap().isEmpty()) {
            throw new UnsupportedOperationException("TENANT_RANGE_FORBIDDEN");
        }
        if (requireCompleteTargets && !available.containsAll(targetOrder)) {
            throw new IllegalArgumentException("SHARDING_TARGET_UNAVAILABLE");
        }
        int totalSlots = Math.multiplyExact(targetOrder.size(), tablesPerTarget);
        Collection<Comparable<?>> tenants = value.getColumnNameAndShardingValuesMap().get("tenant_id");
        Collection<Comparable<?>> slots = value.getColumnNameAndShardingValuesMap().get("shard_slot");
        Set<Integer> tenantSlots = new LinkedHashSet<>();
        boolean hasPositiveTenant = false;
        if (tenants != null) {
            for (Comparable<?> raw : tenants) {
                long tenant = parseNonNegativeLong(raw);
                if (tenant > 0) {
                    hasPositiveTenant = true;
                    tenantSlots.add((int) Long.remainderUnsigned(tenant, totalSlots));
                }
            }
        }
        Set<Integer> explicitSlots = new LinkedHashSet<>();
        if (slots != null) {
            for (Comparable<?> raw : slots) {
                long slot = parseNonNegativeLong(raw);
                if (slot >= totalSlots) {
                    throw new IllegalArgumentException("SHARDING_TARGET_UNAVAILABLE");
                }
                explicitSlots.add((int) slot);
            }
        }
        Set<Integer> resolvedSlots;
        if (hasPositiveTenant && !explicitSlots.isEmpty()) {
            tenantSlots.retainAll(explicitSlots);
            if (tenantSlots.isEmpty()) {
                throw new IllegalArgumentException("SHARDING_KEY_SLOT_MISMATCH");
            }
            resolvedSlots = tenantSlots;
        } else if (hasPositiveTenant) {
            resolvedSlots = tenantSlots;
        } else if (!explicitSlots.isEmpty()) {
            resolvedSlots = explicitSlots;
        } else {
            throw new IllegalArgumentException("SHARDING_KEY");
        }
        Set<String> selectedTargets = new LinkedHashSet<>();
        for (int slot : resolvedSlots) {
            String target = targetOrder.get(slot / tablesPerTarget);
            if (!available.contains(target)) {
                throw new IllegalArgumentException("SHARDING_TARGET_UNAVAILABLE");
            }
            selectedTargets.add(target);
        }
        return List.copyOf(selectedTargets);
    }

    private static long parseNonNegativeLong(Comparable<?> raw) {
        if (raw == null) {
            throw new IllegalArgumentException("SHARDING_KEY");
        }
        long parsed;
        if (raw instanceof Number number) {
            parsed = number.longValue();
        } else {
            parsed = Long.parseLong(raw.toString().trim());
        }
        if (parsed < 0) {
            throw new IllegalArgumentException("SHARDING_KEY");
        }
        return parsed;
    }
}
