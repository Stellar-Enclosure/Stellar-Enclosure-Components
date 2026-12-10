package top.egon.cola.component.accessguard.store.local;

import top.egon.cola.component.accessguard.common.util.GuardHashes;
import top.egon.cola.component.accessguard.store.CidrRadixTrie;
import top.egon.cola.component.accessguard.store.DenyListStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bucketed copy-on-write local list store with atomic {@code replace()}, CIDR Radix Trie matching,
 * background expiration eviction, and sampled-LRU bounding under capacity pressure.
 */
final class LocalListStoreSupport {

    private static final int LRU_SAMPLE_SIZE = 8;

    private final Clock clock;
    private final int maxEntries;
    private final ConcurrentHashMap<BucketKey, ConcurrentHashMap<String, Instant>> buckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BucketKey, CidrBucket> cidrBuckets = new ConcurrentHashMap<>();
    private final AtomicInteger totalEntries = new AtomicInteger();

    LocalListStoreSupport(Clock clock, int maxEntries) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    boolean contains(String ruleId, String dataVersion, String keyHash) {
        BucketKey bucketKey = bucketKey(ruleId, dataVersion);
        GuardHashes.requireSha256Hex(keyHash);
        ConcurrentHashMap<String, Instant> bucket = buckets.get(bucketKey);
        if (bucket == null) {
            return false;
        }
        Instant expiry = bucket.get(keyHash);
        if (expiry == null) {
            return false;
        }
        if (!expiry.isAfter(clock.instant())) {
            if (bucket.remove(keyHash, expiry)) {
                totalEntries.decrementAndGet();
            }
            return false;
        }
        return true;
    }

    boolean containsEffective(String ruleId, String dataVersion, String keyHash, String clientIp) {
        if (clientIp != null && !clientIp.isBlank()) {
            if (matchesCidr(DenyListStore.GLOBAL_RULE_ID, dataVersion, clientIp)
                    || matchesCidr(ruleId, dataVersion, clientIp)) {
                return true;
            }
        }
        if (contains(ruleId, dataVersion, keyHash)) {
            return true;
        }
        if (!DenyListStore.GLOBAL_RULE_ID.equals(ruleId)
                && buckets.containsKey(new BucketKey(DenyListStore.GLOBAL_RULE_ID, dataVersion.trim()))) {
            return contains(DenyListStore.GLOBAL_RULE_ID, dataVersion, keyHash);
        }
        return false;
    }

    boolean matchesCidr(String ruleId, String dataVersion, String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        CidrBucket bucket = cidrBuckets.get(bucketKey(ruleId, dataVersion));
        if (bucket == null) {
            return false;
        }
        return bucket.trie.matches(clientIp, clock.instant());
    }

    void addCidr(String ruleId, String dataVersion, String ipOrCidr, Duration ttl) {
        BucketKey key = bucketKey(ruleId, dataVersion);
        String normalized = CidrRadixTrie.normalizeCidr(ipOrCidr);
        Instant expiry = expiry(ttl);
        cidrBuckets.compute(key, (ignored, existing) -> {
            CidrBucket bucket = existing == null ? new CidrBucket() : existing;
            bucket.put(normalized, expiry, clock.instant());
            return bucket;
        });
    }

    void removeCidr(String ruleId, String dataVersion, String ipOrCidr) {
        BucketKey key = bucketKey(ruleId, dataVersion);
        String normalized = CidrRadixTrie.normalizeCidr(ipOrCidr);
        cidrBuckets.computeIfPresent(key, (ignored, existing) -> {
            existing.remove(normalized, clock.instant());
            return existing.isEmpty() ? null : existing;
        });
    }

    void add(String ruleId, String dataVersion, String keyHash, Duration ttl) {
        BucketKey bucketKey = bucketKey(ruleId, dataVersion);
        GuardHashes.requireSha256Hex(keyHash);
        Instant expiry = expiry(ttl);
        ConcurrentHashMap<String, Instant> bucket = buckets.computeIfAbsent(bucketKey, ignored -> new ConcurrentHashMap<>());
        bucket.compute(keyHash, (ignored, existing) -> {
            if (existing == null) {
                reserve();
            }
            return expiry;
        });
    }

    void remove(String ruleId, String dataVersion, String keyHash) {
        BucketKey bucketKey = bucketKey(ruleId, dataVersion);
        GuardHashes.requireSha256Hex(keyHash);
        ConcurrentHashMap<String, Instant> bucket = buckets.get(bucketKey);
        if (bucket != null && bucket.remove(keyHash) != null) {
            totalEntries.decrementAndGet();
        }
    }

    /**
     * Atomically swaps the entire bucket map for {@code (ruleId, dataVersion)} so concurrent readers
     * never observe a half-cleared blacklist/whitelist during replacement.
     */
    synchronized void replace(String ruleId, String dataVersion, Set<String> keyHashes, Duration ttl) {
        BucketKey bucketKey = bucketKey(ruleId, dataVersion);
        Set<String> hashes = Set.copyOf(Objects.requireNonNull(keyHashes, "keyHashes"));
        hashes.forEach(GuardHashes::requireSha256Hex);
        Instant expiry = expiry(ttl);

        ConcurrentHashMap<String, Instant> replacement = new ConcurrentHashMap<>(Math.max(16, hashes.size()));
        for (String hash : hashes) {
            replacement.put(hash, expiry);
        }
        ConcurrentHashMap<String, Instant> previous = buckets.put(bucketKey, replacement);
        int previousSize = previous == null ? 0 : previous.size();
        totalEntries.addAndGet(replacement.size() - previousSize);
        while (totalEntries.get() > maxEntries) {
            if (evictExpired() > 0) {
                continue;
            }
            if (!evictSampledFromAnyBucket()) {
                break;
            }
        }
    }

    int evictExpired() {
        Instant now = clock.instant();
        AtomicInteger removed = new AtomicInteger();
        buckets.forEach((bucketKey, map) -> {
            map.forEach((hash, expiry) -> {
                if (!expiry.isAfter(now) && map.remove(hash, expiry)) {
                    totalEntries.decrementAndGet();
                    removed.incrementAndGet();
                }
            });
        });
        cidrBuckets.forEach((bucketKey, cidrBucket) -> cidrBucket.evictExpired(now));
        return removed.get();
    }

    int size() {
        return Math.max(0, totalEntries.get());
    }

    private void reserve() {
        while (true) {
            int current = totalEntries.get();
            if (current < maxEntries) {
                if (totalEntries.compareAndSet(current, current + 1)) {
                    return;
                }
                continue;
            }
            if (evictExpired() > 0) {
                continue;
            }
            if (!evictSampledFromAnyBucket()) {
                if (totalEntries.get() >= maxEntries) {
                    totalEntries.incrementAndGet();
                    return;
                }
            }
        }
    }

    private boolean evictSampledFromAnyBucket() {
        for (ConcurrentHashMap<String, Instant> map : buckets.values()) {
            if (map.isEmpty()) {
                continue;
            }
            String candidateKey = null;
            Instant earliestExpiry = null;
            int sampled = 0;
            Iterator<Map.Entry<String, Instant>> iterator = map.entrySet().iterator();
            while (iterator.hasNext() && sampled < LRU_SAMPLE_SIZE) {
                Map.Entry<String, Instant> entry = iterator.next();
                if (earliestExpiry == null || entry.getValue().isBefore(earliestExpiry)) {
                    earliestExpiry = entry.getValue();
                    candidateKey = entry.getKey();
                }
                sampled++;
            }
            if (candidateKey != null && map.remove(candidateKey, earliestExpiry)) {
                totalEntries.decrementAndGet();
                return true;
            }
        }
        return false;
    }

    private static BucketKey bucketKey(String ruleId, String dataVersion) {
        requireText(ruleId, "ruleId");
        requireText(dataVersion, "dataVersion");
        return new BucketKey(ruleId.trim(), dataVersion.trim());
    }

    private Instant expiry(Duration ttl) {
        Duration value = ttl == null ? Duration.ZERO : ttl;
        if (value.isNegative()) {
            throw new IllegalArgumentException("ttl must not be negative");
        }
        return value.isZero() ? Instant.MAX : clock.instant().plus(value);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private record BucketKey(String ruleId, String dataVersion) {
    }

    private static final class CidrBucket {
        private final ConcurrentHashMap<String, Instant> entries = new ConcurrentHashMap<>();
        private volatile CidrRadixTrie trie = CidrRadixTrie.EMPTY;

        synchronized void put(String cidr, Instant expiry, Instant now) {
            entries.put(cidr, expiry);
            trie = CidrRadixTrie.fromEntries(entries, now);
        }

        synchronized void remove(String cidr, Instant now) {
            entries.remove(cidr);
            trie = CidrRadixTrie.fromEntries(entries, now);
        }

        synchronized void evictExpired(Instant now) {
            boolean changed = entries.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
            if (changed) {
                trie = CidrRadixTrie.fromEntries(entries, now);
            }
        }

        boolean isEmpty() {
            return entries.isEmpty();
        }
    }
}
