package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.common.core.enums.EgonEnum;

public enum GuardDecision implements EgonEnum {
    PASS(0, "PASS"),
    DENY_LIST_HIT(1, "DENY_LIST_HIT"),
    ALLOW_LIST_MISS(2, "ALLOW_LIST_MISS"),
    EMERGENCY_BLOCKED(3, "EMERGENCY_BLOCKED"),
    KEY_RESOLUTION_FAILED(4, "KEY_RESOLUTION_FAILED"),
    STORE_FAILED(5, "STORE_FAILED"),
    CONFIG_FAILED(6, "CONFIG_FAILED"),
    BUSINESS_EXCEPTION(7, "BUSINESS_EXCEPTION"),
    CANCELLED(8, "CANCELLED");

    private final int code;
    private final String message;

    GuardDecision(int code, String message) {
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
