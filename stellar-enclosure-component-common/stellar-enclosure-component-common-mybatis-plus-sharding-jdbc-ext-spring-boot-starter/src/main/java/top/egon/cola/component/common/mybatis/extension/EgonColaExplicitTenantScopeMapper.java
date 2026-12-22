package top.egon.cola.component.common.mybatis.extension;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an infrastructure mapper whose SQL statements provide their own explicit tenant scope.
 *
 * <p>This marker permits its table to be excluded from automatic TenantLine rewriting. Read, update
 * and delete statements must carry their own tenant predicate; insert statements must supply the
 * intended tenant value. It does not install this scope or disable the other MyBatis-Plus guards.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface EgonColaExplicitTenantScopeMapper {

    /** Exact technical model. Void retains the legacy explicit-SQL marker semantics. */
    Class<?> technicalModel() default Void.class;

    /** Fixed, explicitly qualified schema.table matching the technical model's TableName. */
    String technicalTable() default "";

    /** Permits non-zero business tenant_id values while retaining explicit technical Mapper scoping. */
    boolean allowPositiveTenant() default false;

    /**
     * Exact, explicitly declared SELECT statements that a tenant-zero technical worker may use to
     * load this model's business-tenant rows. This applies only to result validation, under the
     * registered Mapper capability. Parameter and ordinary business tenant validation are unchanged.
     */
    String[] technicalReadStatements() default {};
}
