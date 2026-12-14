package top.egon.cola.component.common.mybatis.sharding.strategy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import top.egon.cola.component.common.mybatis.exception.EgonColaMybatisPlusConfigurationException;
import top.egon.cola.component.common.mybatis.routing.EgonColaPhysicalTargetBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO.PartitionKeyBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO.TableKindEnum;
import top.egon.cola.component.common.mybatis.sharding.algorithm.EgonColaStandardTenantIdShardingAlgorithm;
import top.egon.cola.component.common.mybatis.sharding.algorithm.EgonColaTenantOrSlotComplexShardingAlgorithm;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties.PhysicalDataSourceProperties;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties.TableProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One-level tenant_id standard sharding (with configurable tablesPerGroup and optional shard_slot dual-key),
 * mapped to the existing TENANT_LEGACY profile kind.
 */
@Slf4j
@Component("STANDARD_TENANT_ID")
@RequiredArgsConstructor
public class EgonColaStandardTenantIdShardingStrategy implements EgonColaShardingStrategy {

    static final String TYPE = "STANDARD_TENANT_ID";
    private static final String ALGORITHM = EgonColaStandardTenantIdShardingAlgorithm.class.getName();
    private static final String DUAL_KEY_ALGORITHM = EgonColaTenantOrSlotComplexShardingAlgorithm.class.getName();

    @Override
    public String type() {
        return TYPE;
    }

    public static boolean isDualKeyTenantAndSlot(TableProperties table) {
        return table != null && table.tableColumns() != null
                && table.tableColumns().size() == 2
                && Set.copyOf(table.tableColumns()).equals(Set.of("tenant_id", "shard_slot"));
    }

    @Override
    public void validateTable(TableProperties table) {
        EgonColaSingleTableShardingStrategy.requireType(table, TYPE);
        String column = table.shardingColumn() == null || table.shardingColumn().isBlank()
                ? "tenant_id" : table.shardingColumn();
        if (!"tenant_id".equals(column)) {
            throw new EgonColaMybatisPlusConfigurationException("SHARDING_KEY");
        }
        if (table.tableColumns() != null && !table.tableColumns().isEmpty() && !isDualKeyTenantAndSlot(table)) {
            throw new EgonColaMybatisPlusConfigurationException("SHARDING_KEY");
        }
        int tablesPerGroup = table.tablesPerGroup() == null ? 1 : table.tablesPerGroup();
        if (tablesPerGroup < 1 || tablesPerGroup > 1024) {
            throw new EgonColaMybatisPlusConfigurationException("INVALID_TOPOLOGY");
        }
    }

    @Override
    public String toRulesFragment(String logicalTable, TableProperties table,
                                  List<PhysicalDataSourceProperties> dataSources) {
        EgonColaRoutingProfileBO profile = toRoutingProfile(logicalTable, table, dataSources);
        List<EgonColaPhysicalTargetBO> nodes = profile.actualNodes().get(new PartitionKeyBO(0, 0));
        String actual = EgonColaShardingStrategyNodes.joinNodes(nodes);
        List<String> databaseTargets = nodes.stream().map(EgonColaPhysicalTargetBO::group).distinct().toList();
        List<String> tableTargets = nodes.stream().map(EgonColaPhysicalTargetBO::table).toList();
        int tablesPerGroup = table.tablesPerGroup() == null ? 1 : table.tablesPerGroup();
        if (isDualKeyTenantAndSlot(table)) {
            return "tables:\n  " + logicalTable + ":\n    actualDataNodes: " + actual
                    + "\n    databaseStrategy:\n      complex:\n        shardingColumns: tenant_id,shard_slot\n"
                    + "        shardingAlgorithmName: " + logicalTable + "_database\n"
                    + "    tableStrategy:\n      complex:\n        shardingColumns: tenant_id,shard_slot\n"
                    + "        shardingAlgorithmName: " + logicalTable + "_table\n"
                    + "shardingAlgorithms:\n"
                    + dualKeyAlgorithm(logicalTable + "_database", databaseTargets, tablesPerGroup, true)
                    + dualKeyAlgorithm(logicalTable + "_table", tableTargets, 1, false);
        }
        return "tables:\n  " + logicalTable + ":\n    actualDataNodes: " + actual
                + "\n    databaseStrategy:\n      standard:\n        shardingColumn: tenant_id\n"
                + "        shardingAlgorithmName: " + logicalTable + "_database\n"
                + "    tableStrategy:\n      standard:\n        shardingColumn: tenant_id\n"
                + "        shardingAlgorithmName: " + logicalTable + "_table\n"
                + "shardingAlgorithms:\n"
                + standardAlgorithm(logicalTable + "_database", databaseTargets, tablesPerGroup, true)
                + standardAlgorithm(logicalTable + "_table", tableTargets, 1, false);
    }

    private static String standardAlgorithm(String name, List<String> targetOrder,
                                            int tablesPerTarget, boolean requireComplete) {
        String extra = tablesPerTarget > 1 ? "      tables-per-target: " + tablesPerTarget + "\n" : "";
        return "  " + name + ":\n    type: CLASS_BASED\n    props:\n"
                + "      strategy: STANDARD\n      algorithmClassName: " + ALGORITHM + "\n"
                + "      target-order: " + String.join(",", targetOrder) + "\n"
                + extra
                + "      require-complete-targets: " + requireComplete + "\n";
    }

    private static String dualKeyAlgorithm(String name, List<String> targetOrder,
                                           int tablesPerTarget, boolean requireComplete) {
        String extra = tablesPerTarget > 1 ? "      tables-per-target: " + tablesPerTarget + "\n" : "";
        return "  " + name + ":\n    type: CLASS_BASED\n    props:\n"
                + "      strategy: COMPLEX\n      algorithmClassName: " + DUAL_KEY_ALGORITHM + "\n"
                + "      target-order: " + String.join(",", targetOrder) + "\n"
                + extra
                + "      require-complete-targets: " + requireComplete + "\n";
    }

    @Override
    public EgonColaRoutingProfileBO toRoutingProfile(String logicalTable, TableProperties table,
                                                     List<PhysicalDataSourceProperties> dataSources) {
        validateTable(table);
        List<String> groups = EgonColaShardingStrategyNodes.primaryGroups(dataSources, table);
        if (groups.isEmpty()) {
            throw new EgonColaMybatisPlusConfigurationException("BROADCAST_PRIMARY_REQUIRED");
        }
        int tablesPerGroup = table.tablesPerGroup() == null ? 1 : table.tablesPerGroup();
        String schema = table.schema() == null || table.schema().isBlank() ? "public" : table.schema();
        List<EgonColaPhysicalTargetBO> nodes = new ArrayList<>(groups.size() * tablesPerGroup);
        for (int groupIndex = 0; groupIndex < groups.size(); groupIndex++) {
            for (int tableIndex = 0; tableIndex < tablesPerGroup; tableIndex++) {
                int globalSlot = groupIndex * tablesPerGroup + tableIndex;
                nodes.add(new EgonColaPhysicalTargetBO(groups.get(groupIndex), schema, logicalTable + "_t" + globalSlot));
            }
        }
        return new EgonColaRoutingProfileBO(
                logicalTable,
                TableKindEnum.TENANT_LEGACY,
                "legacy-v1",
                1,
                1,
                Map.of(),
                null,
                null,
                EgonColaShardingStrategyNodes.SEED,
                Map.of(new PartitionKeyBO(0, 0), nodes),
                1,
                null);
    }
}
