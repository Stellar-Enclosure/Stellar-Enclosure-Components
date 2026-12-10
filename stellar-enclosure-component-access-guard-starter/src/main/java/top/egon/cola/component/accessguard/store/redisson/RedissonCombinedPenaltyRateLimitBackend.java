package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.store.CombinedPenaltyRateLimitBackend;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * Single-RTT Redis Lua backend combining PenaltyBox check, RateLimit acquisition, and atomic
 * penalty violation recording using co-located Redis Cluster hash-tagged keys.
 */
public final class RedissonCombinedPenaltyRateLimitBackend implements CombinedPenaltyRateLimitBackend {

    /**
     * KEYS[1] = combined penalty key (same hash tag as KEYS[2])
     * KEYS[2] = combined rate-limit key (same hash tag as KEYS[1])
     * ARGV[1] = algorithm code (0=TOKEN_BUCKET, 1=LEAKY_BUCKET, 2=SLIDING_WINDOW, 3=SLIDING_WINDOW_COUNTER)
     * ARGV[2] = capacity
     * ARGV[3] = refillTokens
     * ARGV[4] = refillPeriodMillis
     * ARGV[5] = requestedTokens
     * ARGV[6] = idleTtlMillis
     * ARGV[7] = penaltyThreshold
     * ARGV[8] = violationTtlMillis
     * ARGV[9] = penaltyTtlMillis
     *
     * Returns {status, remaining, retryAfterMillis}
     *   status: 1 = ALLOWED, 2 = PENALTY_ACTIVE, 3 = RATE_LIMITED
     */
    private static final String COMBINED_SCRIPT = """
            -- access-guard:combined:penalty-and-rate-limit:v1
            local algo = tonumber(ARGV[1])
            local capacity = tonumber(ARGV[2])
            local refillTokens = tonumber(ARGV[3])
            local periodMillis = tonumber(ARGV[4])
            local requestedTokens = tonumber(ARGV[5])
            local idleTtlMillis = tonumber(ARGV[6])
            local threshold = tonumber(ARGV[7])
            local violationTtlMillis = tonumber(ARGV[8])
            local penaltyTtlMillis = tonumber(ARGV[9])

            local redisTime = redis.call('TIME')
            local nowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
            local nowMicros = tonumber(redisTime[1]) * 1000000 + tonumber(redisTime[2])

            -- 1. Check active PenaltyBox first
            local pValues = redis.call('HMGET', KEYS[1], 'violations', 'violationExpiresAt', 'penaltyExpiresAt')
            local pViolations = tonumber(pValues[1]) or 0
            local pViolationExpiresAt = tonumber(pValues[2]) or 0
            local pPenaltyExpiresAt = tonumber(pValues[3]) or 0
            if pPenaltyExpiresAt > 0 then
                if pPenaltyExpiresAt > nowMillis then
                    return {2, -1, pPenaltyExpiresAt - nowMillis}
                end
                redis.call('DEL', KEYS[1])
                pViolations = 0
                pViolationExpiresAt = 0
                pPenaltyExpiresAt = 0
            elseif pValues[1] and pViolationExpiresAt <= nowMillis then
                redis.call('DEL', KEYS[1])
                pViolations = 0
                pViolationExpiresAt = 0
            end

            -- 2. Evaluate RateLimit
            local allowed = 0
            local remaining = 0
            local retryAfterMillis = 0

            if algo == 0 then
                local periodMicros = periodMillis * 1000
                local st = redis.call('HMGET', KEYS[2], 'tokens', 'lastRefillMicros', 'capacity', 'refillTokens', 'refillPeriodMicros')
                local tokens = tonumber(st[1])
                local lastRefillMicros = tonumber(st[2])
                if not tokens or not lastRefillMicros
                        or tonumber(st[3]) ~= capacity or tonumber(st[4]) ~= refillTokens or tonumber(st[5]) ~= periodMicros then
                    tokens = capacity
                    lastRefillMicros = nowMicros
                else
                    local elapsed = math.max(0, nowMicros - lastRefillMicros)
                    local generated = math.floor((elapsed * refillTokens) / periodMicros)
                    if generated > 0 then
                        if tokens + generated >= capacity then
                            tokens = capacity
                            lastRefillMicros = nowMicros
                        else
                            tokens = tokens + generated
                            lastRefillMicros = lastRefillMicros + math.floor((generated * periodMicros) / refillTokens)
                        end
                    end
                end
                if tokens >= requestedTokens then
                    allowed = 1
                    tokens = tokens - requestedTokens
                else
                    local missing = requestedTokens - tokens
                    local requiredMicros = math.ceil((missing * periodMicros) / refillTokens)
                    retryAfterMillis = math.ceil(math.max(0, requiredMicros - math.max(0, nowMicros - lastRefillMicros)) / 1000)
                end
                remaining = tokens
                redis.call('HSET', KEYS[2], 'tokens', tokens, 'lastRefillMicros', lastRefillMicros,
                        'capacity', capacity, 'refillTokens', refillTokens, 'refillPeriodMicros', periodMicros)
                redis.call('PEXPIRE', KEYS[2], idleTtlMillis)
            elseif algo == 1 then
                local periodMicros = periodMillis * 1000
                local st = redis.call('HMGET', KEYS[2], 'level', 'lastLeakMicros', 'capacity', 'leakTokens', 'leakPeriodMicros')
                local level = tonumber(st[1])
                local lastLeakMicros = tonumber(st[2])
                if not level or not lastLeakMicros
                        or tonumber(st[3]) ~= capacity or tonumber(st[4]) ~= refillTokens or tonumber(st[5]) ~= periodMicros then
                    level = 0
                    lastLeakMicros = nowMicros
                else
                    local elapsed = math.max(0, nowMicros - lastLeakMicros)
                    local leaked = math.floor((elapsed * refillTokens) / periodMicros)
                    if leaked > 0 then
                        if leaked >= level then
                            level = 0
                            lastLeakMicros = nowMicros
                        else
                            level = level - leaked
                            lastLeakMicros = lastLeakMicros + math.floor((leaked * periodMicros) / refillTokens)
                        end
                    end
                end
                if level + requestedTokens <= capacity then
                    allowed = 1
                    level = level + requestedTokens
                else
                    local missing = level + requestedTokens - capacity
                    local requiredMicros = math.ceil((missing * periodMicros) / refillTokens)
                    retryAfterMillis = math.ceil(math.max(0, requiredMicros - math.max(0, nowMicros - lastLeakMicros)) / 1000)
                end
                remaining = capacity - level
                redis.call('HSET', KEYS[2], 'level', level, 'lastLeakMicros', lastLeakMicros,
                        'capacity', capacity, 'leakTokens', refillTokens, 'leakPeriodMicros', periodMicros)
                redis.call('PEXPIRE', KEYS[2], idleTtlMillis)
            elseif algo == 2 then
                local windowMicros = periodMillis * 1000
                local boundary = nowMicros - windowMicros
                if redis.call('TYPE', KEYS[2]).ok ~= 'zset' then
                    redis.call('DEL', KEYS[2])
                end
                redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', boundary)
                local count = redis.call('ZCARD', KEYS[2])
                if count < capacity then
                    local seq = count + 1
                    local member = tostring(nowMicros) .. ':' .. tostring(seq)
                    while redis.call('ZSCORE', KEYS[2], member) do
                        seq = seq + 1
                        member = tostring(nowMicros) .. ':' .. tostring(seq)
                    end
                    redis.call('ZADD', KEYS[2], nowMicros, member)
                    allowed = 1
                    remaining = capacity - count - 1
                else
                    local oldest = redis.call('ZRANGE', KEYS[2], 0, 0, 'WITHSCORES')
                    if oldest and oldest[2] then
                        retryAfterMillis = math.ceil(math.max(0, tonumber(oldest[2]) + windowMicros - nowMicros) / 1000)
                    end
                end
                redis.call('PEXPIRE', KEYS[2], idleTtlMillis)
            else
                local currentWindow = math.floor(nowMillis / periodMillis)
                local elapsedInWindow = nowMillis - currentWindow * periodMillis
                local st = redis.call('HMGET', KEYS[2], 'window', 'curr', 'prev', 'capacity', 'windowMillis')
                local storedWindow = tonumber(st[1])
                local curr = tonumber(st[2]) or 0
                local prev = tonumber(st[3]) or 0
                if not storedWindow or tonumber(st[4]) ~= capacity or tonumber(st[5]) ~= periodMillis then
                    storedWindow = currentWindow
                    curr = 0
                    prev = 0
                elseif currentWindow > storedWindow then
                    prev = (currentWindow == storedWindow + 1) and curr or 0
                    curr = 0
                    storedWindow = currentWindow
                end
                local prevWeight = (periodMillis - elapsedInWindow) / periodMillis
                local effective = curr + prev * prevWeight
                if effective + requestedTokens <= capacity then
                    curr = curr + requestedTokens
                    allowed = 1
                    remaining = math.max(0, math.floor(capacity - (effective + requestedTokens)))
                else
                    if prev > 0 then
                        local neededDecay = (effective + requestedTokens) - capacity
                        local waitMillis = math.ceil((neededDecay / prev) * periodMillis)
                        retryAfterMillis = math.min(periodMillis - elapsedInWindow, math.max(1, waitMillis))
                    else
                        retryAfterMillis = math.max(1, periodMillis - elapsedInWindow)
                    end
                end
                redis.call('HSET', KEYS[2], 'window', storedWindow, 'curr', curr, 'prev', prev,
                        'capacity', capacity, 'windowMillis', periodMillis)
                redis.call('PEXPIRE', KEYS[2], idleTtlMillis)
            end

            if allowed == 1 then
                return {1, remaining, 0}
            end

            -- 3. Atomically record rate-limit violation into PenaltyBox
            if pViolationExpiresAt <= nowMillis then
                pViolations = 0
                pViolationExpiresAt = nowMillis + violationTtlMillis
            end
            pViolations = pViolations + 1
            pPenaltyExpiresAt = 0
            if pViolations >= threshold then
                pPenaltyExpiresAt = nowMillis + penaltyTtlMillis
            end
            redis.call('HSET', KEYS[1],
                    'violations', pViolations,
                    'violationExpiresAt', pViolationExpiresAt,
                    'penaltyExpiresAt', pPenaltyExpiresAt)
            local expiresAt = math.max(pViolationExpiresAt, pPenaltyExpiresAt)
            redis.call('PEXPIRE', KEYS[1], math.max(1, expiresAt - nowMillis))
            return {3, remaining, retryAfterMillis}
            """;

    private final RedissonScriptExecutor scriptExecutor;
    private final AccessGuardRedisKeyFactory keyFactory;
    private final long idleTtlMillis;

    public RedissonCombinedPenaltyRateLimitBackend(
            RedissonClient client,
            AccessGuardRedisKeyFactory keyFactory,
            Duration idleTtl
    ) {
        this.scriptExecutor = new RedissonScriptExecutor(Objects.requireNonNull(client, "client"));
        this.keyFactory = Objects.requireNonNull(keyFactory, "keyFactory");
        this.idleTtlMillis = RedissonScriptExecutor.positiveMillis(idleTtl, "idleTtl");
    }

    @Override
    public CombinedDecision evaluate(
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig penaltyConfig,
            AdmissionConfig.RateLimitConfig rateLimitConfig
    ) {
        long periodMillis = RedissonScriptExecutor.positiveMillis(rateLimitConfig.refillPeriod(), "refillPeriod");
        long effectiveTtl = RedissonScriptExecutor.effectiveIdleTtlMillis(idleTtlMillis, periodMillis);
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                COMBINED_SCRIPT,
                RScript.ReturnType.LIST,
                keys(context, rateLimitConfig),
                "COMBINED_STORE_FAILED",
                rateLimitConfig.algorithm().getCode(),
                rateLimitConfig.capacity(),
                rateLimitConfig.refillTokens(),
                periodMillis,
                rateLimitConfig.requestedTokens(),
                effectiveTtl,
                penaltyConfig.threshold(),
                RedissonScriptExecutor.positiveMillis(penaltyConfig.violationTtl(), "violationTtl"),
                RedissonScriptExecutor.positiveMillis(penaltyConfig.penaltyTtl(), "penaltyTtl"));
        return decode(result);
    }

    @Override
    public CompletionStage<CombinedDecision> evaluateAsync(
            GuardContext context,
            AdmissionConfig.PenaltyBoxConfig penaltyConfig,
            AdmissionConfig.RateLimitConfig rateLimitConfig
    ) {
        long periodMillis = RedissonScriptExecutor.positiveMillis(rateLimitConfig.refillPeriod(), "refillPeriod");
        long effectiveTtl = RedissonScriptExecutor.effectiveIdleTtlMillis(idleTtlMillis, periodMillis);
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        COMBINED_SCRIPT,
                        RScript.ReturnType.LIST,
                        keys(context, rateLimitConfig),
                        "COMBINED_STORE_FAILED",
                        rateLimitConfig.algorithm().getCode(),
                        rateLimitConfig.capacity(),
                        rateLimitConfig.refillTokens(),
                        periodMillis,
                        rateLimitConfig.requestedTokens(),
                        effectiveTtl,
                        penaltyConfig.threshold(),
                        RedissonScriptExecutor.positiveMillis(penaltyConfig.violationTtl(), "violationTtl"),
                        RedissonScriptExecutor.positiveMillis(penaltyConfig.penaltyTtl(), "penaltyTtl"))
                .thenApply(RedissonCombinedPenaltyRateLimitBackend::decode);
    }

    private List<Object> keys(GuardContext context, AdmissionConfig.RateLimitConfig rateLimitConfig) {
        return List.of(
                keyFactory.combinedPenalty(context.ruleId(), context.stateVersion(), context.keyHash()),
                keyFactory.combinedRateLimit(
                        context.ruleId(), context.stateVersion(), context.keyHash(), rateLimitConfig.algorithm()));
    }

    private static CombinedDecision decode(Object result) {
        if (!(result instanceof List<?> values) || values.size() != 3) {
            throw new StoreOperationException("COMBINED_STORE_INVALID_RESPONSE");
        }
        long status = RedissonScriptExecutor.number(values.get(0), "COMBINED_STORE_INVALID_RESPONSE");
        long remaining = RedissonScriptExecutor.number(values.get(1), "COMBINED_STORE_INVALID_RESPONSE");
        long retryAfterMillis = RedissonScriptExecutor.number(values.get(2), "COMBINED_STORE_INVALID_RESPONSE");
        if (status == 1L) {
            return new CombinedDecision(true, GuardDecision.PASS, remaining, Duration.ZERO);
        }
        if (status == 2L) {
            return new CombinedDecision(
                    false, GuardDecision.PENALTY_ACTIVE, -1L, Duration.ofMillis(Math.max(0L, retryAfterMillis)));
        }
        if (status == 3L) {
            return new CombinedDecision(
                    false, GuardDecision.RATE_LIMITED, remaining, Duration.ofMillis(Math.max(0L, retryAfterMillis)));
        }
        throw new StoreOperationException("COMBINED_STORE_INVALID_RESPONSE");
    }
}
