package top.egon.cola.component.accessguard.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method parameter as a business risk feature to be captured in {@code RiskAccessEventV1}.
 *
 * <p>Supports nested getter paths (for example {@code path = "payee.cardNo"}) via precompiled
 * {@code MethodHandle} chains and privacy-safe masking/HMAC hashing.</p>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RiskField {

    String name() default "";

    String path() default "";

    RiskMaskStrategy mask() default RiskMaskStrategy.PLAIN;
}
