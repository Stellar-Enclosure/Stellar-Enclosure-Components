package top.egon.cola.component.common.mybatis.datascope;

import top.egon.cola.component.common.core.enums.EgonEnum;

/**
 * Standard RBAC3 data scope dimensions supported natively by {@code EgonModel}.
 *
 * <p>{@code REGION} resolves to authorized {@code org_id} sets upstream rather than adding a
 * physical {@code region_id} column to business tables; {@code SELF} binds to {@code create_user_id}.</p>
 */
public enum EgonColaDataScopeTypeEnum implements EgonEnum {

    ALL(0, "ALL"),
    ORG_AND_SUB(1, "ORG_AND_SUB"),
    ORG(2, "ORG"),
    DEPT_AND_SUB(3, "DEPT_AND_SUB"),
    DEPT(4, "DEPT"),
    REGION(5, "REGION"),
    CUSTOM(6, "CUSTOM"),
    SELF(7, "SELF"),
    DENY(8, "DENY");

    private final int code;
    private final String message;

    EgonColaDataScopeTypeEnum(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
