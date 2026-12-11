package top.egon.cola.component.accessguard.policy;

import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.common.core.enums.EgonEnum;

import java.util.List;
import java.util.Objects;

public enum GuardPolicyType implements EgonEnum {
    ALLOW_LIST(0, "allow-list", FailurePoint.ALLOW_LIST_STORE),
    DENY_LIST(1, "deny-list", FailurePoint.DENY_LIST_STORE);

    private static final List<GuardPolicyType> CANONICAL_ORDER =
            List.of(ALLOW_LIST, DENY_LIST);

    private final int code;
    private final String id;
    private final FailurePoint failurePoint;

    GuardPolicyType(int code, String id, FailurePoint failurePoint) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("policy id must not be blank");
        }
        this.code = code;
        this.id = id;
        this.failurePoint = Objects.requireNonNull(failurePoint, "failurePoint");
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return id;
    }

    public String id() {
        return id;
    }

    public FailurePoint failurePoint() {
        return failurePoint;
    }

    public static List<GuardPolicyType> canonicalOrder() {
        return CANONICAL_ORDER;
    }
}
