package top.egon.cola.component.accessguard.key.contributor;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.key.GuardKeyPart;

import java.util.ArrayList;
import java.util.List;

public final class AttributeKeyContributor implements GuardKeyContributor {

    private static final String PREFIX = "ATTRIBUTE:";

    @Override
    public String id() {
        return "ATTRIBUTE";
    }

    @Override
    public List<GuardKeyPart> contribute(GuardInvocation invocation, KeyConfig config) {
        List<String> names = config.contributors().stream()
                .filter(value -> value.regionMatches(true, 0, PREFIX, 0, PREFIX.length()))
                .map(value -> value.substring(PREFIX.length()).trim())
                .filter(value -> !value.isEmpty())
                .toList();
        List<GuardKeyPart> parts = new ArrayList<>(names.size());
        for (int index = 0; index < names.size(); index++) {
            String name = names.get(index);
            parts.add(extract(invocation, name, index));
        }
        return List.copyOf(parts);
    }

    @Override
    public List<GuardKeyPart> contribute(GuardInvocation invocation, KeyConfig config, String configuredToken) {
        if (configuredToken == null || !configuredToken.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return contribute(invocation, config);
        }
        String name = configuredToken.substring(PREFIX.length()).trim();
        if (name.isEmpty()) {
            throw new GuardKeyResolutionException("REQUIRED_ATTRIBUTE_MISSING");
        }
        int order = 0;
        for (String contributor : config.contributors()) {
            if (contributor.equals(configuredToken)) {
                break;
            }
            if (contributor.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
                order++;
            }
        }
        return List.of(extract(invocation, name, order));
    }

    private static GuardKeyPart extract(GuardInvocation invocation, String name, int order) {
        Object value = invocation.attributes().get(name);
        if (value == null) {
            throw new GuardKeyResolutionException("REQUIRED_ATTRIBUTE_MISSING");
        }
        return new GuardKeyPart(name, String.valueOf(value), order);
    }
}
