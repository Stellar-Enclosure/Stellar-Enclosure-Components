package top.egon.cola.component.accessguard.policy.allow;

import top.egon.cola.component.common.core.enums.EgonEnum;

/**
 * Semantics for allow-list matching.
 *
 * <ul>
 *     <li>{@link #GATE}: exclusive allow-only gate (non-members are rejected with {@code ALLOW_LIST_MISS}).</li>
 *     <li>{@link #VIP_BYPASS}: members bypass emergency-block and deny-list checks; non-members continue normally.</li>
 * </ul>
 */
public enum AllowListMode implements EgonEnum {
    GATE(0, "GATE"),
    VIP_BYPASS(1, "VIP_BYPASS");

    private final int code;
    private final String message;

    AllowListMode(int code, String message) {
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
