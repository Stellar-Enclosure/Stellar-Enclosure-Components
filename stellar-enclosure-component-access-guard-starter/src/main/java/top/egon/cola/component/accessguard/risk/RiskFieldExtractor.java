package top.egon.cola.component.accessguard.risk;

import top.egon.cola.component.accessguard.api.RiskField;
import top.egon.cola.component.accessguard.api.RiskMaskStrategy;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Extracts {@link RiskField}-annotated business arguments using precompiled {@link MethodHandle}s
 * and applies configured PII masking/HMAC strategies.
 */
public final class RiskFieldExtractor {

    private static final int MAX_FEATURE_VALUE_LENGTH = 512;

    private final ConcurrentHashMap<Executable, List<ParameterExtractor>> cache = new ConcurrentHashMap<>();

    public Map<String, Object> extract(
            Executable executable,
            Object[] arguments,
            String hmacSecret,
            String hmacSecretId
    ) {
        if (executable == null || arguments == null || arguments.length == 0) {
            return Map.of();
        }
        List<ParameterExtractor> extractors = cache.computeIfAbsent(executable, RiskFieldExtractor::compile);
        if (extractors.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> features = new LinkedHashMap<>(extractors.size());
        for (ParameterExtractor extractor : extractors) {
            if (extractor.index() >= arguments.length) {
                continue;
            }
            Object raw = extractor.extract(arguments[extractor.index()]);
            if (raw == null) {
                continue;
            }
            Object sanitized = sanitize(raw, extractor.mask(), hmacSecret, hmacSecretId);
            if (sanitized != null) {
                features.put(extractor.name(), sanitized);
            }
        }
        return features.isEmpty() ? Map.of() : Map.copyOf(features);
    }

    private static List<ParameterExtractor> compile(Executable executable) {
        Parameter[] parameters = executable.getParameters();
        List<ParameterExtractor> result = new ArrayList<>();
        for (int i = 0; i < parameters.length; i++) {
            RiskField annotation = parameters[i].getAnnotation(RiskField.class);
            if (annotation == null) {
                continue;
            }
            String fieldName = annotation.name().isBlank()
                    ? (annotation.path().isBlank() ? parameters[i].getName() : annotation.path())
                    : annotation.name().trim();
            String path = annotation.path().trim();
            result.add(new ParameterExtractor(i, fieldName, path, annotation.mask()));
        }
        return List.copyOf(result);
    }

    static Object sanitize(Object raw, RiskMaskStrategy strategy, String hmacSecret, String hmacSecretId) {
        if (raw == null) {
            return null;
        }
        if (strategy == RiskMaskStrategy.PLAIN) {
            if (raw instanceof Number || raw instanceof Boolean) {
                return raw;
            }
            String text = raw.toString();
            return text.length() <= MAX_FEATURE_VALUE_LENGTH ? text : text.substring(0, MAX_FEATURE_VALUE_LENGTH);
        }
        String text = raw.toString();
        return switch (strategy) {
            case HMAC_SHA256 -> hmac(text, hmacSecret, hmacSecretId);
            case MASK_MOBILE -> maskMobile(text);
            case MASK_CARD -> maskCard(text);
            case PLAIN -> text;
        };
    }

    private static String hmac(String value, String secret, String secretId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] keyBytes = (secret == null || secret.isEmpty() ? "access-guard-risk" : secret)
                    .getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            String digest = HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
            String prefix = (secretId == null || secretId.isBlank()) ? "hmac" : "hmac_" + secretId.trim();
            return prefix + "_" + digest;
        } catch (Exception exception) {
            throw new IllegalStateException("HmacSHA256 is unavailable", exception);
        }
    }

    private static String maskMobile(String value) {
        int len = value.length();
        if (len <= 4) {
            return "****";
        }
        if (len <= 7) {
            return value.substring(0, 2) + "****" + value.substring(len - 2);
        }
        return value.substring(0, 3) + "****" + value.substring(len - 4);
    }

    private static String maskCard(String value) {
        int len = value.length();
        if (len <= 8) {
            return "****";
        }
        return value.substring(0, 4) + "********" + value.substring(len - 4);
    }

    private static final class ParameterExtractor {

        private final int index;
        private final String name;
        private final String[] segments;
        private final RiskMaskStrategy mask;
        private final ConcurrentHashMap<Class<?>, MethodHandle[]> handleCache = new ConcurrentHashMap<>();

        private ParameterExtractor(int index, String name, String path, RiskMaskStrategy mask) {
            this.index = index;
            this.name = Objects.requireNonNull(name, "name");
            this.segments = path.isEmpty() ? new String[0] : path.split("\\.");
            this.mask = Objects.requireNonNull(mask, "mask");
        }

        private int index() {
            return index;
        }

        private String name() {
            return name;
        }

        private RiskMaskStrategy mask() {
            return mask;
        }

        private Object extract(Object argument) {
            if (argument == null || segments.length == 0) {
                return argument;
            }
            MethodHandle[] handles = handleCache.computeIfAbsent(argument.getClass(), this::resolveChain);
            if (handles.length == 0) {
                return null;
            }
            Object current = argument;
            try {
                for (MethodHandle handle : handles) {
                    if (current == null) {
                        return null;
                    }
                    current = handle.invoke(current);
                }
                return current;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private MethodHandle[] resolveChain(Class<?> rootType) {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            MethodHandle[] handles = new MethodHandle[segments.length];
            Class<?> currentType = rootType;
            for (int i = 0; i < segments.length; i++) {
                Method getter = findAccessor(currentType, segments[i]);
                if (getter == null) {
                    return new MethodHandle[0];
                }
                try {
                    handles[i] = lookup.unreflect(getter);
                } catch (IllegalAccessException exception) {
                    return new MethodHandle[0];
                }
                currentType = getter.getReturnType();
            }
            return handles;
        }

        private static Method findAccessor(Class<?> type, String property) {
            try {
                return type.getMethod(property);
            } catch (NoSuchMethodException ignored) {
                // try JavaBean getter
            }
            String capitalized = Character.toUpperCase(property.charAt(0)) + property.substring(1);
            try {
                return type.getMethod("get" + capitalized);
            } catch (NoSuchMethodException ignored) {
                // try boolean isXxx
            }
            try {
                return type.getMethod("is" + capitalized);
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }
    }
}
