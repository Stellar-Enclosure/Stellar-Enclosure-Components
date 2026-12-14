package top.egon.cola.component.outbox.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlManifestBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlResult;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlTargetBO;
import top.egon.cola.component.common.mybatis.ddl.EgonColaDdlTargetBO.RoleEnum;
import top.egon.cola.component.common.mybatis.ddl.EgonColaPostgreDdlRunner;
import top.egon.cola.component.common.mybatis.ddl.EgonColaManagedDdlInitializer;
import top.egon.cola.component.common.mybatis.routing.EgonColaPhysicalTargetBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO;
import top.egon.cola.component.common.mybatis.routing.EgonColaRoutingProfileBO.PartitionKeyBO;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties.ModeEnum;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties.PhysicalDataSourceProperties;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator;
import top.egon.cola.component.common.mybatis.sharding.bootstrap.EgonColaShardingTopologyValidator.TopologyBO;
import top.egon.cola.component.outbox.autoconfigure.OutboxMpStorageProperties;
import top.egon.cola.component.outbox.api.OutboxShardIdentity;
import top.egon.cola.component.outbox.persistence.OutboxShardRouting;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Prepares the fixed outbox schema through the shared managed-DDL runner or read-only verification path. */
@Slf4j
@Validated
public class OutboxManagedDdlInitializer {

    private static final String OUTBOX_SCHEMA = "egon_outbox";
    private static final List<String> REQUIRED_TABLES = List.of("egon_cola_outbox_message", "ddl_history");

    @Qualifier("egonColaPostgreDdlRunner")
    private final EgonColaPostgreDdlRunner ddlRunner;

    @Qualifier("egonColaShardingTopologyValidator")
    private final EgonColaShardingTopologyValidator topologyValidator;

    @Qualifier("egonColaValidationUtils")
    private final ValidationUtils validationUtils;

    @Qualifier("egon.cola.component.mybatis-plus.sharding-top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties")
    private final EgonColaShardingProperties shardingProperties;

    @Qualifier("outboxMpStorageProperties")
    private final OutboxMpStorageProperties storageProperties;

    @Qualifier("outboxStateMachineObjectMapper")
    private final ObjectMapper objectMapper;

    private final Duration topologyReadyTimeout;

    private final ResourcePatternResolver resources = new PathMatchingResourcePatternResolver();

    private volatile ReadinessBO readiness;
    private volatile boolean multiGroupMode;
    private volatile boolean tenantShardedMode;

    public OutboxManagedDdlInitializer(EgonColaPostgreDdlRunner ddlRunner,
                                      EgonColaShardingTopologyValidator topologyValidator,
                                      ValidationUtils validationUtils,
                                      EgonColaShardingProperties shardingProperties,
                                      OutboxMpStorageProperties storageProperties,
                                      ObjectMapper objectMapper) {
        this(ddlRunner, topologyValidator, validationUtils, shardingProperties, storageProperties,
                objectMapper, Duration.ofSeconds(60));
    }

    public OutboxManagedDdlInitializer(EgonColaPostgreDdlRunner ddlRunner,
                                      EgonColaShardingTopologyValidator topologyValidator,
                                      ValidationUtils validationUtils,
                                      EgonColaShardingProperties shardingProperties,
                                      OutboxMpStorageProperties storageProperties,
                                      ObjectMapper objectMapper,
                                      Duration topologyReadyTimeout) {
        this.ddlRunner = ddlRunner;
        this.topologyValidator = topologyValidator;
        this.validationUtils = validationUtils;
        this.shardingProperties = shardingProperties;
        this.storageProperties = storageProperties;
        this.objectMapper = objectMapper;
        this.topologyReadyTimeout = topologyReadyTimeout;
    }

    public synchronized void initialize(@NotEmpty Map<@NotBlank String, @NotNull DataSource> physicalSources,
                                        @NotEmpty byte[] yaml) {
        readiness = null;
        if (physicalSources == null || physicalSources.isEmpty() || yaml == null || yaml.length == 0) {
            throw new IllegalArgumentException("OUTBOX_DDL_INPUT_REQUIRED");
        }
        validationUtils.validate(shardingProperties);
        validationUtils.validate(storageProperties);
        validateStorageTopology();

        Map<String, PhysicalDataSourceProperties> primaries = OutboxStorageTopology.primaries(shardingProperties);
        multiGroupMode = primaries.size() > 1;
        if (physicalSources.size() != shardingProperties.getDataSources().size()
                || shardingProperties.getDataSources().stream().anyMatch(source -> !physicalSources.containsKey(source.name()))) {
            throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_INVALID");
        }

        TopologyBO topology = topologyValidator.validate(shardingProperties, yaml);
        EgonColaRoutingProfileBO messageProfile = topology.profiles().get(REQUIRED_TABLES.getFirst());
        tenantShardedMode = messageProfile != null
                && messageProfile.kind() == EgonColaRoutingProfileBO.TableKindEnum.TENANT_LEGACY;
        Map<Integer, String> slots = validateTransactionAndNodes(topology, primaries);
        Map<String, DataSource> primarySources = new TreeMap<>();
        primaries.forEach((group, primary) -> primarySources.put(group, physicalSources.get(primary.name())));
        if (tenantShardedMode) {
            List<EgonColaPhysicalTargetBO> messageNodes = messageProfile.actualNodes().get(new PartitionKeyBO(0, 0));
            if (storageProperties.isAutoInitializeDdl()) {
                initializeTenantShardedTables(primarySources, topology, messageNodes);
            }
            if (shardingProperties.getMode() == ModeEnum.SHARDING_READWRITE) {
                EgonColaManagedDdlInitializer.awaitReplicaReplay(shardingProperties.getDataSources(), primaries,
                        physicalSources, topologyReadyTimeout);
            }
            readiness = new ReadinessBO(Map.copyOf(primarySources), topology.fingerprint(), List.copyOf(messageNodes));
            return;
        }
        EgonColaDdlManifestBO manifest = loadManifest();
        if (storageProperties.isAutoInitializeDdl()) {
            Set<String> targetGroups = new java.util.LinkedHashSet<>(slots.values());
            List<EgonColaDdlTargetBO> targets = primaries.entrySet().stream()
                    .filter(entry -> targetGroups.contains(entry.getKey()))
                    .map(entry -> entry.getValue())
                    .map(primary -> new EgonColaDdlTargetBO(primary.name(), OUTBOX_SCHEMA, RoleEnum.MASTER_DATA,
                            new SchemaScopedDataSource(physicalSources.get(primary.name()), OUTBOX_SCHEMA), manifest,
                            topology.fingerprint(), Set.copyOf(storageProperties.getPreviousRouteFingerprints())))
                    .toList();
            Map<String, PhysicalDataSourceProperties> targetPrimaries = new TreeMap<>();
            primaries.forEach((k, v) -> {
                if (targetGroups.contains(k)) {
                    targetPrimaries.put(k, v);
                }
            });
            List<EgonColaDdlResult> results = ddlRunner.run(targets);
            validateRunnerResults(results, manifest, targetPrimaries);
            log.info("outbox managed DDL ready: schema={} scripts={} routeFingerprint={}",
                    OUTBOX_SCHEMA, results.size(), topology.fingerprint());
        } else {
            log.info("outbox managed DDL skipped; read-only schema validation required: schema={} routeFingerprint={}",
                    OUTBOX_SCHEMA, topology.fingerprint());
        }
        if (shardingProperties.getMode() == ModeEnum.SHARDING_READWRITE) {
            EgonColaManagedDdlInitializer.awaitReplicaReplay(shardingProperties.getDataSources(), primaries,
                    physicalSources, topologyReadyTimeout);
        }
        if (slots.size() > 1) {
            Map<String, DataSource> outboxPrimaries = new TreeMap<>();
            slots.values().forEach(group -> outboxPrimaries.put(group, primarySources.get(group)));
            validateShardContents(outboxPrimaries, slots);
        }
        readiness = new ReadinessBO(Map.copyOf(primarySources), topology.fingerprint(), List.of());
    }

    public boolean isReadyFor(@NotNull DataSource primaryDataSource, @NotBlank String routeFingerprint) {
        ReadinessBO current = readiness;
        return current != null && current.primaryDataSources().values().stream().anyMatch(source -> source == primaryDataSource)
                && current.routeFingerprint().equals(routeFingerprint);
    }

    public boolean isReadwriteMode() {
        return shardingProperties.getMode() == ModeEnum.SHARDING_READWRITE;
    }

    public boolean isMultiGroupMode() {
        return multiGroupMode && !tenantShardedMode;
    }

    public boolean isTenantShardedMode() {
        return tenantShardedMode;
    }

    public List<EgonColaPhysicalTargetBO> tenantShardedNodes(@NotBlank String routeFingerprint) {
        ReadinessBO current = readiness;
        if (current == null || routeFingerprint == null || !current.routeFingerprint().equals(routeFingerprint)) {
            throw new IllegalStateException("OUTBOX_DDL_READINESS_MISSING");
        }
        return current.tenantShardedNodes();
    }

    /** Returns the retained physical PRIMARY only for read-only metadata checks after bootstrap readiness. */
    public DataSource physicalMetadataDataSource(@NotBlank String routeFingerprint) {
        if (routeFingerprint == null || routeFingerprint.isBlank()) {
            throw new IllegalArgumentException("OUTBOX_DDL_ROUTE_FINGERPRINT_REQUIRED");
        }
        ReadinessBO current = readiness;
        if (current == null || !current.routeFingerprint().equals(routeFingerprint)) {
            throw new IllegalStateException("OUTBOX_DDL_READINESS_MISSING");
        }
        if (current.primaryDataSources().size() != 1) {
            throw new IllegalStateException("OUTBOX_SINGLE_PRIMARY_REQUIRED");
        }
        return current.primaryDataSources().values().iterator().next();
    }

    public Map<String, DataSource> physicalMetadataDataSources(@NotBlank String routeFingerprint) {
        ReadinessBO current = readiness;
        if (current == null || routeFingerprint == null || !current.routeFingerprint().equals(routeFingerprint)) {
            throw new IllegalStateException("OUTBOX_DDL_READINESS_MISSING");
        }
        return current.primaryDataSources();
    }

    private void validateStorageTopology() {
        if ((shardingProperties.getMode() != ModeEnum.SHARDING
                && shardingProperties.getMode() != ModeEnum.SHARDING_READWRITE)
                || !"LOCAL".equals(shardingProperties.getTransactionDefaultType())) {
            throw new IllegalStateException("OUTBOX_SHARDING_LOCAL_REQUIRED");
        }
        OutboxStorageTopology.primaries(shardingProperties);
        if (!"db/egon-outbox-mp/manifest.json".equals(storageProperties.getManifestResource())) {
            throw new IllegalStateException("OUTBOX_DDL_MANIFEST_RESOURCE_FIXED");
        }
    }

    private Map<Integer, String> validateTransactionAndNodes(TopologyBO topology,
                                                              Map<String, PhysicalDataSourceProperties> primaries) {
        org.apache.shardingsphere.driver.yaml.YamlJDBCConfiguration configuration =
                org.apache.shardingsphere.infra.util.yaml.YamlEngine.unmarshal(
                        new String(topology.yaml(), java.nio.charset.StandardCharsets.UTF_8),
                        org.apache.shardingsphere.driver.yaml.YamlJDBCConfiguration.class);
        if (configuration.getTransaction() == null
                || !"LOCAL".equals(configuration.getTransaction().getDefaultType())) {
            throw new IllegalStateException("OUTBOX_LOCAL_TRANSACTION_REQUIRED");
        }
        EgonColaRoutingProfileBO message = topology.profiles().get(REQUIRED_TABLES.getFirst());
        if (message == null) {
            throw new IllegalStateException("OUTBOX_SINGLE_NODE_REQUIRED: " + REQUIRED_TABLES.getFirst());
        }
        Map<Integer, String> slots;
        if (message.kind() == EgonColaRoutingProfileBO.TableKindEnum.SINGLE) {
            List<EgonColaPhysicalTargetBO> singleNodes = message.actualNodes().get(new PartitionKeyBO(0, 0));
            if (singleNodes == null || singleNodes.size() != 1 || !primaries.containsKey(singleNodes.getFirst().group())) {
                throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
            }
            slots = Map.of(0, singleNodes.getFirst().group());
        } else if (message.kind() == EgonColaRoutingProfileBO.TableKindEnum.TECHNICAL_GROUP
                && Set.copyOf(message.tenantSlotMap().values()).equals(primaries.keySet())) {
            slots = message.tenantSlotMap();
        } else if (message.kind() == EgonColaRoutingProfileBO.TableKindEnum.TENANT_LEGACY) {
            List<EgonColaPhysicalTargetBO> nodes = message.actualNodes().get(new PartitionKeyBO(0, 0));
            if (nodes == null || nodes.isEmpty()) {
                throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
            }
            Map<Integer, String> bySlot = new TreeMap<>();
            for (int index = 0; index < nodes.size(); index++) {
                EgonColaPhysicalTargetBO node = nodes.get(index);
                if (!primaries.containsKey(node.group()) || !OUTBOX_SCHEMA.equals(node.schema())) {
                    throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_MISMATCH");
                }
                bySlot.put(index, node.group());
            }
            if (topology.profiles().containsKey(OutboxShardRouting.QUEUE_MEMBER_TABLE)
                    || topology.profiles().containsKey(OutboxShardRouting.QUEUE_LEASE_TABLE)) {
                OutboxShardRouting.requireQueueProfiles(topology.profiles());
            }
            return Map.copyOf(bySlot);
        } else {
            throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_REQUIRED");
        }
        List<EgonColaPhysicalTargetBO> messageNodes = message.actualNodes().get(new PartitionKeyBO(0, 0));
        if (messageNodes == null || messageNodes.size() != slots.size()
                || messageNodes.stream().anyMatch(node -> !slots.containsValue(node.group())
                        || !OUTBOX_SCHEMA.equals(node.schema()) || !REQUIRED_TABLES.getFirst().equals(node.table()))) {
            throw new IllegalStateException("OUTBOX_SHARD_TOPOLOGY_MISMATCH");
        }
        for (String table : REQUIRED_TABLES.subList(1, REQUIRED_TABLES.size())) {
            EgonColaRoutingProfileBO profile = topology.profiles().get(table);
            if (profile == null || profile.kind() != EgonColaRoutingProfileBO.TableKindEnum.SINGLE
                    || profile.actualNodes().size() != 1) {
                throw new IllegalStateException("OUTBOX_SINGLE_NODE_REQUIRED: " + table);
            }
            List<EgonColaPhysicalTargetBO> nodes = profile.actualNodes().get(new PartitionKeyBO(0, 0));
            if (nodes == null || nodes.size() != 1) {
                throw new IllegalStateException("OUTBOX_SINGLE_NODE_REQUIRED: " + table);
            }
            EgonColaPhysicalTargetBO node = nodes.getFirst();
            if (!slots.get(0).equals(node.group()) || !OUTBOX_SCHEMA.equals(node.schema()) || !table.equals(node.table())) {
                throw new IllegalStateException("OUTBOX_SINGLE_NODE_MISMATCH: " + table);
            }
        }
        OutboxShardRouting.requireQueueProfiles(topology.profiles());
        return slots;
    }

    private EgonColaDdlManifestBO loadManifest() {
        String resourcePath = "classpath*:" + storageProperties.getManifestResource();
        try {
            var matches = resources.getResources(resourcePath);
            if (matches.length != 1) {
                throw new IllegalStateException("OUTBOX_DDL_MANIFEST_RESOURCE_AMBIGUOUS");
            }
            try (var input = matches[0].getInputStream()) {
                EgonColaDdlManifestBO manifest = objectMapper.readValue(input, EgonColaDdlManifestBO.class);
                validationUtils.validate(manifest);
                if (!"component-outbox".equals(manifest.family())) {
                    throw new IllegalStateException("OUTBOX_DDL_MANIFEST_FAMILY_INVALID");
                }
                return manifest;
            }
        } catch (IOException failure) {
            throw new IllegalStateException("OUTBOX_DDL_MANIFEST_UNREADABLE", failure);
        }
    }

    private void validateRunnerResults(List<EgonColaDdlResult> results, EgonColaDdlManifestBO manifest,
                                       Map<String, PhysicalDataSourceProperties> primaries) {
        List<String> aliases = primaries.values().stream().map(PhysicalDataSourceProperties::name).sorted().toList();
        if (results == null || results.size() != manifest.scripts().size() * aliases.size()) {
            throw new IllegalStateException("OUTBOX_DDL_MANIFEST_INCOMPLETE");
        }
        for (int index = 0; index < results.size(); index++) {
            EgonColaDdlResult result = validationUtils.validate(results.get(index));
            EgonColaDdlManifestBO.ScriptBO script = manifest.scripts().get(index % manifest.scripts().size());
            if (!aliases.get(index / manifest.scripts().size()).equals(result.alias()) || !OUTBOX_SCHEMA.equals(result.schema())
                    || !script.version().equals(result.version()) || !script.sha256().equals(result.checksum())) {
                throw new IllegalStateException("OUTBOX_DDL_RESULT_MISMATCH");
            }
        }
    }

    private void validateShardContents(Map<String, DataSource> primarySources, Map<Integer, String> slots) {
        int queryTimeout = (int) Math.min(Integer.MAX_VALUE, Math.max(1, topologyReadyTimeout.toSeconds()));
        for (var shard : primarySources.entrySet()) {
            int expected = slots.entrySet().stream().filter(entry -> entry.getValue().equals(shard.getKey()))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
            try (Connection connection = shard.getValue().getConnection()) {
                connection.setReadOnly(true);
                connection.setAutoCommit(false);
                try (var statement = connection.prepareStatement("SELECT shard_slot, message_id, idempotency_key "
                        + "FROM egon_outbox.egon_cola_outbox_message")) {
                    statement.setQueryTimeout(queryTimeout);
                    statement.setFetchSize(512);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            int slot = rows.getInt(1);
                            boolean slotNull = rows.wasNull();
                            String messageId = rows.getString(2);
                            String key = rows.getString(3);
                            if (slotNull || slot != expected
                                    || OutboxShardIdentity.slotOf(messageId, slots) != expected
                                    || key != null && OutboxShardIdentity.slotOf(key, slots) != expected) {
                                throw new IllegalStateException("OUTBOX_SHARD_DATA_MISMATCH: " + shard.getKey());
                            }
                        }
                    }
                } finally {
                    connection.rollback();
                }
            } catch (SQLException | IllegalArgumentException failure) {
                throw new IllegalStateException("OUTBOX_SHARD_DATA_VALIDATION_FAILED: " + shard.getKey(), failure);
            }
        }
    }

    private void initializeTenantShardedTables(Map<String, DataSource> primarySources,
                                               TopologyBO topology,
                                               List<EgonColaPhysicalTargetBO> messageNodes) {
        for (EgonColaPhysicalTargetBO node : messageNodes) {
            DataSource ds = primarySources.get(node.group());
            String table = node.table();
            String ddl = "CREATE SCHEMA IF NOT EXISTS egon_outbox; "
                    + "CREATE TABLE IF NOT EXISTS egon_outbox." + table + " ("
                    + "id bigint NOT NULL, shard_slot integer NOT NULL DEFAULT 0, "
                    + "message_id varchar(64) NOT NULL, idempotency_key varchar(256), "
                    + "message_fingerprint char(64) NOT NULL, channel varchar(64) NOT NULL, "
                    + "destination varchar(256) NOT NULL, payload text NOT NULL, "
                    + "content_type varchar(128) NOT NULL, schema_version varchar(32), "
                    + "headers_json text NOT NULL DEFAULT '{}', trace_id varchar(128), "
                    + "status varchar(32) NOT NULL, attempt_count integer NOT NULL DEFAULT 0, "
                    + "max_attempts integer NOT NULL, next_attempt_at timestamptz(6) NOT NULL, "
                    + "locked_by varchar(128), locked_until timestamptz(6), "
                    + "last_error_code varchar(64), last_error_message text, "
                    + "created_at timestamptz(6) NOT NULL, updated_at timestamptz(6) NOT NULL, "
                    + "completed_at timestamptz(6), tenant_id bigint NOT NULL, "
                    + "org_id bigint NOT NULL DEFAULT 0, dept_id bigint NOT NULL DEFAULT 0, "
                    + "create_user_id varchar(128) NOT NULL, create_time timestamptz(6) NOT NULL, "
                    + "update_user_id varchar(128) NOT NULL, update_time timestamptz(6) NOT NULL, "
                    + "deleted_at timestamp(6) without time zone, version bigint NOT NULL DEFAULT 0, "
                    + "CONSTRAINT pk_" + table + " PRIMARY KEY (id), "
                    + "CONSTRAINT ck_" + table + "_status CHECK (status IN ('PENDING', 'PROCESSING', 'RETRY_WAIT', 'SUCCEEDED', 'DEAD')), "
                    + "CONSTRAINT ck_" + table + "_attempt CHECK (attempt_count >= 0), "
                    + "CONSTRAINT ck_" + table + "_max_attempts CHECK (max_attempts >= 1), "
                    + "CONSTRAINT ck_" + table + "_tenant CHECK (tenant_id >= 0), "
                    + "CONSTRAINT ck_" + table + "_deleted CHECK (deleted_at IS NULL), "
                    + "CONSTRAINT ck_" + table + "_version CHECK (version >= 0), "
                    + "CONSTRAINT ck_" + table + "_slot CHECK (shard_slot >= 0)); "
                    + "CREATE UNIQUE INDEX IF NOT EXISTS uk_" + table + "_msg_id ON egon_outbox." + table + " (message_id); "
                    + "CREATE UNIQUE INDEX IF NOT EXISTS uk_" + table + "_idem_key ON egon_outbox." + table + " (idempotency_key) WHERE idempotency_key IS NOT NULL; "
                    + "CREATE INDEX IF NOT EXISTS idx_" + table + "_claim ON egon_outbox." + table + " (next_attempt_at, id) WHERE status IN ('PENDING', 'RETRY_WAIT'); "
                    + "CREATE INDEX IF NOT EXISTS idx_" + table + "_reclaim ON egon_outbox." + table + " (locked_until, id) WHERE status = 'PROCESSING'; "
                    + "CREATE INDEX IF NOT EXISTS idx_" + table + "_cleanup ON egon_outbox." + table + " (completed_at, id) WHERE status = 'SUCCEEDED';";
            executeRawDdl(ds, ddl);
        }
        for (String coordTable : List.of(OutboxShardRouting.QUEUE_MEMBER_TABLE, OutboxShardRouting.QUEUE_LEASE_TABLE)) {
            EgonColaRoutingProfileBO coordProfile = topology.profiles().get(coordTable);
            if (coordProfile != null && coordProfile.kind() == EgonColaRoutingProfileBO.TableKindEnum.SINGLE) {
                EgonColaPhysicalTargetBO node = coordProfile.actualNodes().get(new PartitionKeyBO(0, 0)).getFirst();
                DataSource ds = primarySources.get(node.group());
                if (OutboxShardRouting.QUEUE_MEMBER_TABLE.equals(coordTable)) {
                    executeRawDdl(ds, "CREATE SCHEMA IF NOT EXISTS egon_outbox; "
                            + "CREATE TABLE IF NOT EXISTS egon_outbox.egon_cola_outbox_queue_member ("
                            + "id bigint NOT NULL, shard_slot integer NOT NULL DEFAULT 0 CHECK (shard_slot >= 0), "
                            + "instance_id varchar(128) NOT NULL, capabilities_json text NOT NULL CHECK (octet_length(capabilities_json) <= 32768), "
                            + "last_seen_at timestamptz(6) NOT NULL, expires_at timestamptz(6) NOT NULL, "
                            + "tenant_id bigint NOT NULL DEFAULT 0 CHECK (tenant_id = 0), "
                            + "org_id bigint NOT NULL DEFAULT 0, dept_id bigint NOT NULL DEFAULT 0, "
                            + "create_user_id varchar(128) NOT NULL, create_time timestamptz(6) NOT NULL, "
                            + "update_user_id varchar(128) NOT NULL, update_time timestamptz(6) NOT NULL, "
                            + "deleted_at timestamp(6) without time zone CHECK (deleted_at IS NULL), "
                            + "version bigint NOT NULL DEFAULT 0 CHECK (version >= 0), "
                            + "CONSTRAINT pk_outbox_queue_member PRIMARY KEY (id), "
                            + "CONSTRAINT uk_outbox_queue_member_slot_instance UNIQUE (shard_slot, instance_id), "
                            + "CONSTRAINT ck_outbox_queue_member_expiry CHECK (expires_at >= last_seen_at));");
                } else {
                    executeRawDdl(ds, "CREATE SCHEMA IF NOT EXISTS egon_outbox; "
                            + "CREATE TABLE IF NOT EXISTS egon_outbox.egon_cola_outbox_queue_lease ("
                            + "id bigint NOT NULL, shard_slot integer NOT NULL DEFAULT 0 CHECK (shard_slot >= 0), "
                            + "channel varchar(64) NOT NULL, owner_instance_id varchar(128) NOT NULL, "
                            + "epoch bigint NOT NULL CHECK (epoch > 0), expires_at timestamptz(6) NOT NULL, "
                            + "tenant_id bigint NOT NULL DEFAULT 0 CHECK (tenant_id = 0), "
                            + "org_id bigint NOT NULL DEFAULT 0, dept_id bigint NOT NULL DEFAULT 0, "
                            + "create_user_id varchar(128) NOT NULL, create_time timestamptz(6) NOT NULL, "
                            + "update_user_id varchar(128) NOT NULL, update_time timestamptz(6) NOT NULL, "
                            + "deleted_at timestamp(6) without time zone CHECK (deleted_at IS NULL), "
                            + "version bigint NOT NULL DEFAULT 0 CHECK (version >= 0), "
                            + "CONSTRAINT pk_outbox_queue_lease PRIMARY KEY (id), "
                            + "CONSTRAINT uk_outbox_queue_lease_slot_channel UNIQUE (shard_slot, channel));");
                }
            }
        }
    }

    private static void executeRawDdl(DataSource ds, String sql) {
        try (Connection conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException("OUTBOX_TENANT_SHARD_DDL_FAILED", failure);
        }
    }

    private record ReadinessBO(Map<String, DataSource> primaryDataSources,
                               String routeFingerprint,
                               List<EgonColaPhysicalTargetBO> tenantShardedNodes) {
    }

    private static final class SchemaScopedDataSource extends AbstractDataSource {

        private final DataSource delegate;
        private final String schema;

        private SchemaScopedDataSource(DataSource delegate, String schema) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.schema = Objects.requireNonNull(schema, "schema");
        }

        @Override
        public Connection getConnection() throws SQLException {
            return scope(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return scope(delegate.getConnection(username, password));
        }

        private Connection scope(Connection connection) throws SQLException {
            String originalSchema;
            try {
                originalSchema = connection.getSchema();
                if (originalSchema == null || originalSchema.isBlank()) {
                    throw new SQLException("OUTBOX_DDL_ORIGINAL_SCHEMA_UNKNOWN");
                }
                connection.setSchema(schema);
            } catch (SQLException failure) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }

            AtomicBoolean closed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, arguments) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return switch (method.getName()) {
                                case "toString" -> "OutboxSchemaScopedConnection[" + schema + ']';
                                case "hashCode" -> System.identityHashCode(proxy);
                                case "equals" -> proxy == arguments[0];
                                default -> throw new UnsupportedOperationException(method.getName());
                            };
                        }
                        if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                            closeScoped(connection, originalSchema, closed);
                            return null;
                        }
                        if ("unwrap".equals(method.getName()) && method.getParameterCount() == 1) {
                            Class<?> type = (Class<?>) arguments[0];
                            if (type.isInstance(proxy)) {
                                return proxy;
                            }
                            throw new SQLException("OUTBOX_DDL_CONNECTION_UNWRAP_UNSUPPORTED");
                        }
                        if ("isWrapperFor".equals(method.getName()) && method.getParameterCount() == 1) {
                            return ((Class<?>) arguments[0]).isInstance(proxy);
                        }
                        try {
                            return method.invoke(connection, arguments);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }

        private static void closeScoped(Connection connection, String originalSchema, AtomicBoolean closed)
                throws SQLException {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            SQLException failure = null;
            try {
                if (!connection.isClosed()) {
                    connection.setSchema(originalSchema);
                }
            } catch (SQLException restoreFailure) {
                failure = restoreFailure;
            }
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
