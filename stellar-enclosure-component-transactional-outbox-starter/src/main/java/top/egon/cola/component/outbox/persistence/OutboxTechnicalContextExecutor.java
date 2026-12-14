package top.egon.cola.component.outbox.persistence;

import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.mybatis.extension.EgonColaTechnicalTenantScope;
import top.egon.cola.component.outbox.persistence.dao.OutboxMessageDAO;
import top.egon.cola.component.outbox.persistence.dao.OutboxQueueLeaseDAO;
import top.egon.cola.component.outbox.persistence.dao.OutboxQueueMemberDAO;

import java.util.function.Supplier;

/** Applies the framework owner and actor only while synchronous MP operations validate and execute. */
@Slf4j
@Validated
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class OutboxTechnicalContextExecutor {

    private static final String TECHNICAL_TENANT_ID = "0";
    private static final String TECHNICAL_USER_ID = "system:outbox";
    private static final String MIGRATION_USER_ID = "system:outbox:migration";

    @Qualifier("egon.cola.component.mybatis-plus-top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties")
    private final EgonColaMybatisPlusProperties properties;

    public long currentContextTenantId() {
        String raw = MDC.get(properties.getTenantId().getMdcKey());
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return Math.max(0L, parsed);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public <T> T execute(@NotNull Supplier<T> action) {
        return executeWithTenantAndUser(OutboxMessageDAO.class, TECHNICAL_TENANT_ID, TECHNICAL_USER_ID, action);
    }

    public <T> T executeForTenant(long tenantId, @NotNull Supplier<T> action) {
        String tenantValue = tenantId > 0 ? Long.toString(tenantId) : TECHNICAL_TENANT_ID;
        return executeWithTenantAndUser(OutboxMessageDAO.class, tenantValue, TECHNICAL_USER_ID, action);
    }

    public <T> T executeMigration(@NotNull Supplier<T> action) {
        return executeWithTenantAndUser(OutboxMessageDAO.class, TECHNICAL_TENANT_ID, MIGRATION_USER_ID, action);
    }

    public <T> T executeMember(@NotNull Supplier<T> action) {
        return executeWithTenantAndUser(OutboxQueueMemberDAO.class, TECHNICAL_TENANT_ID, TECHNICAL_USER_ID, action);
    }

    public <T> T executeLease(@NotNull Supplier<T> action) {
        return executeWithTenantAndUser(OutboxQueueLeaseDAO.class, TECHNICAL_TENANT_ID, TECHNICAL_USER_ID, action);
    }

    private <T> T executeWithTenantAndUser(Class<?> mapper, String tenantIdValue, String userId, Supplier<T> action) {
        if (action == null) {
            throw new IllegalArgumentException("OUTBOX_TECHNICAL_ACTION_REQUIRED");
        }
        String tenantMdcKey = properties.getTenantId().getMdcKey();
        String userIdMdcKey = properties.getAudit().getUserIdMdcKey();
        if (tenantMdcKey.equals(userIdMdcKey)) {
            throw new IllegalStateException("OUTBOX_TECHNICAL_MDC_KEYS_MUST_DIFFER");
        }

        String previousTenantId = MDC.get(tenantMdcKey);
        String previousUserId = MDC.get(userIdMdcKey);
        try {
            MDC.put(tenantMdcKey, tenantIdValue);
            MDC.put(userIdMdcKey, userId);
            return EgonColaTechnicalTenantScope.execute(mapper, action);
        } finally {
            restore(userIdMdcKey, previousUserId);
            restore(tenantMdcKey, previousTenantId);
        }
    }

    private static void restore(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
