package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.store.PenaltyKey;
import top.egon.cola.component.accessguard.store.PenaltyState;
import top.egon.cola.component.accessguard.store.PenaltyStore;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

public final class RedissonPenaltyStore implements PenaltyStore {

    private static final String CURRENT_SCRIPT = """
            -- access-guard:penalty:current
            local values = redis.call('HMGET', KEYS[1], 'violations', 'violationExpiresAt', 'penaltyExpiresAt')
            if not values[1] then return {} end
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            local violations = tonumber(values[1])
            local violationExpiresAt = tonumber(values[2])
            local penaltyExpiresAt = tonumber(values[3])
            if penaltyExpiresAt > 0 then
                if penaltyExpiresAt > nowMillis then
                    return {violations, 1, violationExpiresAt, penaltyExpiresAt}
                end
                redis.call('DEL', KEYS[1])
                return {}
            end
            if violationExpiresAt <= nowMillis then
                redis.call('DEL', KEYS[1])
                return {}
            end
            return {violations, 0, violationExpiresAt, 0}
            """;

    private static final String RECORD_SCRIPT = """
            -- access-guard:penalty:record
            local threshold = tonumber(ARGV[1])
            local violationTtlMillis = tonumber(ARGV[2])
            local penaltyTtlMillis = tonumber(ARGV[3])
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            local values = redis.call('HMGET', KEYS[1], 'violations', 'violationExpiresAt', 'penaltyExpiresAt')
            local violations = tonumber(values[1]) or 0
            local violationExpiresAt = tonumber(values[2]) or 0
            local penaltyExpiresAt = tonumber(values[3]) or 0
            if penaltyExpiresAt > 0 then
                if penaltyExpiresAt > nowMillis then
                    return {violations, 1, violationExpiresAt, penaltyExpiresAt}
                end
                violations = 0
                violationExpiresAt = 0
                penaltyExpiresAt = 0
            end
            if violationExpiresAt <= nowMillis then
                violations = 0
                violationExpiresAt = nowMillis + violationTtlMillis
            end
            violations = violations + 1
            penaltyExpiresAt = 0
            if violations >= threshold then
                penaltyExpiresAt = nowMillis + penaltyTtlMillis
            end
            redis.call('HSET', KEYS[1],
                    'violations', violations,
                    'violationExpiresAt', violationExpiresAt,
                    'penaltyExpiresAt', penaltyExpiresAt)
            local expiresAt = math.max(violationExpiresAt, penaltyExpiresAt)
            redis.call('PEXPIRE', KEYS[1], math.max(1, expiresAt - nowMillis))
            local active = 0
            if penaltyExpiresAt > nowMillis then active = 1 end
            return {violations, active, violationExpiresAt, penaltyExpiresAt}
            """;

    private final RedissonScriptExecutor scriptExecutor;
    private final AccessGuardRedisKeyFactory keyFactory;

    public RedissonPenaltyStore(RedissonClient client, AccessGuardRedisKeyFactory keyFactory) {
        this.scriptExecutor = new RedissonScriptExecutor(Objects.requireNonNull(client, "client"));
        this.keyFactory = Objects.requireNonNull(keyFactory, "keyFactory");
    }

    @Override
    public Optional<PenaltyState> current(PenaltyKey key) {
        Objects.requireNonNull(key, "key");
        List<?> values = eval(CURRENT_SCRIPT, key);
        return values.isEmpty() ? Optional.empty() : Optional.of(state(values));
    }

    @Override
    public CompletionStage<Optional<PenaltyState>> currentAsync(PenaltyKey key) {
        Objects.requireNonNull(key, "key");
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        CURRENT_SCRIPT,
                        RScript.ReturnType.LIST,
                        List.of(keyFactory.penalty(key.ruleId(), key.stateVersion(), key.keyHash())),
                        "PENALTY_STORE_FAILED")
                .thenApply(result -> {
                    List<?> values = asList(result);
                    return values.isEmpty() ? Optional.empty() : Optional.of(state(values));
                });
    }

    @Override
    public PenaltyState recordViolation(
            PenaltyKey key,
            long threshold,
            Duration violationTtl,
            Duration penaltyTtl
    ) {
        Objects.requireNonNull(key, "key");
        if (threshold <= 0) {
            throw new IllegalArgumentException("threshold must be positive");
        }
        long violationMillis = RedissonScriptExecutor.positiveMillis(violationTtl, "violationTtl");
        long penaltyMillis = RedissonScriptExecutor.positiveMillis(penaltyTtl, "penaltyTtl");
        return state(eval(RECORD_SCRIPT, key, threshold, violationMillis, penaltyMillis));
    }

    @Override
    public CompletionStage<PenaltyState> recordViolationAsync(
            PenaltyKey key,
            long threshold,
            Duration violationTtl,
            Duration penaltyTtl
    ) {
        Objects.requireNonNull(key, "key");
        if (threshold <= 0) {
            throw new IllegalArgumentException("threshold must be positive");
        }
        long violationMillis = RedissonScriptExecutor.positiveMillis(violationTtl, "violationTtl");
        long penaltyMillis = RedissonScriptExecutor.positiveMillis(penaltyTtl, "penaltyTtl");
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        RECORD_SCRIPT,
                        RScript.ReturnType.LIST,
                        List.of(keyFactory.penalty(key.ruleId(), key.stateVersion(), key.keyHash())),
                        "PENALTY_STORE_FAILED",
                        threshold,
                        violationMillis,
                        penaltyMillis)
                .thenApply(result -> state(asList(result)));
    }

    private List<?> eval(String script, PenaltyKey key, Object... arguments) {
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                script,
                RScript.ReturnType.LIST,
                List.of(keyFactory.penalty(key.ruleId(), key.stateVersion(), key.keyHash())),
                "PENALTY_STORE_FAILED",
                arguments);
        return asList(result);
    }

    private static List<?> asList(Object result) {
        if (result instanceof List<?> values) {
            return values;
        }
        throw new StoreOperationException("PENALTY_STORE_INVALID_RESPONSE");
    }

    private static PenaltyState state(List<?> values) {
        if (values.size() != 4) {
            throw new StoreOperationException("PENALTY_STORE_INVALID_RESPONSE");
        }
        long violations = RedissonScriptExecutor.number(values.get(0), "PENALTY_STORE_INVALID_RESPONSE");
        boolean active = RedissonScriptExecutor.number(values.get(1), "PENALTY_STORE_INVALID_RESPONSE") == 1L;
        Instant violationExpiresAt = Instant.ofEpochMilli(
                RedissonScriptExecutor.number(values.get(2), "PENALTY_STORE_INVALID_RESPONSE"));
        long penaltyMillis = RedissonScriptExecutor.number(values.get(3), "PENALTY_STORE_INVALID_RESPONSE");
        Instant penaltyExpiresAt = penaltyMillis == 0L ? null : Instant.ofEpochMilli(penaltyMillis);
        return new PenaltyState(violations, active, violationExpiresAt, penaltyExpiresAt);
    }
}
