package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.ratelimit.RateLimitAlgorithmStrategy;
import top.egon.cola.component.accessguard.policy.ratelimit.RateLimitAlgorithmStrategyFactory;
import top.egon.cola.component.accessguard.store.RateLimitBackend;
import top.egon.cola.component.accessguard.store.RateLimitDecision;
import top.egon.cola.component.accessguard.store.RateLimitRequest;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

public final class RedissonRateLimitBackend implements RateLimitBackend {

    /**
     * Smooth sub-period token bucket using microsecond Redis server time.
     * Supports capacity < refillTokens without discrete period truncation.
     */
    static final String TOKEN_BUCKET_SCRIPT = """
            -- access-guard:rate-limit:token-bucket:v2
            local capacity = tonumber(ARGV[1])
            local refillTokens = tonumber(ARGV[2])
            local refillPeriodMicros = tonumber(ARGV[3]) * 1000
            local requestedTokens = tonumber(ARGV[4])
            local idleTtlMillis = tonumber(ARGV[5])
            local redisTime = redis.call('TIME')
            local nowMicros = tonumber(redisTime[1]) * 1000000 + tonumber(redisTime[2])
            local state = redis.call('HMGET', KEYS[1], 'tokens', 'lastRefillMicros', 'capacity', 'refillTokens', 'refillPeriodMicros')
            local tokens = tonumber(state[1])
            local lastRefillMicros = tonumber(state[2])
            if not tokens
                    or not lastRefillMicros
                    or tonumber(state[3]) ~= capacity
                    or tonumber(state[4]) ~= refillTokens
                    or tonumber(state[5]) ~= refillPeriodMicros then
                tokens = capacity
                lastRefillMicros = nowMicros
            else
                local elapsed = math.max(0, nowMicros - lastRefillMicros)
                local generated = math.floor((elapsed * refillTokens) / refillPeriodMicros)
                if generated > 0 then
                    if tokens + generated >= capacity then
                        tokens = capacity
                        lastRefillMicros = nowMicros
                    else
                        tokens = tokens + generated
                        local consumedMicros = math.floor((generated * refillPeriodMicros) / refillTokens)
                        lastRefillMicros = lastRefillMicros + consumedMicros
                    end
                end
            end
            local allowed = 0
            local retryAfterMillis = 0
            if tokens >= requestedTokens then
                allowed = 1
                tokens = tokens - requestedTokens
            else
                local missing = requestedTokens - tokens
                local requiredMicros = math.ceil((missing * refillPeriodMicros) / refillTokens)
                local elapsedSinceRefill = math.max(0, nowMicros - lastRefillMicros)
                local waitMicros = math.max(0, requiredMicros - elapsedSinceRefill)
                retryAfterMillis = math.ceil(waitMicros / 1000)
            end
            redis.call('HSET', KEYS[1],
                    'tokens', tokens,
                    'lastRefillMicros', lastRefillMicros,
                    'capacity', capacity,
                    'refillTokens', refillTokens,
                    'refillPeriodMicros', refillPeriodMicros)
            redis.call('PEXPIRE', KEYS[1], idleTtlMillis)
            return {allowed, tokens, retryAfterMillis}
            """;

    /**
     * Smooth sub-period leaky bucket using microsecond Redis server time.
     */
    static final String LEAKY_BUCKET_SCRIPT = """
            -- access-guard:rate-limit:leaky-bucket:v2
            local capacity = tonumber(ARGV[1])
            local leakTokens = tonumber(ARGV[2])
            local leakPeriodMicros = tonumber(ARGV[3]) * 1000
            local requestedTokens = tonumber(ARGV[4])
            local idleTtlMillis = tonumber(ARGV[5])
            local redisTime = redis.call('TIME')
            local nowMicros = tonumber(redisTime[1]) * 1000000 + tonumber(redisTime[2])
            local state = redis.call('HMGET', KEYS[1], 'level', 'lastLeakMicros', 'capacity', 'leakTokens', 'leakPeriodMicros')
            local level = tonumber(state[1])
            local lastLeakMicros = tonumber(state[2])
            if not level
                    or not lastLeakMicros
                    or tonumber(state[3]) ~= capacity
                    or tonumber(state[4]) ~= leakTokens
                    or tonumber(state[5]) ~= leakPeriodMicros then
                level = 0
                lastLeakMicros = nowMicros
            else
                local elapsed = math.max(0, nowMicros - lastLeakMicros)
                local leaked = math.floor((elapsed * leakTokens) / leakPeriodMicros)
                if leaked > 0 then
                    if leaked >= level then
                        level = 0
                        lastLeakMicros = nowMicros
                    else
                        level = level - leaked
                        local consumedMicros = math.floor((leaked * leakPeriodMicros) / leakTokens)
                        lastLeakMicros = lastLeakMicros + consumedMicros
                    end
                end
            end
            local allowed = 0
            local retryAfterMillis = 0
            if level + requestedTokens <= capacity then
                allowed = 1
                level = level + requestedTokens
            else
                local missing = level + requestedTokens - capacity
                local requiredMicros = math.ceil((missing * leakPeriodMicros) / leakTokens)
                local elapsedSinceLeak = math.max(0, nowMicros - lastLeakMicros)
                local waitMicros = math.max(0, requiredMicros - elapsedSinceLeak)
                retryAfterMillis = math.ceil(waitMicros / 1000)
            end
            redis.call('HSET', KEYS[1],
                    'level', level,
                    'lastLeakMicros', lastLeakMicros,
                    'capacity', capacity,
                    'leakTokens', leakTokens,
                    'leakPeriodMicros', leakPeriodMicros)
            redis.call('PEXPIRE', KEYS[1], idleTtlMillis)
            return {allowed, capacity - level, retryAfterMillis}
            """;

    /**
     * Exact sliding window backed by a Redis ZSET (O(log N + M) bulk range prune in C instead of Lua LPOP loop).
     */
    static final String SLIDING_WINDOW_SCRIPT = """
            -- access-guard:rate-limit:sliding-window:v2
            local capacity = tonumber(ARGV[1])
            local windowMicros = tonumber(ARGV[3]) * 1000
            local idleTtlMillis = tonumber(ARGV[5])
            local redisTime = redis.call('TIME')
            local nowMicros = tonumber(redisTime[1]) * 1000000 + tonumber(redisTime[2])
            local boundary = nowMicros - windowMicros
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                redis.call('DEL', KEYS[1])
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', boundary)
            local count = redis.call('ZCARD', KEYS[1])
            local allowed = 0
            local remaining = 0
            local retryAfterMillis = 0
            if count < capacity then
                local seq = count + 1
                local member = tostring(nowMicros) .. ':' .. tostring(seq)
                while redis.call('ZSCORE', KEYS[1], member) do
                    seq = seq + 1
                    member = tostring(nowMicros) .. ':' .. tostring(seq)
                end
                redis.call('ZADD', KEYS[1], nowMicros, member)
                allowed = 1
                remaining = capacity - count - 1
            else
                local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
                if oldest and oldest[2] then
                    local oldestMicros = tonumber(oldest[2])
                    local waitMicros = math.max(0, oldestMicros + windowMicros - nowMicros)
                    retryAfterMillis = math.ceil(waitMicros / 1000)
                end
            end
            redis.call('PEXPIRE', KEYS[1], idleTtlMillis)
            return {allowed, remaining, retryAfterMillis}
            """;

    /**
     * O(1) memory & O(1) time weighted dual-window sliding counter for high-throughput endpoints.
     */
    static final String SLIDING_WINDOW_COUNTER_SCRIPT = """
            -- access-guard:rate-limit:sliding-window-counter:v1
            local capacity = tonumber(ARGV[1])
            local windowMillis = tonumber(ARGV[3])
            local requestedTokens = tonumber(ARGV[4])
            local idleTtlMillis = tonumber(ARGV[5])
            local redisTime = redis.call('TIME')
            local nowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
            local currentWindow = math.floor(nowMillis / windowMillis)
            local elapsedInWindow = nowMillis - currentWindow * windowMillis
            local state = redis.call('HMGET', KEYS[1], 'window', 'curr', 'prev', 'capacity', 'windowMillis')
            local storedWindow = tonumber(state[1])
            local curr = tonumber(state[2]) or 0
            local prev = tonumber(state[3]) or 0
            if not storedWindow
                    or tonumber(state[4]) ~= capacity
                    or tonumber(state[5]) ~= windowMillis then
                storedWindow = currentWindow
                curr = 0
                prev = 0
            elseif currentWindow > storedWindow then
                if currentWindow == storedWindow + 1 then
                    prev = curr
                else
                    prev = 0
                end
                curr = 0
                storedWindow = currentWindow
            end
            local prevWeight = (windowMillis - elapsedInWindow) / windowMillis
            local effective = curr + prev * prevWeight
            local allowed = 0
            local remaining = 0
            local retryAfterMillis = 0
            if effective + requestedTokens <= capacity then
                curr = curr + requestedTokens
                allowed = 1
                remaining = math.max(0, math.floor(capacity - (effective + requestedTokens)))
            else
                if prev > 0 then
                    local neededDecay = (effective + requestedTokens) - capacity
                    local waitMillis = math.ceil((neededDecay / prev) * windowMillis)
                    retryAfterMillis = math.min(windowMillis - elapsedInWindow, math.max(1, waitMillis))
                else
                    retryAfterMillis = math.max(1, windowMillis - elapsedInWindow)
                end
            end
            redis.call('HSET', KEYS[1],
                    'window', storedWindow,
                    'curr', curr,
                    'prev', prev,
                    'capacity', capacity,
                    'windowMillis', windowMillis)
            redis.call('PEXPIRE', KEYS[1], idleTtlMillis)
            return {allowed, remaining, retryAfterMillis}
            """;

    private final RedissonScriptExecutor scriptExecutor;
    private final AccessGuardRedisKeyFactory keyFactory;
    private final long idleTtlMillis;
    private final RateLimitAlgorithmStrategyFactory strategies;

    public RedissonRateLimitBackend(
            RedissonClient client,
            AccessGuardRedisKeyFactory keyFactory,
            Duration idleTtl
    ) {
        this.scriptExecutor = new RedissonScriptExecutor(Objects.requireNonNull(client, "client"));
        this.keyFactory = Objects.requireNonNull(keyFactory, "keyFactory");
        this.idleTtlMillis = RedissonScriptExecutor.positiveMillis(idleTtl, "idleTtl");
        this.strategies = new RateLimitAlgorithmStrategyFactory(List.of(
                new TokenBucketStrategy(),
                new LeakyBucketStrategy(),
                new SlidingWindowStrategy(),
                new SlidingWindowCounterStrategy()));
    }

    @Override
    public RateLimitDecision acquire(RateLimitRequest request) {
        return strategies.acquire(Objects.requireNonNull(request, "request"));
    }

    @Override
    public CompletionStage<RateLimitDecision> acquireAsync(RateLimitRequest request) {
        RateLimitRequest nonNull = Objects.requireNonNull(request, "request");
        String script = scriptFor(nonNull.algorithm());
        long periodMillis = RedissonScriptExecutor.positiveMillis(nonNull.refillPeriod(), "refillPeriod");
        long effectiveTtl = RedissonScriptExecutor.effectiveIdleTtlMillis(idleTtlMillis, periodMillis);
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        script,
                        RScript.ReturnType.LIST,
                        List.of(keyFactory.rateLimit(
                                nonNull.ruleId(), nonNull.stateVersion(), nonNull.keyHash(), nonNull.algorithm())),
                        "RATE_LIMIT_STORE_FAILED",
                        nonNull.capacity(),
                        nonNull.refillTokens(),
                        periodMillis,
                        nonNull.requestedTokens(),
                        effectiveTtl)
                .thenApply(RedissonRateLimitBackend::decodeDecision);
    }

    private RateLimitDecision execute(RateLimitRequest request, String script) {
        long periodMillis = RedissonScriptExecutor.positiveMillis(request.refillPeriod(), "refillPeriod");
        long effectiveTtl = RedissonScriptExecutor.effectiveIdleTtlMillis(idleTtlMillis, periodMillis);
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                script,
                RScript.ReturnType.LIST,
                List.of(keyFactory.rateLimit(
                        request.ruleId(), request.stateVersion(), request.keyHash(), request.algorithm())),
                "RATE_LIMIT_STORE_FAILED",
                request.capacity(),
                request.refillTokens(),
                periodMillis,
                request.requestedTokens(),
                effectiveTtl);
        return decodeDecision(result);
    }

    private static RateLimitDecision decodeDecision(Object result) {
        if (!(result instanceof List<?> values) || values.size() != 3) {
            throw new StoreOperationException("RATE_LIMIT_STORE_INVALID_RESPONSE");
        }
        boolean allowed = RedissonScriptExecutor.number(values.get(0), "RATE_LIMIT_STORE_INVALID_RESPONSE") == 1L;
        long remaining = RedissonScriptExecutor.number(values.get(1), "RATE_LIMIT_STORE_INVALID_RESPONSE");
        long retryAfterMillis = RedissonScriptExecutor.number(values.get(2), "RATE_LIMIT_STORE_INVALID_RESPONSE");
        return new RateLimitDecision(
                allowed,
                remaining,
                allowed ? Duration.ZERO : Duration.ofMillis(Math.max(0L, retryAfterMillis)));
    }

    private static String scriptFor(AdmissionConfig.RateLimitAlgorithm algorithm) {
        return switch (algorithm) {
            case TOKEN_BUCKET -> TOKEN_BUCKET_SCRIPT;
            case LEAKY_BUCKET -> LEAKY_BUCKET_SCRIPT;
            case SLIDING_WINDOW -> SLIDING_WINDOW_SCRIPT;
            case SLIDING_WINDOW_COUNTER -> SLIDING_WINDOW_COUNTER_SCRIPT;
        };
    }

    private abstract class RedisRateLimitStrategy implements RateLimitAlgorithmStrategy {

        protected abstract String script();

        @Override
        public RateLimitDecision acquire(RateLimitRequest request) {
            if (request.algorithm() != algorithm()) {
                throw new IllegalArgumentException(
                        "rate-limit algorithm mismatch: expected "
                                + algorithm() + " but was " + request.algorithm());
            }
            return execute(request, script());
        }
    }

    private final class TokenBucketStrategy extends RedisRateLimitStrategy {

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET;
        }

        @Override
        protected String script() {
            return TOKEN_BUCKET_SCRIPT;
        }
    }

    private final class LeakyBucketStrategy extends RedisRateLimitStrategy {

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.LEAKY_BUCKET;
        }

        @Override
        protected String script() {
            return LEAKY_BUCKET_SCRIPT;
        }
    }

    private final class SlidingWindowStrategy extends RedisRateLimitStrategy {

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.SLIDING_WINDOW;
        }

        @Override
        protected String script() {
            return SLIDING_WINDOW_SCRIPT;
        }
    }

    private final class SlidingWindowCounterStrategy extends RedisRateLimitStrategy {

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.SLIDING_WINDOW_COUNTER;
        }

        @Override
        protected String script() {
            return SLIDING_WINDOW_COUNTER_SCRIPT;
        }
    }
}
