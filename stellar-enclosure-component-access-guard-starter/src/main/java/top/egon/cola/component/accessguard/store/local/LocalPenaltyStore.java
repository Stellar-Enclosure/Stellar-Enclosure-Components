package top.egon.cola.component.accessguard.store.local;

import top.egon.cola.component.accessguard.store.PenaltyKey;
import top.egon.cola.component.accessguard.store.PenaltyState;
import top.egon.cola.component.accessguard.store.PenaltyStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class LocalPenaltyStore implements PenaltyStore {

    private static final int LRU_SAMPLE_SIZE = 8;

    private final Clock clock;
    private final int maxEntries;
    private final ConcurrentHashMap<PenaltyKey, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicInteger entryCount = new AtomicInteger();

    public LocalPenaltyStore(Clock clock, int maxEntries) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    @Override
    public Optional<PenaltyState> current(PenaltyKey key) {
        Instant now = clock.instant();
        Entry entry = entries.computeIfPresent(key, (ignored, existing) -> {
            if (existing.expiredAt(now)) {
                entryCount.decrementAndGet();
                return null;
            }
            return existing;
        });
        return Optional.ofNullable(entry).map(value -> value.toState(now));
    }

    @Override
    public PenaltyState recordViolation(
            PenaltyKey key,
            long threshold,
            Duration violationTtl,
            Duration penaltyTtl
    ) {
        validate(threshold, violationTtl, penaltyTtl);
        Instant now = clock.instant();
        Entry updated = entries.compute(key, (ignored, existing) -> {
            if (existing == null) {
                reserve();
            }
            if (existing != null && existing.penaltyExpiresAt != null
                    && existing.penaltyExpiresAt.isAfter(now)) {
                return existing.withLastAccess(now);
            }
            boolean currentWindow = existing != null
                    && existing.penaltyExpiresAt == null
                    && existing.violationExpiresAt.isAfter(now);
            long previous = currentWindow ? existing.violations : 0L;
            long violations = Math.addExact(previous, 1L);
            Instant violationExpiresAt = currentWindow
                    ? existing.violationExpiresAt
                    : now.plus(violationTtl);
            Instant penaltyExpiresAt = violations >= threshold ? now.plus(penaltyTtl) : null;
            return new Entry(violations, violationExpiresAt, penaltyExpiresAt, now);
        });
        return updated.toState(now);
    }

    @Override
    public int evictExpired() {
        Instant now = clock.instant();
        AtomicInteger removed = new AtomicInteger();
        entries.forEach((key, entry) -> {
            if (entry.expiredAt(now) && entries.remove(key, entry)) {
                entryCount.decrementAndGet();
                removed.incrementAndGet();
            }
        });
        return removed.get();
    }

    @Override
    public int size() {
        return entryCount.get();
    }

    private void reserve() {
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
                if (entryCount.get() >= maxEntries) {
                    entryCount.incrementAndGet();
                    return;
                }
            }
        }
    }

    private boolean evictSampledLru() {
        PenaltyKey oldestKey = null;
        Entry oldestEntry = null;
        Instant oldestAccess = Instant.MAX;
        int sampled = 0;
        Iterator<Map.Entry<PenaltyKey, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext() && sampled < LRU_SAMPLE_SIZE) {
            Map.Entry<PenaltyKey, Entry> candidate = iterator.next();
            if (candidate.getValue().lastAccess().isBefore(oldestAccess)) {
                oldestAccess = candidate.getValue().lastAccess();
                oldestKey = candidate.getKey();
                oldestEntry = candidate.getValue();
            }
            sampled++;
        }
        if (oldestKey != null && entries.remove(oldestKey, oldestEntry)) {
            entryCount.decrementAndGet();
            return true;
        }
        return false;
    }

    private static void validate(long threshold, Duration violationTtl, Duration penaltyTtl) {
        if (threshold <= 0) {
            throw new IllegalArgumentException("threshold must be positive");
        }
        if (violationTtl == null || violationTtl.isZero() || violationTtl.isNegative()) {
            throw new IllegalArgumentException("violationTtl must be positive");
        }
        if (penaltyTtl == null || penaltyTtl.isZero() || penaltyTtl.isNegative()) {
            throw new IllegalArgumentException("penaltyTtl must be positive");
        }
    }

    private record Entry(
            long violations,
            Instant violationExpiresAt,
            Instant penaltyExpiresAt,
            Instant lastAccess
    ) {

        private Entry withLastAccess(Instant now) {
            return new Entry(violations, violationExpiresAt, penaltyExpiresAt, now);
        }

        private boolean expiredAt(Instant now) {
            if (penaltyExpiresAt != null) {
                return !penaltyExpiresAt.isAfter(now);
            }
            return !violationExpiresAt.isAfter(now);
        }

        private PenaltyState toState(Instant now) {
            return new PenaltyState(
                    violations,
                    penaltyExpiresAt != null && penaltyExpiresAt.isAfter(now),
                    violationExpiresAt,
                    penaltyExpiresAt);
        }
    }
}
