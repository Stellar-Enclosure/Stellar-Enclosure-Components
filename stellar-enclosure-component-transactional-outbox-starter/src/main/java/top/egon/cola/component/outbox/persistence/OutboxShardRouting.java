package top.egon.cola.component.outbox.persistence;

import top.egon.cola.component.common.mybatis.routing.EgonColaPhysicalTargetBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO.PartitionKeyBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaTransactionWriteTarget;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.outbox.api.OutboxShardIdentity;
import top.egon.cola.component.outbox.common.exception.OutboxConfigurationException;
import top.egon.cola.component.outbox.migration.OutboxStorageTopology;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Resolves the technical slot from the transaction's already-pinned physical write group. */
public final class OutboxShardRouting {

    public static final String QUEUE_MEMBER_TABLE = "egon_cola_outbox_queue_member";
    public static final String QUEUE_LEASE_TABLE = "egon_cola_outbox_queue_lease";

    private final DataSource dataSource;
    private final Map<Integer, String> slots;
    private final boolean tenantSharded;

    public OutboxShardRouting(DataSource dataSource, EgonColaShardingProperties properties,
                              Map<String, EgonColaRoutingProfileBO> profiles) {
        this.dataSource = dataSource;
        EgonColaRoutingProfileBO profile = profiles.get("egon_cola_outbox_message");
        if (profile == null) {
            throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
        }
        Set<String> primaries = OutboxStorageTopology.primaries(properties).keySet();
        boolean isTenantLegacy = profile.kind() == EgonColaRoutingProfileBO.TableKindEnum.TENANT_LEGACY;
        Map<Integer, String> resolved;
        switch (profile.kind()) {
            case SINGLE -> {
                String singleGroup = profile.actualNodes().get(new PartitionKeyBO(0, 0)).getFirst().group();
                if (!primaries.contains(singleGroup)) {
                    throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_MISMATCH");
                }
                resolved = Map.of(0, singleGroup);
            }
            case TECHNICAL_GROUP -> {
                resolved = profile.tenantSlotMap();
                if (!Set.copyOf(resolved.values()).equals(primaries)
                        || resolved.size() > 1 && properties.getMode() != EgonColaShardingProperties.ModeEnum.SHARDING_READWRITE) {
                    throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_MISMATCH");
                }
            }
            case TENANT_LEGACY -> {
                List<EgonColaPhysicalTargetBO> nodes = profile.actualNodes().get(new PartitionKeyBO(0, 0));
                if (nodes == null || nodes.isEmpty()) {
                    throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
                }
                Map<Integer, String> bySlot = new TreeMap<>();
                for (int index = 0; index < nodes.size(); index++) {
                    String group = nodes.get(index).group();
                    if (!primaries.contains(group)) {
                        throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_MISMATCH");
                    }
                    bySlot.put(index, group);
                }
                resolved = bySlot;
            }
            default -> throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
        }
        if (profiles.containsKey(QUEUE_MEMBER_TABLE) || profiles.containsKey(QUEUE_LEASE_TABLE)) {
            requireQueueProfiles(profiles);
        }
        this.slots = Map.copyOf(new TreeMap<>(resolved));
        this.tenantSharded = isTenantLegacy;
    }

    public static void requireQueueProfiles(Map<String, EgonColaRoutingProfileBO> profiles) {
        var message = profiles.get("egon_cola_outbox_message");
        if (message == null) {
            throw new OutboxConfigurationException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
        }
        for (String table : List.of(QUEUE_MEMBER_TABLE, QUEUE_LEASE_TABLE)) {
            var queue = profiles.get(table);
            if (queue == null) {
                throw new OutboxConfigurationException("OUTBOX_QUEUE_TOPOLOGY_MISMATCH: " + table);
            }
            if (message.kind() == EgonColaRoutingProfileBO.TableKindEnum.TENANT_LEGACY
                    && queue.kind() == EgonColaRoutingProfileBO.TableKindEnum.SINGLE) {
                continue;
            }
            if (queue.kind() != message.kind()
                    || !queue.tenantSlotMap().equals(message.tenantSlotMap())
                    || !queue.actualNodes().keySet().equals(message.actualNodes().keySet())) {
                throw new OutboxConfigurationException("OUTBOX_QUEUE_TOPOLOGY_MISMATCH: " + table);
            }
            message.actualNodes().forEach((partition, targets) -> {
                var expected = targets.stream()
                        .map(node -> new EgonColaPhysicalTargetBO(node.group(), node.schema(), table))
                        .toList();
                var actual = queue.actualNodes().get(partition);
                if (actual.size() != expected.size() || !Set.copyOf(expected).equals(Set.copyOf(actual))) {
                    throw new OutboxConfigurationException("OUTBOX_QUEUE_TOPOLOGY_MISMATCH: " + table);
                }
            });
        }
    }

    /** Compatibility for direct construction of a single-source store. */
    public OutboxShardRouting() {
        this.dataSource = null;
        this.slots = Map.of(0, "legacy");
        this.tenantSharded = false;
    }

    public boolean isTenantSharded() {
        return tenantSharded;
    }

    public int resolveTenantSlot(long tenantId) {
        if (slots.size() == 1 || tenantId <= 0) {
            return 0;
        }
        return (int) Long.remainderUnsigned(tenantId, slots.size());
    }

    public int currentSlot() {
        if (slots.size() == 1) {
            return 0;
        }
        String group = EgonColaTransactionWriteTarget.currentGroup(dataSource);
        if (group != null) {
            for (var entry : slots.entrySet()) {
                if (entry.getValue().equals(group)) {
                    return entry.getKey();
                }
            }
        }
        if (tenantSharded) {
            return 0;
        }
        EgonColaTransactionWriteTarget.markRollbackOnly(dataSource);
        throw new OutboxConfigurationException("OUTBOX_BUSINESS_WRITE_TARGET_REQUIRED");
    }

    public void selectGroup(String group) {
        if (group == null || !slots.containsValue(group)) {
            EgonColaTransactionWriteTarget.markRollbackOnly(dataSource);
            throw new IllegalArgumentException("OUTBOX_SHARD_GROUP_UNKNOWN");
        }
        var target = EgonColaTransactionWriteTarget.capture(dataSource);
        if (target == null) {
            if (tenantSharded) {
                return;
            }
            throw new OutboxConfigurationException("OUTBOX_TRANSACTION_REQUIRED");
        }
        target.pin(group, null);
    }

    public String generatedIdentity(String generated) {
        if (slots.size() == 1 || tenantSharded) {
            return generated;
        }
        try {
            String result = OutboxShardIdentity.forSlot(currentSlot(), generated);
            if (result.length() <= 64) {
                return result;
            }
            throw new IllegalArgumentException("OUTBOX_SHARD_MESSAGE_ID_TOO_LONG");
        } catch (IllegalArgumentException failure) {
            EgonColaTransactionWriteTarget.markRollbackOnly(dataSource);
            throw failure;
        }
    }

    public void validateIdentity(int slot, String messageId, String idempotencyKey) {
        if (slots.size() == 1 || tenantSharded) {
            return;
        }
        try {
            if (OutboxShardIdentity.slotOf(messageId, slots) == slot
                    && (idempotencyKey == null || OutboxShardIdentity.slotOf(idempotencyKey, slots) == slot)) {
                return;
            }
            throw new IllegalArgumentException("OUTBOX_SHARD_IDENTITY_MISMATCH");
        } catch (IllegalArgumentException failure) {
            EgonColaTransactionWriteTarget.markRollbackOnly(dataSource);
            throw failure;
        }
    }

    public List<Integer> slots() {
        return slots.keySet().stream().sorted().toList();
    }

    public void requireSlot(int slot) {
        if (!slots.containsKey(slot)) {
            throw new IllegalArgumentException("OUTBOX_SHARD_SLOT_UNKNOWN");
        }
    }
}
