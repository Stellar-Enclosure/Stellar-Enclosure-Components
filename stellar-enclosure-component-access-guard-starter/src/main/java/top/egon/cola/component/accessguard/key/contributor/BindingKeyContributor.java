package top.egon.cola.component.accessguard.key.contributor;

import top.egon.cola.component.accessguard.adapter.aop.SpringAopGuardInvocation;
import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.key.GuardKeyPart;

import java.util.List;

/**
 * Contributes the explicit {@code key} declared on {@code @AccessGuard}, {@code @RateLimitGuard},
 * {@code @AllowListGuard}, or {@code @TimeLimitGuard}.
 */
public final class BindingKeyContributor implements GuardKeyContributor {

    @Override
    public String id() {
        return "BINDING_KEY";
    }

    @Override
    public List<GuardKeyPart> contribute(GuardInvocation invocation, KeyConfig config) {
        Object raw = invocation.attributes().get(SpringAopGuardInvocation.BINDING_KEY_ATTRIBUTE);
        if (raw == null) {
            throw new GuardKeyResolutionException("BINDING_KEY_MISSING");
        }
        String value = String.valueOf(raw).trim();
        if (value.isEmpty()) {
            throw new GuardKeyResolutionException("BINDING_KEY_MISSING");
        }
        return List.of(new GuardKeyPart("bindingKey", value, 0));
    }
}
