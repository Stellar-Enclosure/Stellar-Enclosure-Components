package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared Redisson Lua script execution helper using SHA-1 {@code EVALSHA} with automatic
 * {@code NOSCRIPT} fallback to {@code EVAL}, supporting both synchronous and non-blocking async paths.
 */
final class RedissonScriptExecutor {

    private static final HexFormat HEX = HexFormat.of();
    private static final ConcurrentHashMap<String, String> SHA1_CACHE = new ConcurrentHashMap<>();

    private final RedissonClient client;

    RedissonScriptExecutor(RedissonClient client) {
        this.client = Objects.requireNonNull(client, "client");
    }

    Object eval(
            RScript.Mode mode,
            String script,
            RScript.ReturnType returnType,
            List<Object> keys,
            String errorCode,
            Object... args
    ) {
        String sha1 = sha1(script);
        RScript rScript = client.getScript(StringCodec.INSTANCE);
        try {
            Object result = rScript.evalSha(mode, sha1, returnType, keys, args);
            if (result != null) {
                return result;
            }
            return rScript.eval(mode, script, returnType, keys, args);
        } catch (RuntimeException exception) {
            if (isNoScript(exception)) {
                try {
                    return rScript.eval(mode, script, returnType, keys, args);
                } catch (StoreOperationException storeException) {
                    throw storeException;
                } catch (RuntimeException fallbackException) {
                    throw new StoreOperationException(errorCode, fallbackException);
                }
            }
            if (exception instanceof StoreOperationException storeException) {
                throw storeException;
            }
            throw new StoreOperationException(errorCode, exception);
        }
    }

    CompletionStage<Object> evalAsync(
            RScript.Mode mode,
            String script,
            RScript.ReturnType returnType,
            List<Object> keys,
            String errorCode,
            Object... args
    ) {
        String sha1 = sha1(script);
        RScript rScript = client.getScript(StringCodec.INSTANCE);
        try {
            return rScript.evalShaAsync(mode, sha1, returnType, keys, args)
                    .handle((value, throwable) -> new AsyncEvalOutcome(value, unwrap(throwable)))
                    .thenCompose(outcome -> {
                        if (outcome.failure() == null) {
                            return CompletableFuture.completedFuture(outcome.value());
                        }
                        if (isNoScript(outcome.failure())) {
                            return rScript.evalAsync(mode, script, returnType, keys, args)
                                    .handle((fallbackValue, fallbackError) -> {
                                        Throwable cause = unwrap(fallbackError);
                                        if (cause == null) {
                                            return fallbackValue;
                                        }
                                        if (cause instanceof StoreOperationException storeException) {
                                            throw storeException;
                                        }
                                        throw new StoreOperationException(errorCode, cause);
                                    });
                        }
                        if (outcome.failure() instanceof StoreOperationException storeException) {
                            return CompletableFuture.failedFuture(storeException);
                        }
                        return CompletableFuture.failedFuture(
                                new StoreOperationException(errorCode, outcome.failure()));
                    });
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(new StoreOperationException(errorCode, exception));
        }
    }

    static String sha1(String script) {
        return SHA1_CACHE.computeIfAbsent(script, RedissonScriptExecutor::computeSha1);
    }

    static long number(Object value, String invalidErrorCode) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof byte[] bytes) {
            try {
                return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
            } catch (NumberFormatException exception) {
                throw new StoreOperationException(invalidErrorCode, exception);
            }
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException exception) {
                throw new StoreOperationException(invalidErrorCode, exception);
            }
        }
        throw new StoreOperationException(invalidErrorCode);
    }

    static long positiveMillis(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return Math.max(1L, value.toMillis());
    }

    static long effectiveIdleTtlMillis(long configuredIdleTtlMillis, long periodMillis) {
        long minPeriodBound = periodMillis > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : periodMillis * 2L;
        return Math.max(configuredIdleTtlMillis, minPeriodBound);
    }

    private static boolean isNoScript(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            String message = cursor.getMessage();
            if (message != null && message.contains("NOSCRIPT")) {
                return true;
            }
            if (cursor instanceof RedisException && message != null && message.contains("No matching script")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException && throwable.getCause() != null) {
            return throwable.getCause();
        }
        return throwable;
    }

    private static String computeSha1(String script) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return HEX.formatHex(digest.digest(script.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-1 is unavailable", exception);
        }
    }

    private record AsyncEvalOutcome(Object value, Throwable failure) {
    }
}
