package top.egon.cola.component.common.mybatis.datascope;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable compiled data scope predicate for {@code EgonModel} persistence operations.
 *
 * <p>Supports {@code ALL}, {@code DENY}, and disjunctive filter predicates across {@code org_id},
 * {@code dept_id}, and {@code create_user_id} ({@code SELF}), including multi-role union.</p>
 */
public final class EgonColaCompiledDataScope {

    private static final EgonColaCompiledDataScope ALLOW_ALL =
            new EgonColaCompiledDataScope(true, false, Set.of(), Set.of(), Set.of());

    private static final EgonColaCompiledDataScope DENY_ALL =
            new EgonColaCompiledDataScope(false, true, Set.of(), Set.of(), Set.of());

    private final boolean allowAll;
    private final boolean denyAll;
    private final Set<Long> orgIds;
    private final Set<Long> deptIds;
    private final Set<String> selfUserIds;

    private EgonColaCompiledDataScope(boolean allowAll,
                                      boolean denyAll,
                                      Set<Long> orgIds,
                                      Set<Long> deptIds,
                                      Set<String> selfUserIds) {
        this.allowAll = allowAll;
        this.denyAll = denyAll;
        this.orgIds = orgIds;
        this.deptIds = deptIds;
        this.selfUserIds = selfUserIds;
    }

    public static EgonColaCompiledDataScope all() {
        return ALLOW_ALL;
    }

    public static EgonColaCompiledDataScope deny() {
        return DENY_ALL;
    }

    /** Builds an {@code org_id} scope for {@code ORG}, {@code ORG_AND_SUB}, or resolved {@code REGION -> orgIds}. */
    public static EgonColaCompiledDataScope ofOrgIds(Collection<Long> orgIds) {
        return custom(orgIds, Set.of(), Set.of());
    }

    /** Builds a {@code dept_id} scope for {@code DEPT} or {@code DEPT_AND_SUB}. */
    public static EgonColaCompiledDataScope ofDeptIds(Collection<Long> deptIds) {
        return custom(Set.of(), deptIds, Set.of());
    }

    /** Builds an owner-only {@code SELF} scope bound to {@code create_user_id}. */
    public static EgonColaCompiledDataScope ofSelf(String userId) {
        if (userId == null || userId.isBlank()) {
            return DENY_ALL;
        }
        return custom(Set.of(), Set.of(), List.of(userId));
    }

    /** Builds a composite custom scope across orgs, depts, and optional self user ID. */
    public static EgonColaCompiledDataScope custom(Collection<Long> orgIds,
                                                   Collection<Long> deptIds,
                                                   String selfUserId) {
        List<String> users = (selfUserId == null || selfUserId.isBlank()) ? List.of() : List.of(selfUserId);
        return custom(orgIds, deptIds, users);
    }

    public static EgonColaCompiledDataScope custom(Collection<Long> orgIds,
                                                   Collection<Long> deptIds,
                                                   Collection<String> selfUserIds) {
        Set<Long> normalizedOrgs = normalizeIds(orgIds, "DATA_SCOPE_ORG_ID_NULL");
        Set<Long> normalizedDepts = normalizeIds(deptIds, "DATA_SCOPE_DEPT_ID_NULL");
        Set<String> normalizedUsers = normalizeUsers(selfUserIds);
        if (normalizedOrgs.isEmpty() && normalizedDepts.isEmpty() && normalizedUsers.isEmpty()) {
            return DENY_ALL;
        }
        return new EgonColaCompiledDataScope(false, false, normalizedOrgs, normalizedDepts, normalizedUsers);
    }

    /** Unions multiple role data scopes under RBAC3 least-restrictive union semantics. */
    public static EgonColaCompiledDataScope union(Collection<EgonColaCompiledDataScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return DENY_ALL;
        }
        Set<Long> orgs = new LinkedHashSet<>();
        Set<Long> depts = new LinkedHashSet<>();
        Set<String> users = new LinkedHashSet<>();
        for (EgonColaCompiledDataScope scope : scopes) {
            if (scope == null || scope.isDenyAll()) {
                continue;
            }
            if (scope.isAllowAll()) {
                return ALLOW_ALL;
            }
            orgs.addAll(scope.orgIds);
            depts.addAll(scope.deptIds);
            users.addAll(scope.selfUserIds);
        }
        if (orgs.isEmpty() && depts.isEmpty() && users.isEmpty()) {
            return DENY_ALL;
        }
        return new EgonColaCompiledDataScope(
                false,
                false,
                Collections.unmodifiableSet(orgs),
                Collections.unmodifiableSet(depts),
                Collections.unmodifiableSet(users));
    }

    public boolean isAllowAll() {
        return allowAll;
    }

    public boolean isDenyAll() {
        return denyAll;
    }

    public Set<Long> getOrgIds() {
        return orgIds;
    }

    public Set<Long> getDeptIds() {
        return deptIds;
    }

    public Set<String> getSelfUserIds() {
        return selfUserIds;
    }

    /** Verifies whether a candidate row snapshot {@code (orgId, deptId, createUserId)} satisfies this scope. */
    public boolean allowsRow(Long orgId, Long deptId, String createUserId) {
        if (allowAll) {
            return true;
        }
        if (denyAll) {
            return false;
        }
        if (orgId != null && orgIds.contains(orgId)) {
            return true;
        }
        if (deptId != null && deptIds.contains(deptId)) {
            return true;
        }
        return createUserId != null && selfUserIds.contains(createUserId.trim());
    }

    /**
     * Converts this compiled scope into a JSqlParser {@link Expression}, or {@code null} when {@link #isAllowAll()}.
     *
     * @param qualifier optional table alias or table name for multi-table queries
     * @return SQL AST predicate expression, or {@code null} if unrestricted
     */
    public Expression toExpression(String qualifier) {
        if (allowAll) {
            return null;
        }
        if (denyAll) {
            return new EqualsTo(new LongValue(1), new LongValue(0));
        }
        List<Expression> branches = new ArrayList<>(3);
        if (!orgIds.isEmpty()) {
            branches.add(longPredicate(column(qualifier, "org_id"), orgIds));
        }
        if (!deptIds.isEmpty()) {
            branches.add(longPredicate(column(qualifier, "dept_id"), deptIds));
        }
        if (!selfUserIds.isEmpty()) {
            branches.add(stringPredicate(column(qualifier, "create_user_id"), selfUserIds));
        }
        if (branches.isEmpty()) {
            return new EqualsTo(new LongValue(1), new LongValue(0));
        }
        if (branches.size() == 1) {
            return branches.getFirst();
        }
        Expression combined = branches.getFirst();
        for (int index = 1; index < branches.size(); index++) {
            combined = new OrExpression(combined, branches.get(index));
        }
        return new ParenthesedExpressionList<>(combined);
    }

    private static Column column(String qualifier, String columnName) {
        if (qualifier == null || qualifier.isBlank()) {
            return new Column(columnName);
        }
        return new Column(new Table(qualifier), columnName);
    }

    private static Expression longPredicate(Column column, Set<Long> values) {
        if (values.size() == 1) {
            return new EqualsTo(column, new LongValue(values.iterator().next()));
        }
        List<Expression> items = values.stream().<Expression>map(LongValue::new).toList();
        return new InExpression(column, new ParenthesedExpressionList<>(items));
    }

    private static Expression stringPredicate(Column column, Set<String> values) {
        if (values.size() == 1) {
            return new EqualsTo(column, sqlStringLiteral(values.iterator().next()));
        }
        List<Expression> items = values.stream().<Expression>map(EgonColaCompiledDataScope::sqlStringLiteral).toList();
        return new InExpression(column, new ParenthesedExpressionList<>(items));
    }

    private static StringValue sqlStringLiteral(String raw) {
        StringValue literal = new StringValue("x");
        literal.setValue(raw.replace("'", "''"));
        return literal;
    }

    private static Set<Long> normalizeIds(Collection<Long> ids, String nullErrorCode) {
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        Set<Long> normalized = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id == null) {
                throw new IllegalArgumentException(nullErrorCode);
            }
            normalized.add(id);
        }
        return Collections.unmodifiableSet(normalized);
    }

    private static Set<String> normalizeUsers(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String userId : userIds) {
            if (userId == null) {
                throw new IllegalArgumentException("DATA_SCOPE_USER_ID_NULL");
            }
            String trimmed = userId.trim();
            if (!trimmed.isEmpty()) {
                normalized.add(trimmed);
            }
        }
        return Collections.unmodifiableSet(normalized);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof EgonColaCompiledDataScope that)) {
            return false;
        }
        return allowAll == that.allowAll
                && denyAll == that.denyAll
                && Objects.equals(orgIds, that.orgIds)
                && Objects.equals(deptIds, that.deptIds)
                && Objects.equals(selfUserIds, that.selfUserIds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(allowAll, denyAll, orgIds, deptIds, selfUserIds);
    }
}
