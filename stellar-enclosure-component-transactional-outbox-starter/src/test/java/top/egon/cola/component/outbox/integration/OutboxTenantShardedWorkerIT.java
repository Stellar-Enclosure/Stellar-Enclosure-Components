package top.egon.cola.component.outbox.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.common.id.snowflake.SnowflakeIdGenerator;
import top.egon.cola.component.common.mybatis.extension.EgonColaTechnicalTenantScope;
import top.egon.cola.component.common.mybatis.handler.EgonColaMetaObjectHandler;
import top.egon.cola.component.common.mybatis.interceptor.EgonColaModelValidationInterceptor;
import top.egon.cola.component.common.mybatis.sharding.EgonColaShardingProperties;
import top.egon.cola.component.common.mybatis.sharding.strategy.EgonColaStandardTenantIdShardingStrategy;
import top.egon.cola.component.outbox.autoconfigure.OutboxMpStorageProperties;
import top.egon.cola.component.outbox.autoconfigure.OutboxStateMachineProperties;
import top.egon.cola.component.outbox.persistence.OutboxShardRouting;
import top.egon.cola.component.outbox.persistence.OutboxSchemaMetadataValidator;
import top.egon.cola.component.outbox.persistence.converter.OutboxHeadersConverter;
import top.egon.cola.component.outbox.persistence.converter.OutboxMessageConverterImpl;
import top.egon.cola.component.outbox.persistence.repository.OutboxMessageRepository;
import top.egon.cola.component.outbox.statemachine.OutboxLifecycleStateMachineFactory;
import top.egon.cola.component.outbox.statemachine.OutboxLifecycleService;
import top.egon.cola.component.outbox.statemachine.StateMachineExecutionService;
import top.egon.cola.component.outbox.store.MybatisPlusOutboxStore;
import top.egon.cola.component.outbox.validation.OutboxMessageValidator;
import top.egon.cola.component.outbox.persistence.OutboxTechnicalContextExecutor;
import top.egon.cola.component.outbox.persistence.OutboxShardContext;
import top.egon.cola.component.outbox.persistence.dao.OutboxMessageDAO;
import top.egon.cola.component.outbox.persistence.po.OutboxMessagePO;
import top.egon.cola.component.outbox.store.OutboxStore;
import top.egon.cola.component.outbox.store.OutboxStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The real worker, Mapper XML, model interceptor, and PostgreSQL row locks/CAS over two
 * PostgreSQL slot partitions. The native partition fixture isolates the worker behavior
 * from ShardingSphere topology bootstrap and still exercises the tenant-sharded routing contract.
 */
class OutboxTenantShardedWorkerIT {
    private static ValidatorFactory validationFactory;
    private static JdbcTemplate physical;
    private static final EgonColaMybatisPlusProperties PROPERTIES = new EgonColaMybatisPlusProperties();
    private static OutboxStore store;
    private static OutboxMessageDAO mapper;
    private static OutboxTechnicalContextExecutor technical;

    @BeforeAll
    static void start() throws Exception {
        String url = System.getProperty("egon.outbox.test.postgres.url");
        if (url == null) {
            throw new IllegalStateException("Tenant-sharded worker IT requires an owned loopback outbox_it_ database");
        }
        var source = PostgresqlOutboxTestSupport.localDataSource(url);
        physical = new JdbcTemplate(source);
        assertThat(physical.queryForObject("SELECT current_setting('server_version_num')::integer", Integer.class))
                .isEqualTo(180003);
        assertThat(physical.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='egon_outbox'", Integer.class))
                .isZero();
        physical.execute("CREATE SCHEMA egon_outbox");
        physical.execute("""
                CREATE TABLE egon_outbox.egon_cola_outbox_message (
                    id bigint NOT NULL, shard_slot integer NOT NULL,
                    tenant_id bigint NOT NULL CHECK (tenant_id >= 0),
                    org_id bigint NOT NULL, dept_id bigint NOT NULL,
                    create_user_id varchar(128) NOT NULL, create_time timestamptz NOT NULL,
                    update_user_id varchar(128) NOT NULL, update_time timestamptz NOT NULL,
                    deleted_at timestamp, version bigint NOT NULL,
                    message_id varchar(64) NOT NULL, idempotency_key varchar(256),
                    message_fingerprint char(64) NOT NULL, channel varchar(64) NOT NULL, destination varchar(256) NOT NULL,
                    payload text NOT NULL, content_type varchar(128) NOT NULL, schema_version varchar(32),
                    headers_json text NOT NULL, trace_id varchar(128), status varchar(32) NOT NULL,
                    attempt_count integer NOT NULL, max_attempts integer NOT NULL, next_attempt_at timestamptz NOT NULL,
                    locked_by varchar(128), locked_until timestamptz, last_error_code varchar(64),
                    last_error_message text, created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL,
                    completed_at timestamptz,
                    PRIMARY KEY (shard_slot, id),
                    UNIQUE (shard_slot, message_id), UNIQUE (shard_slot, idempotency_key)
                ) PARTITION BY LIST (shard_slot)
                """);
        for (int slot = 0; slot < 2; slot++) {
            physical.execute("CREATE TABLE egon_outbox.egon_cola_outbox_message_t" + slot
                    + " PARTITION OF egon_outbox.egon_cola_outbox_message FOR VALUES IN (" + slot + ")");
        }
        validationFactory = Validation.buildDefaultValidatorFactory();
        var validator = validationFactory.getValidator();
        var validation = new ValidationUtils(validator);
        GlobalConfig global = new GlobalConfig();
        global.setDbConfig(new GlobalConfig.DbConfig());
        global.setMetaObjectHandler(new EgonColaMetaObjectHandler(
                () -> MDC.get(PROPERTIES.getAudit().getUserIdMdcKey()), Clock.systemUTC()));
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(new MybatisConfiguration());
        factory.setGlobalConfig(global);
        factory.setPlugins(new EgonColaModelValidationInterceptor(validator, PROPERTIES));
        factory.setMapperLocations(new ClassPathResource("mapper/outbox/OutboxMessageMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OutboxMessageDAO.class);
        technical = new OutboxTechnicalContextExecutor(PROPERTIES);
        var sourceProperties = List.of(new EgonColaShardingProperties.PhysicalDataSourceProperties(
                "primary", "primary", EgonColaShardingProperties.DataSourceRoleEnum.PRIMARY,
                "org.postgresql.Driver", url, System.getProperty("user.name"), ""));
        var sharding = EgonColaShardingProperties.builder().mode(EgonColaShardingProperties.ModeEnum.SHARDING)
                .configStyle(EgonColaShardingProperties.ConfigStyleEnum.STRATEGY).dataSources(sourceProperties).build();
        var table = new EgonColaShardingProperties.TableProperties(
                "STANDARD_TENANT_ID", null, null, List.of("tenant_id", "shard_slot"), null,
                "egon_outbox", List.of("primary"), 2, null, null, null);
        var profile = new EgonColaStandardTenantIdShardingStrategy()
                .toRoutingProfile("egon_cola_outbox_message", table, sourceProperties);
        var routing = new OutboxShardRouting(source, sharding, Map.of("egon_cola_outbox_message", profile));
        assertThat(routing.isTenantSharded()).isTrue();
        var json = new ObjectMapper();
        var messageValidator = new OutboxMessageValidator(json, 1024 * 1024, 100, 16384, validation);
        var lifecycle = new OutboxLifecycleService(new OutboxLifecycleStateMachineFactory(),
                new StateMachineExecutionService(validation), OutboxStateMachineProperties.builder()
                        .executionTimeout(Duration.ofSeconds(1)).claimEvaluationTimeout(Duration.ofSeconds(2)).build(),
                validation);
        SnowflakeIdGenerator.initialize(733L, Duration.ofMillis(5));
        store = new MybatisPlusOutboxStore(new OutboxMessageRepository(mapper, PROPERTIES),
                new OutboxMessageConverterImpl(new OutboxHeadersConverter(json, messageValidator)),
                technical, lifecycle, new TransactionTemplate(new DataSourceTransactionManager(source)),
                mock(OutboxSchemaMetadataValidator.class), Clock.systemUTC(), new OutboxMpStorageProperties(), routing);
    }

    @AfterAll
    static void close() {
        if (validationFactory != null) {
            validationFactory.close();
        }
    }

    @Test
    void businessTenantRowsAreClaimedAndAcknowledgedWithoutChangingTheirOwnership() {
        String tenantKey = PROPERTIES.getTenantId().getMdcKey();
        String auditKey = PROPERTIES.getAudit().getUserIdMdcKey();
        Map<String, String> previous = MDC.getCopyOfContextMap();
        try {
            MDC.put(auditKey, "business-auditor");
            MDC.put(tenantKey, "91");
            store.enqueue(PostgresqlOutboxTestSupport.newRecord("tenant-91"));
            store.enqueue(PostgresqlOutboxTestSupport.newRecord("tenant-91"));
            MDC.put(tenantKey, "92");
            store.enqueue(PostgresqlOutboxTestSupport.newRecord("tenant-92"));
            MDC.put(tenantKey, "0");
            store.enqueue(PostgresqlOutboxTestSupport.newRecord("tenant-zero"));
            MDC.put(tenantKey, "93");
            var fixedZeroRows = OutboxShardContext.withSlot(0, true,
                    () -> technical.execute(() -> mapper.selectDueCandidates(10)));
            assertThat(fixedZeroRows).extracting(OutboxMessagePO::getTenantId)
                    .containsExactly(0L);
            var ownRows = OutboxShardContext.withSlot(0, false, () -> technical.executeForTenant(92,
                    () -> mapper.selectReplicaByMessageId("tenant-92")));
            assertThat(ownRows).extracting(OutboxMessagePO::getTenantId)
                    .containsExactly(92L);
            var claimed = store.claimDue(List.of("test"), 10, "worker", Duration.ofSeconds(60));
            assertThat(claimed).hasSize(3);
            for (var record : claimed) {
                assertThat(record.status()).isEqualTo(OutboxStatus.PROCESSING);
                assertThat(record.attemptCount()).isEqualTo(1);
                assertThat(store.markSucceeded(record.id(), "unrelated-worker", record.shardSlot())).isFalse();
                assertThat(store.markSucceeded(record.id(), "worker", record.shardSlot())).isTrue();
                assertThat(store.markSucceeded(record.id(), "worker", record.shardSlot())).isFalse();
            }
            assertThat(MDC.get(tenantKey)).isEqualTo("93");
            assertThat(MDC.get(auditKey)).isEqualTo("business-auditor");
            assertThat(EgonColaTechnicalTenantScope.isActive()).isFalse();
            assertThat(OutboxShardContext.isActive()).isFalse();
            assertThat(physical.queryForList("""
                    SELECT tenant_id, status, attempt_count, version FROM egon_outbox.egon_cola_outbox_message_t0
                    UNION ALL SELECT tenant_id, status, attempt_count, version FROM egon_outbox.egon_cola_outbox_message_t1
                    ORDER BY tenant_id
                    """)).containsExactly(
                    Map.of("tenant_id", 0L, "status", "SUCCEEDED", "attempt_count", 1, "version", 2L),
                    Map.of("tenant_id", 91L, "status", "SUCCEEDED", "attempt_count", 1, "version", 2L),
                    Map.of("tenant_id", 92L, "status", "SUCCEEDED", "attempt_count", 1, "version", 2L));
            assertThatThrownBy(() -> OutboxShardContext.withSlot(1, false, () -> mapper.selectSafeRow(1L)))
                    .hasRootCauseMessage("TECHNICAL_TENANT_SCOPE_REQUIRED");
            assertThatThrownBy(() -> OutboxShardContext.withSlot(1, false,
                    () -> technical.executeForTenant(93, () -> mapper.selectReplicaByMessageId("tenant-91"))))
                    .hasRootCauseMessage("TENANT_CONTEXT_MISMATCH");
            assertThatThrownBy(() -> OutboxShardContext.withSlot(1, false,
                    () -> technical.execute(() -> mapper.selectReplicaByMessageId("tenant-91"))))
                    .hasRootCauseMessage("TENANT_CONTEXT_MISMATCH");
            assertThat(MDC.get(tenantKey)).isEqualTo("93");
            assertThat(MDC.get(auditKey)).isEqualTo("business-auditor");
            assertThat(EgonColaTechnicalTenantScope.isActive()).isFalse();
            assertThat(OutboxShardContext.isActive()).isFalse();
        } finally {
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }
}
