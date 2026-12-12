package top.egon.cola.component.common.mybatis.datascope;

import org.slf4j.MDC;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Thread-scoped static entry point for {@code EgonModel} actor org/dept snapshot and DataScope predicates.
 *
 * <p>Uses stack-restoring {@link ScopeToken} closures so pooled worker threads never retain stale scopes.
 * Write actions always satisfy {@code ActionScope <= QueryScope} by enforcing both {@code queryScope}
 * and {@code actionScope} together.</p>
 */
public final class EgonColaDataScopeContext {

    public static final String DEFAULT_ORG_ID_MDC_KEY = "orgId";
    public static final String DEFAULT_DEPT_ID_MDC_KEY = "deptId";

    private static volatile String orgIdMdcKey = DEFAULT_ORG_ID_MDC_KEY;
    private static volatile String deptIdMdcKey = DEFAULT_DEPT_ID_MDC_KEY;

    private static final ThreadLocal<Snapshot> CURRENT = new ThreadLocal<>();

    private EgonColaDataScopeContext() {
    }

    public static void initialize(String configuredOrgIdMdcKey, String configuredDeptIdMdcKey) {
        if (configuredOrgIdMdcKey == null || configuredOrgIdMdcKey.isBlank()) {
            throw new IllegalArgumentException("orgIdMdcKey must not be blank");
        }
        if (configuredDeptIdMdcKey == null || configuredDeptIdMdcKey.isBlank()) {
            throw new IllegalArgumentException("deptIdMdcKey must not be blank");
        }
        orgIdMdcKey = configuredOrgIdMdcKey.trim();
        deptIdMdcKey = configuredDeptIdMdcKey.trim();
    }

    /** Opens a symmetric query + action data scope with explicit actor org/dept snapshot for new rows. */
    public static ScopeToken open(Long actorOrgId, Long actorDeptId, EgonColaCompiledDataScope scope) {
        Objects.requireNonNull(scope, "scope must not be null");
        return open(actorOrgId, actorDeptId, scope, scope);
    }

    /** Opens a symmetric query + action data scope using MDC (or {@code 0L}) for actor org/dept snapshot. */
    public static ScopeToken open(EgonColaCompiledDataScope scope) {
        Objects.requireNonNull(scope, "scope must not be null");
        return open(null, null, scope, scope);
    }

    /**
     * Opens a request/operation data scope where reads apply {@code queryScope} and writes enforce
     * {@code queryScope AND actionScope} (guaranteeing {@code ActionScope <= QueryScope}).
     */
    public static ScopeToken open(Long actorOrgId,
                                  Long actorDeptId,
                                  EgonColaCompiledDataScope queryScope,
                                  EgonColaCompiledDataScope actionScope) {
        Objects.requireNonNull(queryScope, "queryScope must not be null");
        EgonColaCompiledDataScope effectiveAction = actionScope == null ? queryScope : actionScope;
        return push(new Snapshot(actorOrgId, actorDeptId, queryScope, effectiveAction, false));
    }

    /** Temporarily suspends business DataScope predicates while preserving tenant isolation. */
    public static ScopeToken openUnscoped() {
        Snapshot existing = CURRENT.get();
        Long actorOrg = existing == null ? null : existing.actorOrgId();
        Long actorDept = existing == null ? null : existing.actorDeptId();
        return push(new Snapshot(actorOrg, actorDept, null, null, true));
    }

    public static <T> T executeUnscoped(Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        try (ScopeToken ignored = openUnscoped()) {
            return action.get();
        }
    }

    public static Snapshot current() {
        return CURRENT.get();
    }

    public static boolean isUnscoped() {
        Snapshot snapshot = CURRENT.get();
        return snapshot != null && snapshot.unscoped();
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** Resolves actor {@code orgId} for {@code INSERT} fill: bound context first, then MDC, else {@code 0L}. */
    public static Long currentOrgIdOrDefault() {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null && snapshot.actorOrgId() != null) {
            return snapshot.actorOrgId();
        }
        return parseMdcLongOrDefault(orgIdMdcKey, "ORG_CONTEXT_MALFORMED");
    }

    /** Resolves actor {@code deptId} for {@code INSERT} fill: bound context first, then MDC, else {@code 0L}. */
    public static Long currentDeptIdOrDefault() {
        Snapshot snapshot = CURRENT.get();
        if (snapshot != null && snapshot.actorDeptId() != null) {
            return snapshot.actorDeptId();
        }
        return parseMdcLongOrDefault(deptIdMdcKey, "DEPT_CONTEXT_MALFORMED");
    }

    /** Checks whether an {@code INSERT} with resolved {@code (orgId, deptId, createUserId)} is permitted. */
    public static void assertWriteAllowed(Long orgId, Long deptId, String createUserId) {
        Snapshot snapshot = CURRENT.get();
        if (snapshot == null || snapshot.unscoped()) {
            return;
        }
        boolean allowedByQuery = snapshot.queryScope().allowsRow(orgId, deptId, createUserId);
        boolean allowedByAction = snapshot.actionScope().allowsRow(orgId, deptId, createUserId);
        if (!allowedByQuery || !allowedByAction) {
            throw new IllegalStateException("DATA_SCOPE_WRITE_FORBIDDEN");
        }
    }

    private static ScopeToken push(Snapshot next) {
        Snapshot previous = CURRENT.get();
        CURRENT.set(next);
        return new ScopeToken(previous, next);
    }

    private static Long parseMdcLongOrDefault(String key, String malformedCode) {
        String raw = MDC.get(key);
        if (raw == null) {
            return 0L;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        try {
            return Long.valueOf(trimmed);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException(malformedCode, exception);
        }
    }

    public record Snapshot(
            Long actorOrgId,
            Long actorDeptId,
            EgonColaCompiledDataScope queryScope,
            EgonColaCompiledDataScope actionScope,
            boolean unscoped) {
    }

    public static final class ScopeToken implements AutoCloseable {

        private final Snapshot previous;
        private final Snapshot active;
        private boolean closed;

        private ScopeToken(Snapshot previous, Snapshot active) {
            this.previous = previous;
            this.active = active;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (CURRENT.get() != active) {
                CURRENT.remove();
                throw new IllegalStateException("DATA_SCOPE_TOKEN_CLOSE_ORDER_INVALID");
            }
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
