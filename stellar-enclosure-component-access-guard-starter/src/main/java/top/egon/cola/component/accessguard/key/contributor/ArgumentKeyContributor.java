package top.egon.cola.component.accessguard.key.contributor;

import top.egon.cola.component.accessguard.api.GuardKey;
import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.key.GuardKeyPart;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ArgumentKeyContributor implements GuardKeyContributor {

    private static final Map<Executable, ParameterSpec[]> PARAMETER_CACHE = new ConcurrentHashMap<>();

    private static final ClassValue<List<MemberExtractor>> MEMBER_CACHE = new ClassValue<>() {
        @Override
        protected List<MemberExtractor> computeValue(Class<?> type) {
            return compileMemberExtractors(type);
        }
    };

    @Override
    public String id() {
        return "ARGUMENT";
    }

    @Override
    public List<GuardKeyPart> contribute(GuardInvocation invocation, KeyConfig config) {
        Executable executable = invocation.executable();
        if (executable == null) {
            return List.of();
        }
        ParameterSpec[] specs = PARAMETER_CACHE.computeIfAbsent(executable, ArgumentKeyContributor::compileParameters);
        Object[] arguments = invocation.arguments();
        int count = Math.min(specs.length, arguments.length);
        List<GuardKeyPart> parts = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ParameterSpec spec = specs[index];
            Object argument = arguments[index];
            if (spec.annotated()) {
                add(parts, spec.name(), spec.order(), spec.required(), argument);
            } else if (argument != null) {
                addAnnotatedMembers(parts, argument);
            }
        }
        return List.copyOf(parts);
    }

    private static void addAnnotatedMembers(List<GuardKeyPart> parts, Object argument) {
        List<MemberExtractor> extractors = MEMBER_CACHE.get(argument.getClass());
        if (extractors.isEmpty()) {
            return;
        }
        for (MemberExtractor extractor : extractors) {
            Object value = extractor.read(argument);
            add(parts, extractor.name(), extractor.order(), extractor.required(), value);
        }
    }

    private static ParameterSpec[] compileParameters(Executable executable) {
        Parameter[] parameters = executable.getParameters();
        ParameterSpec[] specs = new ParameterSpec[parameters.length];
        for (int index = 0; index < parameters.length; index++) {
            Parameter parameter = parameters[index];
            GuardKey annotation = parameter.getAnnotation(GuardKey.class);
            if (annotation != null) {
                specs[index] = new ParameterSpec(
                        true,
                        name(annotation.value(), parameter.getName()),
                        annotation.order(),
                        annotation.required());
            } else {
                specs[index] = ParameterSpec.UNANNOTATED;
            }
        }
        return specs;
    }

    private static List<MemberExtractor> compileMemberExtractors(Class<?> type) {
        List<MemberExtractor> extractors = new ArrayList<>();
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                GuardKey annotation = component.getAnnotation(GuardKey.class);
                if (annotation == null) {
                    continue;
                }
                MethodHandle handle = unreflectAccessor(component);
                extractors.add(new MemberExtractor(
                        name(annotation.value(), component.getName()),
                        annotation.order(),
                        annotation.required(),
                        handle,
                        null,
                        true));
            }
            return List.copyOf(extractors);
        }
        for (Field field : type.getDeclaredFields()) {
            GuardKey annotation = field.getAnnotation(GuardKey.class);
            if (annotation == null) {
                continue;
            }
            MethodHandle handle = unreflectField(field);
            extractors.add(new MemberExtractor(
                    name(annotation.value(), field.getName()),
                    annotation.order(),
                    annotation.required(),
                    handle,
                    field,
                    false));
        }
        return List.copyOf(extractors);
    }

    private static MethodHandle unreflectAccessor(RecordComponent component) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                    component.getDeclaringRecord(), MethodHandles.lookup());
            return lookup.unreflect(component.getAccessor());
        } catch (IllegalAccessException ignored) {
            try {
                if (component.getAccessor().trySetAccessible()) {
                    return MethodHandles.lookup().unreflect(component.getAccessor());
                }
            } catch (IllegalAccessException ignoredAgain) {
                // Fall through and fail at invocation time with RECORD_COMPONENT_UNREADABLE.
            }
            return null;
        }
    }

    private static MethodHandle unreflectField(Field field) {
        try {
            if (!field.trySetAccessible()) {
                return null;
            }
            return MethodHandles.lookup().unreflectGetter(field);
        } catch (IllegalAccessException ignored) {
            return null;
        }
    }

    private static void add(List<GuardKeyPart> parts, String name, int order, boolean required, Object value) {
        if (value == null) {
            if (required) {
                throw new GuardKeyResolutionException("REQUIRED_PART_MISSING");
            }
            return;
        }
        parts.add(new GuardKeyPart(name, String.valueOf(value), order));
    }

    private static String name(String configured, String fallback) {
        return configured == null || configured.isBlank() ? fallback : configured.trim();
    }

    private record ParameterSpec(boolean annotated, String name, int order, boolean required) {
        private static final ParameterSpec UNANNOTATED = new ParameterSpec(false, "", 0, false);
    }

    private record MemberExtractor(
            String name,
            int order,
            boolean required,
            MethodHandle handle,
            Field fallbackField,
            boolean recordComponent
    ) {

        private Object read(Object target) {
            if (handle != null) {
                try {
                    return handle.invoke(target);
                } catch (Throwable throwable) {
                    throw new GuardKeyResolutionException(
                            recordComponent ? "RECORD_COMPONENT_UNREADABLE" : "FIELD_UNREADABLE");
                }
            }
            if (fallbackField != null) {
                try {
                    if (!fallbackField.trySetAccessible()) {
                        throw new GuardKeyResolutionException("FIELD_UNREADABLE");
                    }
                    return fallbackField.get(target);
                } catch (IllegalAccessException exception) {
                    throw new GuardKeyResolutionException("FIELD_UNREADABLE");
                }
            }
            throw new GuardKeyResolutionException(
                    recordComponent ? "RECORD_COMPONENT_UNREADABLE" : "FIELD_UNREADABLE");
        }
    }
}
