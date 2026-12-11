package top.egon.cola.component.accessguard.core;

import top.egon.cola.component.common.core.enums.EgonEnum;

public enum GuardResolution implements EgonEnum {
    NONE(0, "NONE"),
    THROWN(1, "THROWN"),
    SHADOW_OBSERVED(2, "SHADOW_OBSERVED"),
    FAIL_OPEN(3, "FAIL_OPEN"),
    LOCAL_FALLBACK(4, "LOCAL_FALLBACK");

    private final int code;
    private final String message;

    GuardResolution(int code, String message) {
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
