package top.egon.cola.component.accessguard.core.plan;

import top.egon.cola.component.common.core.enums.EgonEnum;

/**
 * Runtime enforcement mode for an Access Guard rule/scene, dynamically switchable via Tianshu.
 */
public enum GuardMode implements EgonEnum {
    DISABLED(0, "DISABLED"),
    OBSERVE_ONLY(1, "OBSERVE_ONLY"),
    ENFORCE(2, "ENFORCE");

    private final int code;
    private final String message;

    GuardMode(int code, String message) {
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
