package top.egon.cola.component.accessguard.api;

import top.egon.cola.component.common.core.enums.EgonEnum;

/**
 * Masking/hashing strategy applied to {@link RiskField} values before emitting {@code RiskAccessEventV1}.
 */
public enum RiskMaskStrategy implements EgonEnum {
    PLAIN(0, "PLAIN"),
    HMAC_SHA256(1, "HMAC_SHA256"),
    MASK_MOBILE(2, "MASK_MOBILE"),
    MASK_CARD(3, "MASK_CARD");

    private final int code;
    private final String message;

    RiskMaskStrategy(int code, String message) {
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
