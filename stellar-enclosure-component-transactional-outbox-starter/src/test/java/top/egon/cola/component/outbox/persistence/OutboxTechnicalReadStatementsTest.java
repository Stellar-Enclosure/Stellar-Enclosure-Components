package top.egon.cola.component.outbox.persistence;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.common.mybatis.extension.EgonColaExplicitTenantScopeMapper;
import top.egon.cola.component.outbox.persistence.dao.OutboxMessageDAO;
import top.egon.cola.component.outbox.persistence.dao.OutboxQueueLeaseDAO;
import top.egon.cola.component.outbox.persistence.dao.OutboxQueueMemberDAO;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxTechnicalReadStatementsTest {
    @Test
    void onlyWorkerLifecycleReadsMayLoadBusinessTenantRows() throws Exception {
        var marker = OutboxMessageDAO.class.getDeclaredAnnotation(EgonColaExplicitTenantScopeMapper.class);
        assertThat(marker.technicalReadStatements()).containsExactlyInAnyOrder(
                "selectDueCandidates", "selectDueCandidatesByChannels",
                "selectByMessageIdsCandidates", "selectByMessageIdsCandidatesByChannels",
                "selectProcessingForUpdate", "selectExpiredSucceededCandidates", "selectExhaustedCandidates",
                "selectSafeDue", "selectSafeExpired", "selectSafeRow");
        for (Class<?> fixedZero : List.of(OutboxQueueLeaseDAO.class, OutboxQueueMemberDAO.class)) {
            var fixedZeroScope = fixedZero.getDeclaredAnnotation(EgonColaExplicitTenantScopeMapper.class);
            assertThat(fixedZeroScope.allowPositiveTenant()).isFalse();
            assertThat(fixedZeroScope.technicalReadStatements()).isEmpty();
        }

        Configuration configuration = new Configuration();
        configuration.addMapper(OutboxMessageDAO.class);
        String resource = "mapper/outbox/OutboxMessageMapper.xml";
        try (var xml = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertThat(xml).isNotNull();
            new XMLMapperBuilder(xml, configuration, resource, configuration.getSqlFragments()).parse();
        }
        Map<String, Object> args = Map.of(
                "id", 1L, "owner", "worker", "messageIds", List.of("message"),
                "channels", List.of("channel"), "channel", "channel",
                "limit", 10, "retentionMillis", 1_000L, "cooldownMillis", 1_000L);
        for (String name : marker.technicalReadStatements()) {
            var statement = configuration.getMappedStatement(OutboxMessageDAO.class.getName() + '.' + name);
            assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.SELECT);
            String tenantSharded = OutboxShardContext.withSlot(1, false, () -> statement.getBoundSql(args).getSql());
            String fixedZero = OutboxShardContext.withSlot(0, true, () -> statement.getBoundSql(args).getSql());
            assertThat(tenantSharded).contains("FROM egon_outbox.egon_cola_outbox_message", "shard_slot = ?")
                    .doesNotContain("tenant_id = 0");
            assertThat(fixedZero).contains("shard_slot = ?", "tenant_id = 0");
        }
    }
}
