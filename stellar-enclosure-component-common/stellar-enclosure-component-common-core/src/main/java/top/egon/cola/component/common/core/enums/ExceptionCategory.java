package top.egon.cola.component.common.core.enums;

/** Operational classification, independent of retryability and public error codes. */
public enum ExceptionCategory implements EgonEnum {
    SYSTEM(1, "system"),
    BUSINESS(2, "business"),
    BUSINESS_ALERT(3, "business_alert");

    private final int code;

    private final String message;

    ExceptionCategory(int code, String message) {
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
