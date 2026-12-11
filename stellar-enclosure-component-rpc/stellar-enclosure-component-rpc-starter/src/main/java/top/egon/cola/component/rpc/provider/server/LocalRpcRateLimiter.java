package top.egon.cola.component.rpc.provider.server;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Self-contained single-node smooth token-bucket rate limiter for RPC provider physical admission.
 *
 * <p>Uses bounded in-memory buckets with zero external store dependency so RPC providers protect
 * process capacity locally without per-request Redis RTT.</p>
 */
final class LocalRpcRateLimiter {

    private static final int DEFAULT_MAX_BUCKETS = 65_536;

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final LongSupplier nanoClock;
    private final int maxBuckets;

    LocalRpcRateLimiter() {
        this(System::nanoTime, DEFAULT_MAX_BUCKETS);
    }

    LocalRpcRateLimiter(LongSupplier nanoClock, int maxBuckets) {
        this.nanoClock = nanoClock;
        this.maxBuckets = Math.max(1, maxBuckets);
    }

    boolean tryAcquire(String key, long capacity, Duration window) {
        long windowNanos = Math.max(1L, window.toNanos());
        long nowNanos = nanoClock.getAsLong();
        Bucket bucket = buckets.computeIfAbsent(key, ignored -> {
            evictIfNeeded(nowNanos);
            return new Bucket(capacity, windowNanos, nowNanos);
        });
        return bucket.tryConsume(capacity, windowNanos, nowNanos);
    }

    private void evictIfNeeded(long nowNanos) {
        if (buckets.size() < maxBuckets) {
            return;
        }
        Iterator<Map.Entry<String, Bucket>> iterator = buckets.entrySet().iterator();
        int removed = 0;
        int targetRemovals = Math.max(1, maxBuckets / 8);
        while (iterator.hasNext() && removed < targetRemovals) {
            Map.Entry<String, Bucket> entry = iterator.next();
            if (entry.getValue().isIdle(nowNanos)) {
                iterator.remove();
                removed++;
            }
        }
        if (buckets.size() >= maxBuckets) {
            Iterator<Map.Entry<String, Bucket>> fallback = buckets.entrySet().iterator();
            while (fallback.hasNext() && buckets.size() >= maxBuckets) {
                fallback.next();
                fallback.remove();
            }
        }
    }

    private static final class Bucket {

        private double tokens;
        private long lastRefillNanos;
        private long windowNanos;

        private Bucket(long capacity, long windowNanos, long nowNanos) {
            this.tokens = capacity;
            this.windowNanos = windowNanos;
            this.lastRefillNanos = nowNanos;
        }

        private synchronized boolean tryConsume(long capacity, long windowNanos, long nowNanos) {
            this.windowNanos = windowNanos;
            long elapsed = Math.max(0L, nowNanos - lastRefillNanos);
            if (elapsed > 0L) {
                double added = ((double) elapsed / (double) windowNanos) * (double) capacity;
                if (added > 0.0d) {
                    tokens = Math.min((double) capacity, tokens + added);
                    lastRefillNanos = nowNanos;
                }
            }
            if (tokens >= 1.0d) {
                tokens -= 1.0d;
                return true;
            }
            return false;
        }

        private synchronized boolean isIdle(long nowNanos) {
            return Math.max(0L, nowNanos - lastRefillNanos) >= Math.max(windowNanos * 2L, 60_000_000_000L);
        }
    }
}
