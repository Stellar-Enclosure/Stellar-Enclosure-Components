package top.egon.cola.component.accessguard.store.local;

import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.ratelimit.RateLimitAlgorithmStrategy;
import top.egon.cola.component.accessguard.policy.ratelimit.RateLimitAlgorithmStrategyFactory;
import top.egon.cola.component.accessguard.store.RateLimitBackend;
import top.egon.cola.component.accessguard.store.RateLimitDecision;
import top.egon.cola.component.accessguard.store.RateLimitRequest;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

public final class LocalRateLimitBackend implements RateLimitBackend {

    private static final int LRU_SAMPLE_SIZE = 8;

    private final LongSupplier ticker;
    private final int maxEntries;
    private final long idleTtlNanos;
    private final AtomicInteger entryCount = new AtomicInteger();
    private final RateLimitAlgorithmStrategyFactory strategies;
    private final TokenBucketStrategy tokenBucketStrategy;
    private final LeakyBucketStrategy leakyBucketStrategy;
    private final SlidingWindowStrategy slidingWindowStrategy;
    private final SlidingWindowCounterStrategy slidingWindowCounterStrategy;

    public LocalRateLimitBackend(
            LongSupplier ticker,
            int maxEntries,
            Duration idleTtl) {
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        if (idleTtl == null || idleTtl.isZero() || idleTtl.isNegative()) {
            throw new IllegalArgumentException("idleTtl must be positive");
        }
        this.maxEntries = maxEntries;
        this.idleTtlNanos = idleTtl.toNanos();
        this.tokenBucketStrategy = new TokenBucketStrategy();
        this.leakyBucketStrategy = new LeakyBucketStrategy();
        this.slidingWindowStrategy = new SlidingWindowStrategy();
        this.slidingWindowCounterStrategy = new SlidingWindowCounterStrategy();
        this.strategies = new RateLimitAlgorithmStrategyFactory(List.of(
                tokenBucketStrategy,
                leakyBucketStrategy,
                slidingWindowStrategy,
                slidingWindowCounterStrategy));
    }

    @Override
    public RateLimitDecision acquire(RateLimitRequest request) {
        return strategies.acquire(request);
    }

    @Override
    public int evictExpired() {
        return strategies.evictExpired();
    }

    @Override
    public int size() {
        return strategies.size();
    }

    /**
     * Reserves a slot up to {@code maxEntries}. Under capacity pressure (e.g., key-flooding),
     * evicts expired entries first and falls back to sampled approximate LRU eviction instead of
     * throwing and causing DoS or fail-open bypass.
     */
    private void reserve(long now) {
        while (true) {
            int current = entryCount.get();
            if (current < maxEntries) {
                if (entryCount.compareAndSet(current, current + 1)) {
                    return;
                }
                continue;
            }
            if (evictExpired() > 0) {
                continue;
            }
            if (!evictSampledLru()) {
                // Concurrent eviction cleared or table is temporarily empty; retry CAS.
                if (entryCount.get() >= maxEntries) {
                    entryCount.incrementAndGet();
                    return;
                }
            }
        }
    }

    private boolean evictSampledLru() {
        return evictOldestFrom(tokenBucketStrategy.buckets, TokenBucket::lastAccessNanos)
                || evictOldestFrom(leakyBucketStrategy.buckets, LeakyBucket::lastAccessNanos)
                || evictOldestFrom(slidingWindowStrategy.windows, SlidingWindow::lastAccessNanos)
                || evictOldestFrom(slidingWindowCounterStrategy.counters, SlidingWindowCounter::lastAccessNanos);
    }

    private <T> boolean evictOldestFrom(
            ConcurrentHashMap<BucketKey, T> map,
            ToLongFunction<T> lastAccessExtractor
    ) {
        if (map.isEmpty()) {
            return false;
        }
        BucketKey oldestKey = null;
        T oldestValue = null;
        long oldestAccess = Long.MAX_VALUE;
        int sampled = 0;
        Iterator<Map.Entry<BucketKey, T>> iterator = map.entrySet().iterator();
        while (iterator.hasNext() && sampled < LRU_SAMPLE_SIZE) {
            Map.Entry<BucketKey, T> entry = iterator.next();
            long access = lastAccessExtractor.applyAsLong(entry.getValue());
            if (access < oldestAccess) {
                oldestAccess = access;
                oldestKey = entry.getKey();
                oldestValue = entry.getValue();
            }
            sampled++;
        }
        if (oldestKey != null && map.remove(oldestKey, oldestValue)) {
            release();
            return true;
        }
        return false;
    }

    private void release() {
        entryCount.decrementAndGet();
    }

    private long effectiveIdleTtlNanos(long periodNanos) {
        long minBound = periodNanos > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : periodNanos * 2L;
        return Math.max(idleTtlNanos, minBound);
    }

    private abstract class LocalStrategy implements RateLimitAlgorithmStrategy {

        protected void requireAlgorithm(RateLimitRequest request) {
            if (request.algorithm() != algorithm()) {
                throw new IllegalArgumentException(
                        "rate-limit algorithm mismatch: expected "
                                + algorithm() + " but was " + request.algorithm());
            }
        }
    }

    private final class TokenBucketStrategy extends LocalStrategy {

        private final ConcurrentHashMap<BucketKey, TokenBucket> buckets = new ConcurrentHashMap<>();

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.TOKEN_BUCKET;
        }

        @Override
        public RateLimitDecision acquire(RateLimitRequest request) {
            requireAlgorithm(request);
            long now = ticker.getAsLong();
            BucketKey key = BucketKey.from(request);
            AtomicReference<RateLimitDecision> result = new AtomicReference<>();
            buckets.compute(key, (ignored, current) -> {
                TokenBucket bucket = current;
                if (bucket == null) {
                    reserve(now);
                    bucket = TokenBucket.initial(request, now);
                } else if (!bucket.matches(request)) {
                    bucket = TokenBucket.initial(request, now);
                }
                TokenBucket refilled = bucket.refill(now);
                if (refilled.tokens() >= request.requestedTokens()) {
                    long remaining = refilled.tokens() - request.requestedTokens();
                    result.set(new RateLimitDecision(true, remaining, Duration.ZERO));
                    return refilled.withTokens(remaining, now);
                }
                long missing = request.requestedTokens() - refilled.tokens();
                long wait = smoothWaitNanos(
                        missing, refilled.refillPeriodNanos(), refilled.refillTokens(),
                        Math.max(0L, now - refilled.lastRefillNanos()));
                result.set(new RateLimitDecision(false, refilled.tokens(), Duration.ofNanos(wait)));
                return refilled.withLastAccess(now);
            });
            return result.get();
        }

        @Override
        public int evictExpired() {
            return evict(buckets, TokenBucket::lastAccessNanos, TokenBucket::refillPeriodNanos);
        }

        @Override
        public int size() {
            return buckets.size();
        }
    }

    private final class LeakyBucketStrategy extends LocalStrategy {

        private final ConcurrentHashMap<BucketKey, LeakyBucket> buckets = new ConcurrentHashMap<>();

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.LEAKY_BUCKET;
        }

        @Override
        public RateLimitDecision acquire(RateLimitRequest request) {
            requireAlgorithm(request);
            long now = ticker.getAsLong();
            BucketKey key = BucketKey.from(request);
            AtomicReference<RateLimitDecision> result = new AtomicReference<>();
            buckets.compute(key, (ignored, current) -> {
                LeakyBucket bucket = current;
                if (bucket == null) {
                    reserve(now);
                    bucket = LeakyBucket.initial(request, now);
                } else if (!bucket.matches(request)) {
                    bucket = LeakyBucket.initial(request, now);
                }
                LeakyBucket leaked = bucket.leak(now);
                if (leaked.level() + request.requestedTokens() <= leaked.capacity()) {
                    long level = leaked.level() + request.requestedTokens();
                    result.set(new RateLimitDecision(true, leaked.capacity() - level, Duration.ZERO));
                    return leaked.withLevel(level, now);
                }
                long missing = leaked.level() + request.requestedTokens() - leaked.capacity();
                long wait = smoothWaitNanos(
                        missing, leaked.leakPeriodNanos(), leaked.leakTokens(),
                        Math.max(0L, now - leaked.lastLeakNanos()));
                result.set(new RateLimitDecision(false, leaked.capacity() - leaked.level(), Duration.ofNanos(wait)));
                return leaked.withLastAccess(now);
            });
            return result.get();
        }

        @Override
        public int evictExpired() {
            return evict(buckets, LeakyBucket::lastAccessNanos, LeakyBucket::leakPeriodNanos);
        }

        @Override
        public int size() {
            return buckets.size();
        }
    }

    private final class SlidingWindowStrategy extends LocalStrategy {

        private final ConcurrentHashMap<BucketKey, SlidingWindow> windows = new ConcurrentHashMap<>();

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.SLIDING_WINDOW;
        }

        @Override
        public RateLimitDecision acquire(RateLimitRequest request) {
            requireAlgorithm(request);
            long now = ticker.getAsLong();
            BucketKey key = BucketKey.from(request);
            AtomicReference<RateLimitDecision> result = new AtomicReference<>();
            windows.compute(key, (ignored, current) -> {
                SlidingWindow window = current;
                if (window == null) {
                    reserve(now);
                    window = SlidingWindow.initial(request, now);
                } else if (!window.matches(request)) {
                    window = SlidingWindow.initial(request, now);
                }
                window.prune(now);
                if (window.count() < window.capacity()) {
                    window.add(now);
                    result.set(new RateLimitDecision(true, window.capacity() - window.count(), Duration.ZERO));
                } else {
                    long oldest = window.peekOldest();
                    long wait = Math.max(0L, safeSubtract(safeAdd(oldest, window.windowNanos()), now));
                    result.set(new RateLimitDecision(false, 0, Duration.ofNanos(wait)));
                }
                window.touch(now);
                return window;
            });
            return result.get();
        }

        @Override
        public int evictExpired() {
            return evict(windows, SlidingWindow::lastAccessNanos, SlidingWindow::windowNanos);
        }

        @Override
        public int size() {
            return windows.size();
        }
    }

    private final class SlidingWindowCounterStrategy extends LocalStrategy {

        private final ConcurrentHashMap<BucketKey, SlidingWindowCounter> counters = new ConcurrentHashMap<>();

        @Override
        public AdmissionConfig.RateLimitAlgorithm algorithm() {
            return AdmissionConfig.RateLimitAlgorithm.SLIDING_WINDOW_COUNTER;
        }

        @Override
        public RateLimitDecision acquire(RateLimitRequest request) {
            requireAlgorithm(request);
            long now = ticker.getAsLong();
            BucketKey key = BucketKey.from(request);
            AtomicReference<RateLimitDecision> result = new AtomicReference<>();
            counters.compute(key, (ignored, current) -> {
                SlidingWindowCounter counter = current;
                if (counter == null) {
                    reserve(now);
                    counter = SlidingWindowCounter.initial(request, now);
                } else if (!counter.matches(request)) {
                    counter = SlidingWindowCounter.initial(request, now);
                }
                result.set(counter.acquire(now, request.requestedTokens()));
                return counter;
            });
            return result.get();
        }

        @Override
        public int evictExpired() {
            return evict(counters, SlidingWindowCounter::lastAccessNanos, SlidingWindowCounter::windowNanos);
        }

        @Override
        public int size() {
            return counters.size();
        }
    }

    private <T> int evict(
            ConcurrentHashMap<BucketKey, T> states,
            ToLongFunction<T> lastAccess,
            ToLongFunction<T> periodExtractor) {
        long now = ticker.getAsLong();
        AtomicInteger removed = new AtomicInteger();
        states.forEach((key, state) -> {
            long ttl = effectiveIdleTtlNanos(periodExtractor.applyAsLong(state));
            if (now - lastAccess.applyAsLong(state) >= ttl && states.remove(key, state)) {
                release();
                removed.incrementAndGet();
            }
        });
        return removed.get();
    }

    /**
     * Smoothly computes floor(elapsed * rateTokens / ratePeriod) without 64-bit overflow.
     */
    private static long smoothGenerated(long elapsed, long rateTokens, long ratePeriod) {
        if (elapsed <= 0 || rateTokens <= 0 || ratePeriod <= 0) {
            return 0L;
        }
        if (elapsed <= Long.MAX_VALUE / rateTokens) {
            return (elapsed * rateTokens) / ratePeriod;
        }
        long wholePeriods = elapsed / ratePeriod;
        long remainder = elapsed % ratePeriod;
        long fromWhole = safeMultiply(wholePeriods, rateTokens);
        long fromRem = (long) (((double) remainder * (double) rateTokens) / (double) ratePeriod);
        return safeAdd(fromWhole, fromRem);
    }

    /**
     * Smoothly computes floor(tokens * ratePeriod / rateTokens) without 64-bit overflow.
     */
    private static long smoothConsumedTime(long tokens, long ratePeriod, long rateTokens) {
        if (tokens <= 0 || ratePeriod <= 0 || rateTokens <= 0) {
            return 0L;
        }
        if (tokens <= Long.MAX_VALUE / ratePeriod) {
            return (tokens * ratePeriod) / rateTokens;
        }
        long whole = tokens / rateTokens;
        long rem = tokens % rateTokens;
        long fromWhole = safeMultiply(whole, ratePeriod);
        long fromRem = (long) (((double) rem * (double) ratePeriod) / (double) rateTokens);
        return safeAdd(fromWhole, fromRem);
    }

    /**
     * Smoothly computes wait time = max(0, ceil(missing * period / rateTokens) - elapsedSinceRefill).
     */
    private static long smoothWaitNanos(long missing, long periodNanos, long rateTokens, long elapsedSinceRefill) {
        if (missing <= 0) {
            return 0L;
        }
        long required;
        if (missing <= Long.MAX_VALUE / periodNanos) {
            long product = missing * periodNanos;
            required = divideCeiling(product, rateTokens);
        } else {
            double exact = Math.ceil(((double) missing * (double) periodNanos) / (double) rateTokens);
            required = exact >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) exact;
        }
        return Math.max(0L, safeSubtract(required, elapsedSinceRefill));
    }

    private static long divideCeiling(long value, long divisor) {
        if (value <= 0) {
            return 0;
        }
        return value > Long.MAX_VALUE - divisor + 1
                ? Long.MAX_VALUE / divisor
                : (value + divisor - 1L) / divisor;
    }

    private static long safeMultiply(long left, long right) {
        if (left <= 0 || right <= 0) {
            return 0;
        }
        return left > Long.MAX_VALUE / right ? Long.MAX_VALUE : left * right;
    }

    private static long safeAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static long safeSubtract(long left, long right) {
        return left < right ? 0 : left - right;
    }

    private static long windowBoundary(long now, long windowNanos) {
        return now < Long.MIN_VALUE + windowNanos
                ? Long.MIN_VALUE
                : now - windowNanos;
    }

    private record BucketKey(String ruleId, String stateVersion, String keyHash) {

        private static BucketKey from(RateLimitRequest request) {
            return new BucketKey(request.ruleId(), request.stateVersion(), request.keyHash());
        }
    }

    private record TokenBucket(
            long tokens,
            long lastRefillNanos,
            long lastAccessNanos,
            long capacity,
            long refillTokens,
            long refillPeriodNanos) {

        private static TokenBucket initial(RateLimitRequest request, long now) {
            return new TokenBucket(
                    request.capacity(), now, now, request.capacity(),
                    request.refillTokens(), request.refillPeriod().toNanos());
        }

        private boolean matches(RateLimitRequest request) {
            return capacity == request.capacity()
                    && refillTokens == request.refillTokens()
                    && refillPeriodNanos == request.refillPeriod().toNanos();
        }

        private TokenBucket refill(long now) {
            long elapsed = Math.max(0L, now - lastRefillNanos);
            long generated = smoothGenerated(elapsed, refillTokens, refillPeriodNanos);
            if (generated <= 0) {
                return withLastAccess(now);
            }
            if (safeAdd(tokens, generated) >= capacity) {
                return new TokenBucket(capacity, now, now, capacity, refillTokens, refillPeriodNanos);
            }
            long consumedNanos = smoothConsumedTime(generated, refillPeriodNanos, refillTokens);
            long boundary = safeAdd(lastRefillNanos, consumedNanos);
            return new TokenBucket(
                    tokens + generated, boundary, now, capacity, refillTokens, refillPeriodNanos);
        }

        private TokenBucket withTokens(long value, long now) {
            return new TokenBucket(
                    value, lastRefillNanos, now, capacity, refillTokens, refillPeriodNanos);
        }

        private TokenBucket withLastAccess(long now) {
            return new TokenBucket(
                    tokens, lastRefillNanos, now, capacity, refillTokens, refillPeriodNanos);
        }
    }

    private record LeakyBucket(
            long level,
            long lastLeakNanos,
            long lastAccessNanos,
            long capacity,
            long leakTokens,
            long leakPeriodNanos) {

        private static LeakyBucket initial(RateLimitRequest request, long now) {
            return new LeakyBucket(
                    0, now, now, request.capacity(), request.refillTokens(),
                    request.refillPeriod().toNanos());
        }

        private boolean matches(RateLimitRequest request) {
            return capacity == request.capacity()
                    && leakTokens == request.refillTokens()
                    && leakPeriodNanos == request.refillPeriod().toNanos();
        }

        private LeakyBucket leak(long now) {
            long elapsed = Math.max(0L, now - lastLeakNanos);
            long leaked = smoothGenerated(elapsed, leakTokens, leakPeriodNanos);
            if (leaked <= 0) {
                return withLastAccess(now);
            }
            if (leaked >= level) {
                return new LeakyBucket(0, now, now, capacity, leakTokens, leakPeriodNanos);
            }
            long consumedNanos = smoothConsumedTime(leaked, leakPeriodNanos, leakTokens);
            long boundary = safeAdd(lastLeakNanos, consumedNanos);
            return new LeakyBucket(
                    level - leaked, boundary, now, capacity, leakTokens, leakPeriodNanos);
        }

        private LeakyBucket withLevel(long value, long now) {
            return new LeakyBucket(
                    value, lastLeakNanos, now, capacity, leakTokens, leakPeriodNanos);
        }

        private LeakyBucket withLastAccess(long now) {
            return new LeakyBucket(
                    level, lastLeakNanos, now, capacity, leakTokens, leakPeriodNanos);
        }
    }

    /**
     * Mutable in-place primitive {@code long[]} ring buffer owned by a single ConcurrentHashMap bin lock.
     * Eliminates per-request O(N) ArrayDeque copying and Long boxing.
     */
    private static final class SlidingWindow {

        private long[] ring;
        private int head;
        private int count;
        private long lastAccessNanos;
        private final long capacity;
        private final long windowNanos;

        private SlidingWindow(long capacity, long windowNanos, long now) {
            int initialSize = (int) Math.min(Math.max(16L, capacity), 1024L);
            this.ring = new long[initialSize];
            this.capacity = capacity;
            this.windowNanos = windowNanos;
            this.lastAccessNanos = now;
        }

        private static SlidingWindow initial(RateLimitRequest request, long now) {
            return new SlidingWindow(request.capacity(), request.refillPeriod().toNanos(), now);
        }

        private boolean matches(RateLimitRequest request) {
            return capacity == request.capacity()
                    && windowNanos == request.refillPeriod().toNanos();
        }

        private void prune(long now) {
            long boundary = windowBoundary(now, windowNanos);
            while (count > 0 && ring[head] <= boundary) {
                head++;
                if (head == ring.length) {
                    head = 0;
                }
                count--;
            }
        }

        private void add(long timestamp) {
            if (count == ring.length) {
                grow();
            }
            int tail = head + count;
            if (tail >= ring.length) {
                tail -= ring.length;
            }
            ring[tail] = timestamp;
            count++;
        }

        private void grow() {
            int maxCap = (int) Math.min(Integer.MAX_VALUE - 8, capacity);
            int nextSize = Math.min(maxCap, Math.max(ring.length * 2, count + 1));
            long[] next = new long[nextSize];
            int firstPart = Math.min(count, ring.length - head);
            System.arraycopy(ring, head, next, 0, firstPart);
            if (firstPart < count) {
                System.arraycopy(ring, 0, next, firstPart, count - firstPart);
            }
            ring = next;
            head = 0;
        }

        private long peekOldest() {
            return ring[head];
        }

        private int count() {
            return count;
        }

        private long capacity() {
            return capacity;
        }

        private long windowNanos() {
            return windowNanos;
        }

        private long lastAccessNanos() {
            return lastAccessNanos;
        }

        private void touch(long now) {
            this.lastAccessNanos = now;
        }
    }

    /**
     * O(1) memory & O(1) time weighted dual-window counter mutated in place under CHM bin lock.
     */
    private static final class SlidingWindowCounter {

        private final long capacity;
        private final long windowNanos;
        private long originNanos;
        private long currentWindowIndex;
        private long currentCount;
        private long previousCount;
        private long lastAccessNanos;

        private SlidingWindowCounter(long capacity, long windowNanos, long now) {
            this.capacity = capacity;
            this.windowNanos = windowNanos;
            this.originNanos = now;
            this.currentWindowIndex = 0L;
            this.lastAccessNanos = now;
        }

        private static SlidingWindowCounter initial(RateLimitRequest request, long now) {
            return new SlidingWindowCounter(request.capacity(), request.refillPeriod().toNanos(), now);
        }

        private boolean matches(RateLimitRequest request) {
            return capacity == request.capacity()
                    && windowNanos == request.refillPeriod().toNanos();
        }

        private RateLimitDecision acquire(long now, long requestedTokens) {
            this.lastAccessNanos = now;
            long elapsedFromOrigin = Math.max(0L, now - originNanos);
            long windowIndex = elapsedFromOrigin / windowNanos;
            long elapsedInWindow = elapsedFromOrigin % windowNanos;
            if (windowIndex > currentWindowIndex) {
                previousCount = (windowIndex == currentWindowIndex + 1) ? currentCount : 0L;
                currentCount = 0L;
                currentWindowIndex = windowIndex;
            }
            double prevWeight = (double) (windowNanos - elapsedInWindow) / (double) windowNanos;
            double effective = currentCount + previousCount * prevWeight;
            if (effective + requestedTokens <= capacity) {
                currentCount += requestedTokens;
                long remaining = Math.max(0L, (long) Math.floor(capacity - (effective + requestedTokens)));
                return new RateLimitDecision(true, remaining, Duration.ZERO);
            }
            long waitNanos;
            if (previousCount > 0) {
                double neededDecay = (effective + requestedTokens) - capacity;
                long decayWait = (long) Math.ceil((neededDecay / previousCount) * windowNanos);
                waitNanos = Math.min(windowNanos - elapsedInWindow, Math.max(1L, decayWait));
            } else {
                waitNanos = Math.max(1L, windowNanos - elapsedInWindow);
            }
            return new RateLimitDecision(false, 0L, Duration.ofNanos(waitNanos));
        }

        private long windowNanos() {
            return windowNanos;
        }

        private long lastAccessNanos() {
            return lastAccessNanos;
        }
    }
}
