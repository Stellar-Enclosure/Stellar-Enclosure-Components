package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.common.util.GuardHashes;
import top.egon.cola.component.accessguard.store.CidrRadixTrie;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ZSET-backed Redis list store support with:
 * <ul>
 *     <li>{@code EVALSHA} execution + automatic {@code NOSCRIPT} reload;</li>
 *     <li>Active bounded expiration pruning ({@code ZREMRANGEBYSCORE}) eliminating memory leaks;</li>
 *     <li>Chunked temporary-key + atomic {@code RENAME} {@code replace()} avoiding BigKey Lua limits and empty windows;</li>
 *     <li>IPv4/IPv6 CIDR Radix Trie matching backed by Redis ZSET + Pub/Sub invalidation;</li>
 *     <li>Optional bounded L1 local cache invalidated across cluster nodes via Redisson {@code RTopic}.</li>
 * </ul>
 */
final class RedissonListStoreSupport implements AutoCloseable {

    private static final long PERMANENT_SCORE = 9_007_199_254_740_991L;
    private static final int REPLACE_CHUNK_SIZE = 1000;

    private static final String CONTAINS_SCRIPT = """
            -- access-guard:list:contains:zset:v1
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                return 0
            end
            local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not score then return 0 end
            local expiresAt = tonumber(score)
            if expiresAt >= 9007199254740991 then return 9007199254740991 end
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            if expiresAt <= nowMillis then
                redis.call('ZREM', KEYS[1], ARGV[1])
                return 0
            end
            return expiresAt - nowMillis
            """;

    private static final String ADD_SCRIPT = """
            -- access-guard:list:add:zset:v1
            local ttlMillis = tonumber(ARGV[2])
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                redis.call('DEL', KEYS[1])
            end
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMillis)
            local expiresAt = 9007199254740991
            if ttlMillis > 0 then
                expiresAt = nowMillis + ttlMillis
            end
            redis.call('ZADD', KEYS[1], expiresAt, ARGV[1])
            return 1
            """;

    private static final String REMOVE_SCRIPT = """
            -- access-guard:list:remove:zset:v1
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                return 0
            end
            return redis.call('ZREM', KEYS[1], ARGV[1])
            """;

    private static final String REPLACE_CHUNK_SCRIPT = """
            -- access-guard:list:replace-chunk:zset:v1
            local ttlMillis = tonumber(ARGV[1])
            local expiresAt = 9007199254740991
            if ttlMillis > 0 then
                local now = redis.call('TIME')
                expiresAt = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) + ttlMillis
            end
            for index = 2, #ARGV do
                redis.call('ZADD', KEYS[1], expiresAt, ARGV[index])
            end
            return 1
            """;

    private static final String SWAP_SCRIPT = """
            -- access-guard:list:swap:zset:v1
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('RENAME', KEYS[1], KEYS[2])
            else
                redis.call('DEL', KEYS[2])
            end
            return 1
            """;

    private static final String LOAD_ACTIVE_ENTRIES_SCRIPT = """
            -- access-guard:list:load-active:zset:v1
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                return {}
            end
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMillis)
            return redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')
            """;

    private final RedissonClient client;
    private final RedissonScriptExecutor scriptExecutor;
    private final String invalidationTopicName;
    private final boolean l1CacheEnabled;
    private final long l1CacheTtlNanos;
    private final int l1CacheMaxEntries;
    private final ConcurrentHashMap<String, CacheEntry> l1Cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedTrie> cidrTrieCache = new ConcurrentHashMap<>();
    private volatile Integer topicListenerId;

    RedissonListStoreSupport(RedissonClient client) {
        this(client, null, false, Duration.ofSeconds(15), 10_000);
    }

    RedissonListStoreSupport(
            RedissonClient client,
            String invalidationTopicName,
            boolean l1CacheEnabled,
            Duration l1CacheTtl,
            int l1CacheMaxEntries
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.scriptExecutor = new RedissonScriptExecutor(client);
        this.invalidationTopicName = invalidationTopicName;
        this.l1CacheEnabled = l1CacheEnabled;
        this.l1CacheTtlNanos = (l1CacheTtl == null || l1CacheTtl.isNegative() || l1CacheTtl.isZero())
                ? Duration.ofSeconds(15).toNanos()
                : l1CacheTtl.toNanos();
        this.l1CacheMaxEntries = Math.max(100, l1CacheMaxEntries);
        subscribeInvalidation();
    }

    boolean contains(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        if (l1CacheEnabled) {
            Boolean cached = readL1(redisKey, keyHash);
            if (cached != null) {
                return cached;
            }
        }
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                CONTAINS_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_STORE_FAILED",
                keyHash);
        long remainingMillis = RedissonScriptExecutor.number(result, "LIST_STORE_INVALID_RESPONSE");
        boolean member = remainingMillis > 0L;
        if (l1CacheEnabled) {
            writeL1(redisKey, keyHash, member, remainingMillis);
        }
        return member;
    }

    CompletionStage<Boolean> containsAsync(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        if (l1CacheEnabled) {
            Boolean cached = readL1(redisKey, keyHash);
            if (cached != null) {
                return CompletableFuture.completedFuture(cached);
            }
        }
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        CONTAINS_SCRIPT,
                        RScript.ReturnType.LONG,
                        List.of(redisKey),
                        "LIST_STORE_FAILED",
                        keyHash)
                .thenApply(result -> {
                    long remainingMillis = RedissonScriptExecutor.number(result, "LIST_STORE_INVALID_RESPONSE");
                    boolean member = remainingMillis > 0L;
                    if (l1CacheEnabled) {
                        writeL1(redisKey, keyHash, member, remainingMillis);
                    }
                    return member;
                });
    }

    boolean matchesCidr(String cidrRedisKey, String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        CachedTrie cached = cidrTrieCache.get(cidrRedisKey);
        long nowNanos = System.nanoTime();
        if (cached != null && nowNanos - cached.loadedAtNanos() < l1CacheTtlNanos) {
            return cached.trie().matches(clientIp, Instant.now());
        }
        CidrRadixTrie trie = loadCidrTrie(cidrRedisKey);
        cidrTrieCache.put(cidrRedisKey, new CachedTrie(trie, nowNanos));
        return trie.matches(clientIp, Instant.now());
    }

    void addCidr(String cidrRedisKey, String ipOrCidr, Duration ttl) {
        String normalized = CidrRadixTrie.normalizeCidr(ipOrCidr);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                ADD_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(cidrRedisKey),
                "LIST_STORE_FAILED",
                normalized,
                ttlMillis(ttl));
        cidrTrieCache.remove(cidrRedisKey);
        publishInvalidation(cidrRedisKey);
    }

    void removeCidr(String cidrRedisKey, String ipOrCidr) {
        String normalized = CidrRadixTrie.normalizeCidr(ipOrCidr);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                REMOVE_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(cidrRedisKey),
                "LIST_STORE_FAILED",
                normalized);
        cidrTrieCache.remove(cidrRedisKey);
        publishInvalidation(cidrRedisKey);
    }

    void add(String redisKey, String keyHash, Duration ttl) {
        GuardHashes.requireSha256Hex(keyHash);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                ADD_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_STORE_FAILED",
                keyHash,
                ttlMillis(ttl));
        invalidateLocal(redisKey);
        publishInvalidation(redisKey);
    }

    void remove(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                REMOVE_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_STORE_FAILED",
                keyHash);
        invalidateLocal(redisKey);
        publishInvalidation(redisKey);
    }

    /**
     * Atomically replaces the entire list without a zero-entry gap and without hitting Lua ARGV limits:
     * writes chunks into a co-located temporary key {@code {redisKey}:tmp:<uuid>} and swaps via {@code RENAME}.
     */
    void replace(String redisKey, Set<String> keyHashes, Duration ttl) {
        Set<String> values = Set.copyOf(Objects.requireNonNull(keyHashes, "keyHashes"));
        values.forEach(GuardHashes::requireSha256Hex);
        long ttlMs = ttlMillis(ttl);

        if (values.isEmpty()) {
            scriptExecutor.eval(
                    RScript.Mode.READ_WRITE,
                    SWAP_SCRIPT,
                    RScript.ReturnType.LONG,
                    List.of(redisKey + ":nonexistent-swap-" + UUID.randomUUID(), redisKey),
                    "LIST_STORE_FAILED");
            invalidateLocal(redisKey);
            publishInvalidation(redisKey);
            return;
        }

        List<String> sorted = values.stream().sorted(Comparator.naturalOrder()).toList();
        // Use hash-tagged temp key sharing the same slot as redisKey on standalone & cluster
        String tempKey = "{" + redisKey + "}:tmp:" + UUID.randomUUID();
        boolean singleSlotMode = redisKey.indexOf('{') >= 0 && redisKey.indexOf('}') > redisKey.indexOf('{');
        String targetTempKey = singleSlotMode ? redisKey + ":tmp:" + UUID.randomUUID() : tempKey;
        try {
            for (int start = 0; start < sorted.size(); start += REPLACE_CHUNK_SIZE) {
                int end = Math.min(sorted.size(), start + REPLACE_CHUNK_SIZE);
                List<Object> chunkArgs = new ArrayList<>((end - start) + 1);
                chunkArgs.add(ttlMs);
                for (int i = start; i < end; i++) {
                    chunkArgs.add(sorted.get(i));
                }
                scriptExecutor.eval(
                        RScript.Mode.READ_WRITE,
                        REPLACE_CHUNK_SCRIPT,
                        RScript.ReturnType.LONG,
                        List.of(targetTempKey),
                        "LIST_STORE_FAILED",
                        chunkArgs.toArray());
            }
            scriptExecutor.eval(
                    RScript.Mode.READ_WRITE,
                    SWAP_SCRIPT,
                    RScript.ReturnType.LONG,
                    List.of(targetTempKey, redisKey),
                    "LIST_STORE_FAILED");
        } catch (RuntimeException exception) {
            try {
                client.getKeys().delete(targetTempKey);
            } catch (RuntimeException ignored) {
                // Best-effort cleanup of temp key on failure.
            }
            if (exception instanceof StoreOperationException storeException) {
                throw storeException;
            }
            throw new StoreOperationException("LIST_STORE_FAILED", exception);
        }
        invalidateLocal(redisKey);
        publishInvalidation(redisKey);
    }

    @Override
    public void close() {
        Integer listenerId = topicListenerId;
        if (listenerId != null && invalidationTopicName != null) {
            try {
                client.getTopic(invalidationTopicName, StringCodec.INSTANCE).removeListener(listenerId);
            } catch (RuntimeException ignored) {
                // Ignore shutdown race if client is already closed.
            }
            topicListenerId = null;
        }
    }

    private CidrRadixTrie loadCidrTrie(String cidrRedisKey) {
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                LOAD_ACTIVE_ENTRIES_SCRIPT,
                RScript.ReturnType.LIST,
                List.of(cidrRedisKey),
                "LIST_STORE_FAILED");
        if (!(result instanceof List<?> flat) || flat.isEmpty()) {
            return CidrRadixTrie.EMPTY;
        }
        Map<String, Instant> entries = new LinkedHashMap<>(flat.size() / 2);
        for (int i = 0; i + 1 < flat.size(); i += 2) {
            String cidr = String.valueOf(flat.get(i));
            long score = parseScore(flat.get(i + 1));
            Instant expiry = score >= PERMANENT_SCORE ? Instant.MAX : Instant.ofEpochMilli(score);
            entries.put(cidr, expiry);
        }
        return CidrRadixTrie.fromEntries(entries, Instant.now());
    }

    private static long parseScore(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return (long) Double.parseDouble(String.valueOf(value));
    }

    private Boolean readL1(String redisKey, String keyHash) {
        String cacheKey = redisKey + '#' + keyHash;
        CacheEntry entry = l1Cache.get(cacheKey);
        if (entry == null) {
            return null;
        }
        if (System.nanoTime() >= entry.expiresAtNanos()) {
            l1Cache.remove(cacheKey, entry);
            return null;
        }
        return entry.member();
    }

    private void writeL1(String redisKey, String keyHash, boolean member, long remainingMillis) {
        if (l1Cache.size() >= l1CacheMaxEntries) {
            l1Cache.clear();
        }
        long ttlNanos = l1CacheTtlNanos;
        if (member && remainingMillis > 0L && remainingMillis < PERMANENT_SCORE) {
            long itemNanos = remainingMillis > Long.MAX_VALUE / 1_000_000L
                    ? Long.MAX_VALUE
                    : remainingMillis * 1_000_000L;
            ttlNanos = Math.min(ttlNanos, itemNanos);
        }
        l1Cache.put(redisKey + '#' + keyHash, new CacheEntry(member, System.nanoTime() + ttlNanos));
    }

    private void invalidateLocal(String redisKey) {
        String prefix = redisKey + '#';
        l1Cache.keySet().removeIf(key -> key.startsWith(prefix));
        cidrTrieCache.remove(redisKey);
    }

    private void subscribeInvalidation() {
        if (invalidationTopicName == null || invalidationTopicName.isBlank()) {
            return;
        }
        try {
            RTopic topic = client.getTopic(invalidationTopicName, StringCodec.INSTANCE);
            this.topicListenerId = topic.addListener(String.class, (channel, invalidatedKey) -> {
                if (invalidatedKey != null) {
                    invalidateLocal(invalidatedKey);
                }
            });
        } catch (RuntimeException ignored) {
            // In mocked/unit-test environments without topic support, degrade cleanly to TTL-only expiry.
        }
    }

    private void publishInvalidation(String redisKey) {
        if (invalidationTopicName == null || invalidationTopicName.isBlank()) {
            return;
        }
        try {
            client.getTopic(invalidationTopicName, StringCodec.INSTANCE).publish(redisKey);
        } catch (RuntimeException ignored) {
            // Best-effort invalidation broadcast; TTL bounds staleness.
        }
    }

    private static long ttlMillis(Duration ttl) {
        Duration value = ttl == null ? Duration.ZERO : ttl;
        if (value.isNegative()) {
            throw new IllegalArgumentException("ttl must not be negative");
        }
        if (value.isZero()) {
            return 0L;
        }
        return Math.max(1L, value.toMillis());
    }

    private record CacheEntry(boolean member, long expiresAtNanos) {
    }

    private record CachedTrie(CidrRadixTrie trie, long loadedAtNanos) {
    }
}
