package top.egon.cola.component.accessguard.store.redisson;

import org.redisson.api.RScript;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.common.util.GuardHashes;
import top.egon.cola.component.accessguard.store.CidrRadixTrie;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * ZSET-backed Redis allow/deny list store with:
 * <ul>
 *     <li>Zero-RTT in-memory list mirror (up to {@code mirrorMaxEntries}) kept in sync across pods
 *         via Redisson {@code RTopic} incremental {@code ADD}/{@code REM}/{@code REP} events and
 *         periodic reconciliation;</li>
 *     <li>Overflow fallback to {@code EVALSHA} ZSET lookup with bounded TTL-capped L1 cache;</li>
 *     <li>IPv4/IPv6 CIDR Radix Trie matching backed by Redis ZSET + Pub/Sub invalidation;</li>
 *     <li>Chunked temporary-key + atomic {@code RENAME} {@code replace()} without BigKey stalls.</li>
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
            return expiresAt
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
            -- access-guard:list:load-active:zset:v2
            local limit = tonumber(ARGV[1])
            if redis.call('TYPE', KEYS[1]).ok ~= 'zset' then
                return {}
            end
            local now = redis.call('TIME')
            local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMillis)
            local count = redis.call('ZCARD', KEYS[1])
            if limit > 0 and count > limit then
                return {'__OVERFLOW__'}
            end
            return redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')
            """;

    private final RedissonClient client;
    private final RedissonScriptExecutor scriptExecutor;
    private final String syncTopicName;
    private final boolean mirrorEnabled;
    private final int mirrorMaxEntries;
    private final long mirrorSyncIntervalMillis;
    private final long l1CacheTtlNanos;
    private final int l1CacheMaxEntries;
    private final ConcurrentHashMap<String, MirrorScope> mirrors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CacheEntry> l1Cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedTrie> cidrTrieCache = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reconciler;
    private volatile Integer topicListenerId;

    RedissonListStoreSupport(RedissonClient client) {
        this(client, null, false, 500_000, Duration.ofSeconds(60), Duration.ofSeconds(15), 10_000);
    }

    RedissonListStoreSupport(
            RedissonClient client,
            String syncTopicName,
            boolean mirrorEnabled,
            int mirrorMaxEntries,
            Duration mirrorSyncInterval,
            Duration l1CacheTtl,
            int l1CacheMaxEntries
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.scriptExecutor = new RedissonScriptExecutor(client);
        this.syncTopicName = syncTopicName;
        this.mirrorEnabled = mirrorEnabled;
        this.mirrorMaxEntries = Math.max(100, mirrorMaxEntries);
        this.mirrorSyncIntervalMillis = (mirrorSyncInterval == null || mirrorSyncInterval.isNegative() || mirrorSyncInterval.isZero())
                ? 60_000L
                : mirrorSyncInterval.toMillis();
        this.l1CacheTtlNanos = (l1CacheTtl == null || l1CacheTtl.isNegative() || l1CacheTtl.isZero())
                ? Duration.ofSeconds(15).toNanos()
                : l1CacheTtl.toNanos();
        this.l1CacheMaxEntries = Math.max(100, l1CacheMaxEntries);
        subscribeSyncTopic();
        if (mirrorEnabled) {
            this.reconciler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "access-guard-list-mirror-reconciler");
                thread.setDaemon(true);
                return thread;
            });
            this.reconciler.scheduleWithFixedDelay(
                    this::reconcileMirrors,
                    this.mirrorSyncIntervalMillis,
                    this.mirrorSyncIntervalMillis,
                    TimeUnit.MILLISECONDS);
        } else {
            this.reconciler = null;
        }
    }

    boolean contains(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        if (mirrorEnabled) {
            MirrorScope scope = getOrLoadMirror(redisKey);
            if (scope != null && !scope.overflowed) {
                return scope.contains(keyHash, System.currentTimeMillis());
            }
        }
        Boolean cached = readL1(redisKey, keyHash);
        if (cached != null) {
            return cached;
        }
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                CONTAINS_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_CONTAINS_FAILED",
                keyHash);
        long remainingMillis = asLong(result);
        boolean member = remainingMillis > 0L;
        writeL1(redisKey, keyHash, member, remainingMillis);
        return member;
    }

    CompletionStage<Boolean> containsAsync(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        if (mirrorEnabled) {
            MirrorScope existing = mirrors.get(redisKey);
            if (existing != null && !existing.overflowed && !existing.isStale(mirrorSyncIntervalMillis)) {
                return CompletableFuture.completedFuture(existing.contains(keyHash, System.currentTimeMillis()));
            }
            MirrorScope loaded = getOrLoadMirror(redisKey);
            if (loaded != null && !loaded.overflowed) {
                return CompletableFuture.completedFuture(loaded.contains(keyHash, System.currentTimeMillis()));
            }
        }
        Boolean cached = readL1(redisKey, keyHash);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        return scriptExecutor.evalAsync(
                        RScript.Mode.READ_WRITE,
                        CONTAINS_SCRIPT,
                        RScript.ReturnType.LONG,
                        List.of(redisKey),
                        "LIST_CONTAINS_FAILED",
                        keyHash)
                .thenApply(result -> {
                    long remainingMillis = asLong(result);
                    boolean member = remainingMillis > 0L;
                    writeL1(redisKey, keyHash, member, remainingMillis);
                    return member;
                });
    }

    void add(String redisKey, String keyHash, Duration ttl) {
        GuardHashes.requireSha256Hex(keyHash);
        long ttlMillis = validateTtlMillis(ttl);
        Object result = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                ADD_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_ADD_FAILED",
                keyHash,
                String.valueOf(ttlMillis));
        long expiresAtMillis = asLong(result);
        applyLocalAdd(redisKey, keyHash, expiresAtMillis > 0L ? expiresAtMillis : PERMANENT_SCORE);
        publishSync("ADD|" + redisKey + "|" + keyHash + "|" + (expiresAtMillis > 0L ? expiresAtMillis : PERMANENT_SCORE));
    }

    void remove(String redisKey, String keyHash) {
        GuardHashes.requireSha256Hex(keyHash);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                REMOVE_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(redisKey),
                "LIST_REMOVE_FAILED",
                keyHash);
        applyLocalRemove(redisKey, keyHash);
        publishSync("REM|" + redisKey + "|" + keyHash);
    }

    void replace(String redisKey, Set<String> keyHashes, Duration ttl) {
        Objects.requireNonNull(keyHashes, "keyHashes");
        long ttlMillis = validateTtlMillis(ttl);
        List<String> validHashes = new ArrayList<>(keyHashes.size());
        for (String keyHash : keyHashes) {
            validHashes.add(GuardHashes.requireSha256Hex(keyHash));
        }
        if (validHashes.isEmpty()) {
            try {
                client.getKeys().delete(redisKey);
            } catch (RuntimeException exception) {
                throw new StoreOperationException("LIST_REPLACE_FAILED", exception);
            }
            applyLocalReplace(redisKey);
            publishSync("REP|" + redisKey);
            return;
        }
        String tempKey = redisKey + ":tmp:" + UUID.randomUUID();
        try {
            for (int start = 0; start < validHashes.size(); start += REPLACE_CHUNK_SIZE) {
                int end = Math.min(start + REPLACE_CHUNK_SIZE, validHashes.size());
                Object[] values = new Object[1 + (end - start)];
                values[0] = String.valueOf(ttlMillis);
                for (int i = start; i < end; i++) {
                    values[1 + (i - start)] = validHashes.get(i);
                }
                scriptExecutor.eval(
                        RScript.Mode.READ_WRITE,
                        REPLACE_CHUNK_SCRIPT,
                        RScript.ReturnType.LONG,
                        List.of(tempKey),
                        "LIST_REPLACE_FAILED",
                        values);
            }
            scriptExecutor.eval(
                    RScript.Mode.READ_WRITE,
                    SWAP_SCRIPT,
                    RScript.ReturnType.LONG,
                    List.of(tempKey, redisKey),
                    "LIST_REPLACE_FAILED");
        } catch (RuntimeException exception) {
            try {
                client.getKeys().delete(tempKey);
            } catch (RuntimeException ignored) {
                // Best effort cleanup of temp staging key.
            }
            throw exception;
        }
        applyLocalReplace(redisKey);
        publishSync("REP|" + redisKey);
    }

    boolean matchesCidr(String cidrRedisKey, String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        CachedTrie cached = cidrTrieCache.get(cidrRedisKey);
        long nowNanos = System.nanoTime();
        if (cached != null && nowNanos < cached.expiresAtNanos()) {
            return cached.trie().matches(clientIp, java.time.Instant.now());
        }
        CidrRadixTrie rebuilt = loadCidrTrie(cidrRedisKey);
        cidrTrieCache.put(cidrRedisKey, new CachedTrie(rebuilt, nowNanos + l1CacheTtlNanos));
        return rebuilt.matches(clientIp, java.time.Instant.now());
    }

    void addCidr(String cidrRedisKey, String ipOrCidr, Duration ttl) {
        String normalized = normalizeCidr(ipOrCidr);
        long ttlMillis = validateTtlMillis(ttl);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                ADD_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(cidrRedisKey),
                "LIST_ADD_CIDR_FAILED",
                normalized,
                String.valueOf(ttlMillis));
        cidrTrieCache.remove(cidrRedisKey);
        publishSync("REP|" + cidrRedisKey);
    }

    void removeCidr(String cidrRedisKey, String ipOrCidr) {
        String normalized = normalizeCidr(ipOrCidr);
        scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                REMOVE_SCRIPT,
                RScript.ReturnType.LONG,
                List.of(cidrRedisKey),
                "LIST_REMOVE_CIDR_FAILED",
                normalized);
        cidrTrieCache.remove(cidrRedisKey);
        publishSync("REP|" + cidrRedisKey);
    }

    private MirrorScope getOrLoadMirror(String redisKey) {
        MirrorScope existing = mirrors.get(redisKey);
        if (existing != null && !existing.isStale(mirrorSyncIntervalMillis)) {
            return existing;
        }
        return mirrors.compute(redisKey, (key, current) -> {
            if (current != null && !current.isStale(mirrorSyncIntervalMillis)) {
                return current;
            }
            return loadMirrorFromRedis(key);
        });
    }

    private MirrorScope loadMirrorFromRedis(String redisKey) {
        Object raw = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                LOAD_ACTIVE_ENTRIES_SCRIPT,
                RScript.ReturnType.LIST,
                List.of(redisKey),
                "LIST_MIRROR_LOAD_FAILED",
                String.valueOf(mirrorMaxEntries));
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return MirrorScope.loaded(new ConcurrentHashMap<>(), System.currentTimeMillis());
        }
        if (list.size() == 1 && "__OVERFLOW__".equals(String.valueOf(list.get(0)))) {
            return MirrorScope.overflowed(System.currentTimeMillis());
        }
        ConcurrentHashMap<String, Long> entries = new ConcurrentHashMap<>(Math.max(16, list.size() / 2));
        for (int i = 0; i + 1 < list.size(); i += 2) {
            String member = String.valueOf(list.get(i));
            long score = parseScore(list.get(i + 1));
            entries.put(member, score);
        }
        return MirrorScope.loaded(entries, System.currentTimeMillis());
    }

    private void reconcileMirrors() {
        long nowMillis = System.currentTimeMillis();
        for (Map.Entry<String, MirrorScope> entry : mirrors.entrySet()) {
            MirrorScope scope = entry.getValue();
            if (!scope.overflowed) {
                scope.pruneExpired(nowMillis);
            }
            if (scope.isStale(mirrorSyncIntervalMillis)) {
                try {
                    mirrors.put(entry.getKey(), loadMirrorFromRedis(entry.getKey()));
                } catch (RuntimeException ignored) {
                    // Retain last-known-good mirror in memory if Redis is momentarily unreachable.
                }
            }
        }
    }

    private CidrRadixTrie loadCidrTrie(String cidrRedisKey) {
        Object raw = scriptExecutor.eval(
                RScript.Mode.READ_WRITE,
                LOAD_ACTIVE_ENTRIES_SCRIPT,
                RScript.ReturnType.LIST,
                List.of(cidrRedisKey),
                "LIST_LOAD_CIDR_FAILED",
                "0");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return CidrRadixTrie.EMPTY;
        }
        Map<String, java.time.Instant> entries = new LinkedHashMap<>();
        for (int i = 0; i + 1 < list.size(); i += 2) {
            Object entry = list.get(i);
            if (entry != null) {
                long score = parseScore(list.get(i + 1));
                java.time.Instant expiry = score >= PERMANENT_SCORE
                        ? java.time.Instant.MAX
                        : java.time.Instant.ofEpochMilli(score);
                try {
                    entries.put(CidrRadixTrie.normalizeCidr(entry.toString()), expiry);
                } catch (IllegalArgumentException ignored) {
                    // Ignore malformed CIDR entries in Redis rather than poisoning the entire trie.
                }
            }
        }
        return CidrRadixTrie.fromEntries(entries, java.time.Instant.now());
    }

    private void subscribeSyncTopic() {
        if (syncTopicName == null || syncTopicName.isBlank()) {
            return;
        }
        try {
            RTopic topic = client.getTopic(syncTopicName, StringCodec.INSTANCE);
            this.topicListenerId = topic.addListener(String.class, (channel, message) -> handleSyncMessage(message));
        } catch (RuntimeException ignored) {
            // If Pub/Sub listener registration fails, local mirrors still reconcile periodically.
        }
    }

    private void handleSyncMessage(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        if (message.startsWith("ADD|")) {
            String[] parts = message.split("\\|", 4);
            if (parts.length == 4) {
                applyLocalAdd(parts[1], parts[2], parseLongSafe(parts[3], PERMANENT_SCORE));
            }
            return;
        }
        if (message.startsWith("REM|")) {
            String[] parts = message.split("\\|", 3);
            if (parts.length == 3) {
                applyLocalRemove(parts[1], parts[2]);
            }
            return;
        }
        if (message.startsWith("REP|")) {
            applyLocalReplace(message.substring(4));
            return;
        }
        // Fallback for legacy single-key invalidation message
        applyLocalReplace(message);
    }

    private void applyLocalAdd(String redisKey, String member, long expiresAtMillis) {
        invalidateL1Scope(redisKey);
        MirrorScope scope = mirrors.get(redisKey);
        if (scope != null && !scope.overflowed) {
            if (scope.entries.size() >= mirrorMaxEntries && !scope.entries.containsKey(member)) {
                mirrors.put(redisKey, MirrorScope.overflowed(System.currentTimeMillis()));
            } else {
                scope.entries.put(member, expiresAtMillis);
            }
        }
    }

    private void applyLocalRemove(String redisKey, String member) {
        invalidateL1Scope(redisKey);
        MirrorScope scope = mirrors.get(redisKey);
        if (scope != null && !scope.overflowed) {
            scope.entries.remove(member);
        }
    }

    private void applyLocalReplace(String redisKey) {
        invalidateL1Scope(redisKey);
        mirrors.remove(redisKey);
        cidrTrieCache.remove(redisKey);
    }

    private void publishSync(String payload) {
        if (syncTopicName == null || syncTopicName.isBlank()) {
            return;
        }
        try {
            client.getTopic(syncTopicName, StringCodec.INSTANCE).publish(payload);
        } catch (RuntimeException ignored) {
            // Best-effort broadcast; remote mirrors reconcile periodically.
        }
    }

    private Boolean readL1(String redisKey, String keyHash) {
        CacheEntry entry = l1Cache.get(cacheKey(redisKey, keyHash));
        if (entry == null) {
            return null;
        }
        if (System.nanoTime() >= entry.expiresAtNanos()) {
            l1Cache.remove(cacheKey(redisKey, keyHash), entry);
            return null;
        }
        return entry.member();
    }

    private void writeL1(String redisKey, String keyHash, boolean member, long remainingMillis) {
        if (l1Cache.size() >= l1CacheMaxEntries) {
            evictL1Batch();
        }
        long ttlNanos = l1CacheTtlNanos;
        if (member && remainingMillis > 0L && remainingMillis < PERMANENT_SCORE) {
            long itemRemainingNanos = remainingMillis > (Long.MAX_VALUE / 1_000_000L)
                    ? Long.MAX_VALUE
                    : remainingMillis * 1_000_000L;
            ttlNanos = Math.min(ttlNanos, itemRemainingNanos);
        }
        l1Cache.put(cacheKey(redisKey, keyHash), new CacheEntry(member, System.nanoTime() + ttlNanos));
    }

    private void invalidateL1Scope(String redisKey) {
        String prefix = redisKey + '\0';
        l1Cache.keySet().removeIf(key -> key.startsWith(prefix));
    }

    private void evictL1Batch() {
        long now = System.nanoTime();
        l1Cache.entrySet().removeIf(entry -> now >= entry.getValue().expiresAtNanos());
        if (l1Cache.size() < l1CacheMaxEntries) {
            return;
        }
        int toRemove = Math.max(1, l1CacheMaxEntries / 10);
        int removed = 0;
        for (String key : l1Cache.keySet()) {
            if (removed++ >= toRemove) {
                break;
            }
            l1Cache.remove(key);
        }
    }

    private static String cacheKey(String redisKey, String keyHash) {
        return redisKey + '\0' + keyHash;
    }

    private static String normalizeCidr(String ipOrCidr) {
        if (ipOrCidr == null || ipOrCidr.isBlank()) {
            throw new IllegalArgumentException("ipOrCidr must not be blank");
        }
        return CidrRadixTrie.normalizeCidr(ipOrCidr.trim());
    }

    private static long validateTtlMillis(Duration ttl) {
        if (ttl == null) {
            return 0L;
        }
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive when provided");
        }
        return Math.max(1L, ttl.toMillis());
    }

    private static long asLong(Object result) {
        if (result instanceof Number number) {
            return number.longValue();
        }
        throw new StoreOperationException("Unexpected Redis list response: " + result);
    }

    private static long parseScore(Object rawScore) {
        if (rawScore instanceof Number number) {
            return number.longValue();
        }
        try {
            return (long) Double.parseDouble(String.valueOf(rawScore));
        } catch (NumberFormatException exception) {
            return PERMANENT_SCORE;
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    @Override
    public void close() {
        if (reconciler != null) {
            reconciler.shutdownNow();
        }
        Integer listenerId = this.topicListenerId;
        if (listenerId != null && syncTopicName != null && !syncTopicName.isBlank()) {
            try {
                client.getTopic(syncTopicName, StringCodec.INSTANCE).removeListener(listenerId);
            } catch (RuntimeException ignored) {
                // Best-effort unsubscribe on shutdown.
            }
            this.topicListenerId = null;
        }
        mirrors.clear();
        l1Cache.clear();
        cidrTrieCache.clear();
    }

    private static final class MirrorScope {

        private final ConcurrentHashMap<String, Long> entries;
        private final boolean overflowed;
        private final long loadedAtMillis;

        private MirrorScope(ConcurrentHashMap<String, Long> entries, boolean overflowed, long loadedAtMillis) {
            this.entries = entries;
            this.overflowed = overflowed;
            this.loadedAtMillis = loadedAtMillis;
        }

        private static MirrorScope loaded(ConcurrentHashMap<String, Long> entries, long loadedAtMillis) {
            return new MirrorScope(entries, false, loadedAtMillis);
        }

        private static MirrorScope overflowed(long loadedAtMillis) {
            return new MirrorScope(new ConcurrentHashMap<>(), true, loadedAtMillis);
        }

        private boolean contains(String keyHash, long nowMillis) {
            Long expiresAt = entries.get(keyHash);
            if (expiresAt == null) {
                return false;
            }
            if (expiresAt >= PERMANENT_SCORE || expiresAt > nowMillis) {
                return true;
            }
            entries.remove(keyHash, expiresAt);
            return false;
        }

        private void pruneExpired(long nowMillis) {
            entries.entrySet().removeIf(entry -> entry.getValue() < PERMANENT_SCORE && entry.getValue() <= nowMillis);
        }

        private boolean isStale(long syncIntervalMillis) {
            return (System.currentTimeMillis() - loadedAtMillis) >= syncIntervalMillis;
        }
    }

    private record CacheEntry(boolean member, long expiresAtNanos) {
    }

    private record CachedTrie(CidrRadixTrie trie, long expiresAtNanos) {
    }
}
