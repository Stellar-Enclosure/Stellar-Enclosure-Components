package top.egon.cola.component.common.mybatis.interceptor;

import com.baomidou.mybatisplus.core.toolkit.PluginUtils;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.statement.update.Update;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.beans.factory.annotation.Qualifier;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties.LifecyclePolicyBO;
import top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties.LifecycleScopeEnum;
import top.egon.cola.component.common.mybatis.business.EgonColaTenantIdProvider;
import top.egon.cola.component.common.mybatis.datascope.EgonColaCompiledDataScope;
import top.egon.cola.component.common.mybatis.datascope.EgonColaDataScopeContext;
import top.egon.cola.component.common.mybatis.datascope.EgonColaDataScopeContext.Snapshot;
import top.egon.cola.component.common.mybatis.extension.EgonColaTechnicalTenantScope;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static top.egon.cola.component.common.mybatis.interceptor.EgonColaOriginalSqlGuardInterceptor.identifier;
import static top.egon.cola.component.common.mybatis.interceptor.EgonColaOriginalSqlGuardInterceptor.value;

/**
 * Rewrites {@code SELECT}/{@code UPDATE}/{@code DELETE} ASTs and verifies {@code INSERT} bindings
 * against the active {@link EgonColaDataScopeContext} for all non-ignored {@code EgonModel} tables.
 */
@Slf4j
@RequiredArgsConstructor
public final class EgonColaDataScopeInnerInterceptor implements InnerInterceptor {

    @Qualifier("egon.cola.component.mybatis-plus-top.egon.cola.component.common.mybatis.autoconfigure.EgonColaMybatisPlusProperties")
    private final EgonColaMybatisPlusProperties properties;

    @Override
    public void beforeQuery(Executor executor,
                            MappedStatement statement,
                            Object parameter,
                            RowBounds rowBounds,
                            ResultHandler resultHandler,
                            BoundSql boundSql) {
        if (!properties.getDataScope().isEnabled()
                || statement.getSqlCommandType() != SqlCommandType.SELECT
                || EgonColaTechnicalTenantScope.requiresScope(statement)
                || isIdBatchStatement(statement)) {
            return;
        }
        Statement parsed = parse(boundSql.getSql());
        if (!(parsed instanceof Select select) || !hasManagedSelectTable(select, Set.of())) {
            return;
        }
        if (isTechnicalZeroTenant()) {
            return;
        }
        Snapshot snapshot = resolveSnapshot();
        if (snapshot == null || snapshot.unscoped() || snapshot.queryScope().isAllowAll()) {
            return;
        }
        if (rewriteSelect(select, snapshot.queryScope(), Set.of())) {
            PluginUtils.mpBoundSql(boundSql).sql(select.toString());
        }
    }

    @Override
    public void beforePrepare(StatementHandler handler, Connection connection, Integer timeout) {
        if (!properties.getDataScope().isEnabled()) {
            return;
        }
        var wrapped = PluginUtils.mpStatementHandler(handler);
        MappedStatement statement = wrapped.mappedStatement();
        SqlCommandType command = statement.getSqlCommandType();
        if (command != SqlCommandType.UPDATE && command != SqlCommandType.DELETE && command != SqlCommandType.INSERT) {
            return;
        }
        if (EgonColaTechnicalTenantScope.requiresScope(statement)) {
            return;
        }
        BoundSql boundSql = handler.getBoundSql();
        Statement parsed = parse(boundSql.getSql());
        if (parsed instanceof Insert insert) {
            if (ignoresTable(insert.getTable()) || isTechnicalZeroTenant()) {
                return;
            }
            Snapshot snapshot = resolveSnapshot();
            if (snapshot == null || snapshot.unscoped()) {
                return;
            }
            validateInsertRows(insert, boundSql, wrapped.configuration());
            return;
        }
        if (parsed instanceof Update update) {
            if (ignoresTable(update.getTable()) || isTechnicalZeroTenant()) {
                return;
            }
            Snapshot snapshot = resolveSnapshot();
            if (snapshot == null || snapshot.unscoped()) {
                return;
            }
            String qualifier = update.getTable().getAlias() == null ? null : update.getTable().getAlias().getName();
            Expression writeExpr = buildWriteExpression(snapshot, qualifier);
            boolean changed = rewriteNestedSelects(update.getWhere(), snapshot.queryScope(), Set.of());
            if (writeExpr != null) {
                update.setWhere(combineAnd(parenthesizeIfOr(update.getWhere()), writeExpr));
                changed = true;
            }
            if (changed) {
                wrapped.mPBoundSql().sql(update.toString());
            }
            return;
        }
        if (parsed instanceof Delete delete) {
            if (ignoresTable(delete.getTable()) || isTechnicalZeroTenant()) {
                return;
            }
            Snapshot snapshot = resolveSnapshot();
            if (snapshot == null || snapshot.unscoped()) {
                return;
            }
            String qualifier = delete.getTable().getAlias() == null ? null : delete.getTable().getAlias().getName();
            Expression writeExpr = buildWriteExpression(snapshot, qualifier);
            boolean changed = false;
            if (!isPurgeParentStatement(statement)) {
                changed = rewriteNestedSelects(delete.getWhere(), snapshot.queryScope(), Set.of());
            }
            if (writeExpr != null) {
                delete.setWhere(combineAnd(parenthesizeIfOr(delete.getWhere()), writeExpr));
                changed = true;
            }
            if (changed) {
                wrapped.mPBoundSql().sql(delete.toString());
            }
        }
    }

    private Snapshot resolveSnapshot() {
        Snapshot snapshot = EgonColaDataScopeContext.current();
        if (snapshot == null && properties.getDataScope().isRequireContext()) {
            throw new IllegalStateException("DATA_SCOPE_CONTEXT_MISSING");
        }
        return snapshot;
    }

    private static boolean isTechnicalZeroTenant() {
        return Long.valueOf(0L).equals(EgonColaTenantIdProvider.currentTenantId());
    }

    private boolean isIdBatchStatement(MappedStatement statement) {
        LifecyclePolicyBO policy = properties.getLifecycle().getStatementPolicies().get(statement.getId());
        return policy != null && policy.getScope() == LifecycleScopeEnum.ID_BATCH;
    }

    private boolean isPurgeParentStatement(MappedStatement statement) {
        LifecyclePolicyBO policy = properties.getLifecycle().getStatementPolicies().get(statement.getId());
        return policy != null && policy.getScope() == LifecycleScopeEnum.PURGE_PARENT;
    }

    private boolean rewriteSelect(Select select, EgonColaCompiledDataScope scope, Set<String> inheritedCtes) {
        boolean changed = false;
        Set<String> ctes = new HashSet<>(inheritedCtes);
        if (select.getWithItemsList() != null) {
            for (WithItem<?> item : select.getWithItemsList()) {
                ctes.add(identifier(item.getAliasName()));
                if (item.getSelect() != null && rewriteSelect(item.getSelect(), scope, ctes)) {
                    changed = true;
                }
            }
        }
        if (select instanceof ParenthesedSelect nested) {
            return rewriteSelect(nested.getSelect(), scope, ctes) || changed;
        }
        if (select instanceof SetOperationList setOp) {
            for (Select part : setOp.getSelects()) {
                if (rewriteSelect(part, scope, ctes)) {
                    changed = true;
                }
            }
            return changed;
        }
        if (!(select instanceof PlainSelect plain)) {
            return changed;
        }
        int tableCount = 1 + (plain.getJoins() == null ? 0 : plain.getJoins().size());
        FromItem from = plain.getFromItem();
        if (from instanceof Table table) {
            if (!ctes.contains(identifier(table.getName())) && !ignoresTable(table)) {
                String qualifier = table.getAlias() != null ? table.getAlias().getName()
                        : (tableCount > 1 ? table.getName() : null);
                Expression expr = scope.toExpression(qualifier);
                if (expr != null) {
                    plain.setWhere(combineAnd(parenthesizeIfOr(plain.getWhere()), expr));
                    changed = true;
                }
            }
        } else if (from instanceof ParenthesedSelect subFrom) {
            if (rewriteSelect(subFrom.getSelect(), scope, ctes)) {
                changed = true;
            }
        }

        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                if (join.getOnExpressions() != null) {
                    for (Expression onExpr : join.getOnExpressions()) {
                        if (rewriteNestedSelects(onExpr, scope, ctes)) {
                            changed = true;
                        }
                    }
                }
                FromItem right = join.getRightItem();
                if (right instanceof Table joinTable) {
                    if (!ctes.contains(identifier(joinTable.getName())) && !ignoresTable(joinTable)) {
                        String qualifier = joinTable.getAlias() != null
                                ? joinTable.getAlias().getName() : joinTable.getName();
                        Expression expr = scope.toExpression(qualifier);
                        if (expr != null) {
                            if (join.getOnExpressions() != null && !join.getOnExpressions().isEmpty()) {
                                List<Expression> currentOns = new ArrayList<>(join.getOnExpressions());
                                Expression mergedOn = currentOns.getFirst();
                                for (int idx = 1; idx < currentOns.size(); idx++) {
                                    mergedOn = combineAnd(mergedOn, currentOns.get(idx));
                                }
                                join.setOnExpressions(List.of(combineAnd(parenthesizeIfOr(mergedOn), expr)));
                            } else {
                                plain.setWhere(combineAnd(parenthesizeIfOr(plain.getWhere()), expr));
                            }
                            changed = true;
                        }
                    }
                } else if (right instanceof ParenthesedSelect subJoin) {
                    if (rewriteSelect(subJoin.getSelect(), scope, ctes)) {
                        changed = true;
                    }
                }
            }
        }

        if (rewriteNestedSelects(plain.getWhere(), scope, ctes)) {
            changed = true;
        }
        if (plain.getSelectItems() != null) {
            for (var item : plain.getSelectItems()) {
                if (rewriteNestedSelects(item.getExpression(), scope, ctes)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    private boolean rewriteNestedSelects(Expression expression, EgonColaCompiledDataScope scope, Set<String> ctes) {
        if (expression == null) {
            return false;
        }
        boolean[] changed = {false};
        expression.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Select select, S context) {
                if (rewriteSelect(select, scope, ctes)) {
                    changed[0] = true;
                }
                return null;
            }
        }, null);
        return changed[0];
    }

    private boolean hasManagedSelectTable(Select select, Set<String> inheritedCtes) {
        Set<String> ctes = new HashSet<>(inheritedCtes);
        if (select.getWithItemsList() != null) {
            for (WithItem<?> item : select.getWithItemsList()) {
                ctes.add(identifier(item.getAliasName()));
                if (item.getSelect() != null && hasManagedSelectTable(item.getSelect(), ctes)) {
                    return true;
                }
            }
        }
        if (select instanceof ParenthesedSelect nested) {
            return hasManagedSelectTable(nested.getSelect(), ctes);
        }
        if (select instanceof SetOperationList setOp) {
            return setOp.getSelects().stream().anyMatch(part -> hasManagedSelectTable(part, ctes));
        }
        if (!(select instanceof PlainSelect plain)) {
            return false;
        }
        if (fromHasManagedTable(plain.getFromItem(), ctes)) {
            return true;
        }
        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                if (fromHasManagedTable(join.getRightItem(), ctes)) {
                    return true;
                }
                if (join.getOnExpressions() != null) {
                    for (Expression on : join.getOnExpressions()) {
                        if (expressionHasManagedTable(on, ctes)) {
                            return true;
                        }
                    }
                }
            }
        }
        if (expressionHasManagedTable(plain.getWhere(), ctes)) {
            return true;
        }
        return plain.getSelectItems() != null && plain.getSelectItems().stream()
                .anyMatch(item -> expressionHasManagedTable(item.getExpression(), ctes));
    }

    private boolean fromHasManagedTable(FromItem from, Set<String> ctes) {
        if (from instanceof Table table) {
            return !ctes.contains(identifier(table.getName())) && !ignoresTable(table);
        }
        if (from instanceof ParenthesedSelect sub) {
            return hasManagedSelectTable(sub.getSelect(), ctes);
        }
        return false;
    }

    private boolean expressionHasManagedTable(Expression expression, Set<String> ctes) {
        if (expression == null) {
            return false;
        }
        boolean[] found = {false};
        expression.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Select select, S context) {
                if (hasManagedSelectTable(select, ctes)) {
                    found[0] = true;
                }
                return null;
            }
        }, null);
        return found[0];
    }

    private static void validateInsertRows(Insert insert, BoundSql boundSql, Configuration configuration) {
        if (insert.getColumns() == null || !(insert.getSelect() instanceof Values values)) {
            return;
        }
        List<String> columns = insert.getColumns().stream().map(col -> identifier(col.getColumnName())).toList();
        ExpressionList<?> expressions = values.getExpressions();
        List<ExpressionList<?>> rows = new ArrayList<>();
        if (!expressions.isEmpty() && expressions.getFirst() instanceof ParenthesedExpressionList<?>) {
            for (Object expression : expressions) {
                if (expression instanceof ExpressionList<?> row) {
                    rows.add(row);
                }
            }
        } else {
            rows.add(expressions);
        }
        for (ExpressionList<?> row : rows) {
            if (row.size() != columns.size()) {
                continue;
            }
            Map<String, Object> rowValues = new HashMap<>();
            for (int idx = 0; idx < columns.size(); idx++) {
                rowValues.put(columns.get(idx), value((Expression) row.get(idx), boundSql, configuration));
            }
            Long orgId = rowValues.get("org_id") instanceof Long v ? v : null;
            Long deptId = rowValues.get("dept_id") instanceof Long v ? v : null;
            String createUserId = rowValues.get("create_user_id") instanceof String s ? s : null;
            EgonColaDataScopeContext.assertWriteAllowed(orgId, deptId, createUserId);
        }
    }

    private static Expression buildWriteExpression(Snapshot snapshot, String qualifier) {
        Expression queryExpr = snapshot.queryScope().toExpression(qualifier);
        if (snapshot.actionScope().equals(snapshot.queryScope())) {
            return queryExpr;
        }
        Expression actionExpr = snapshot.actionScope().toExpression(qualifier);
        return combineAnd(queryExpr, actionExpr);
    }

    private boolean ignoresTable(Table table) {
        String logical = logicalTable(identifier(table.getName()));
        String raw = identifier(table.getName());
        return properties.getTenantId().ignores(raw)
                || properties.getTenantId().ignores(logical)
                || properties.getDataScope().ignores(raw)
                || properties.getDataScope().ignores(logical);
    }

    private String logicalTable(String physical) {
        if (!properties.getDynamicTableName().isEnabled()) {
            return physical;
        }
        for (Map.Entry<String, String> mapping : properties.getDynamicTableName().getTables().entrySet()) {
            if (mapping.getValue().equals(physical)) {
                return mapping.getKey();
            }
        }
        return physical;
    }

    private static Statement parse(String sql) {
        try {
            return CCJSqlParserUtil.parse(sql);
        } catch (JSQLParserException exception) {
            throw new IllegalStateException("SQL_SHAPE_UNSUPPORTED", exception);
        }
    }

    private static Expression parenthesizeIfOr(Expression expression) {
        return expression instanceof OrExpression ? new ParenthesedExpressionList<>(expression) : expression;
    }

    private static Expression combineAnd(Expression left, Expression right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return new AndExpression(left, right);
    }
}
