package top.egon.cola.component.common.id.provider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import top.egon.cola.component.common.core.exception.CommonException;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisMachineIdProviderTest {

    private static final Duration LEASE = Duration.ofSeconds(60);
    private static final Duration RENEW = Duration.ofSeconds(15);
    private static final Duration GRACE = Duration.ofSeconds(5);
    private static final Duration RECOVER = Duration.ofSeconds(2);

    @Test
    void acquisitionDeclaresEveryCandidateSlotAsAnExplicitSameScopeEvalKey() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (RedisMachineIdProvider provider = provider(redis, "pod-keys")) {
            assertThat(provider.getMachineId()).isEqualTo(0);
            assertThat(redis.lastAcquisitionKeys).hasSize(RedisMachineIdProvider.SLOT_COUNT + 1);
            assertThat(redis.lastAcquisitionKeys.getFirst()).isEqualTo(provider.cursorKey());
            for (int slot = 0; slot < RedisMachineIdProvider.SLOT_COUNT; slot++) {
                assertThat(redis.lastAcquisitionKeys.get(slot + 1)).isEqualTo(provider.slotKey(slot));
            }
            assertThat(redis.lastAcquisitionKeys).doesNotHaveDuplicates()
                    .allSatisfy(key -> assertThat(key).contains("{prod:order-service}"));
        }
    }

    @Test
    void allocatesLowestAvailableSlotsAndReclaimsReleasedSlotOnceWatermarkPasses() {
        FakeRedisCluster redis = new FakeRedisCluster();
        var first = provider(redis, "svc-a:1111");
        var second = provider(redis, "svc-b:2222");
        try {
            assertThat(first.getMachineId()).isZero();
            assertThat(second.getMachineId()).isEqualTo(1);
            first.close();
            // Immediately after close, slot 0 is within the 2s release safety window -> next gets slot 2.
            try (var duringCooldown = provider(redis, "svc-c:3333")) {
                assertThat(duringCooldown.getMachineId()).isEqualTo(2);
            }
            // After 3 seconds (> 2s release watermark), slot 0 is automatically reclaimed first!
            redis.advance(Duration.ofSeconds(3));
            try (var reclaimer = provider(redis, "svc-d:4444")) {
                assertThat(reclaimer.getMachineId()).isZero();
                assertThat(redis.slot(reclaimer.slotKey(0)).floor()).isPositive();
            }
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void isolatesPoolsAcrossDifferentEnvAndAppScopes() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var prod = provider(redis, "prod", "order-service", "pod-a");
             var test = provider(redis, "test", "order-service", "pod-b");
             var users = provider(redis, "prod", "user-service", "pod-c")) {
            assertThat(prod.getMachineId()).isZero();
            assertThat(test.getMachineId()).isZero();
            assertThat(users.getMachineId()).isZero();
        }
    }

    @Test
    void closeLeavesClampedPersistentWatermarkAndBlocksImmediateReuse() {
        FakeRedisCluster redis = new FakeRedisCluster();
        var old = provider(redis, "old");
        assertThat(old.getMachineId()).isZero();
        long originalUpper = redis.slot(old.slotKey(0)).upper();
        old.close();
        assertThat(redis.values.get(old.slotKey(0))).startsWith("R|");
        long releasedUpper = redis.slot(old.slotKey(0)).upper();
        assertThat(releasedUpper).isGreaterThan(redis.nowMillis).isLessThanOrEqualTo(originalUpper);
        assertThat(redis.lastReleaseKeys).containsExactly(old.cursorKey(), old.slotKey(0));
        try (var canary = provider(redis, "canary")) { assertThat(canary.getMachineId()).isEqualTo(1); }
        assertThatThrownBy(old::getMachineId).isInstanceOf(CommonException.class);
    }

    @Test
    void releasedSlotRequiresRedisTimeStrictlyBeyondItsPreviousUpperAndIdTimestampAboveTheWatermark() {
        FakeRedisCluster redis = new FakeRedisCluster();
        long oldUpper = redis.nowMillis + 5;
        redis.fillActive("prod", "order-service");
        redis.values.put(redis.slotKey(0), "R|" + oldUpper);
        try (var early = provider(redis, "early")) {
            assertThatThrownBy(early::getMachineId).isInstanceOf(CommonException.class);
        }
        redis.advance(Duration.ofMillis(5));
        try (var equal = provider(redis, "equal")) {
            assertThatThrownBy(equal::getMachineId).isInstanceOf(CommonException.class);
        }
        redis.advance(Duration.ofMillis(1));
        try (var later = provider(redis, "later")) {
            assertThat(later.getMachineId()).isZero();
            assertThat(redis.slot(later.slotKey(0)).floor()).isEqualTo(oldUpper + 1);
            assertThat(later.issue(() -> 42, ignored -> oldUpper + 1)).isEqualTo(42);
            assertThatThrownBy(() -> later.issue(() -> 43, ignored -> oldUpper)).isInstanceOf(CommonException.class);
            assertThat(later.isRecovering()).isTrue();
            assertThat(later.isLeaseTerminated()).isFalse();
        }
    }

    @Test
    void expiredActiveSlotIsReclaimedAutomaticallyOnlyAfterGracePeriod() {
        FakeRedisCluster redis = new FakeRedisCluster();
        redis.fillActive("prod", "order-service");
        long originalUpper = redis.slot(redis.slotKey(0)).upper();
        // Before expiry + grace (at expiry + 4s), slot cannot be stolen yet.
        redis.advance(LEASE.plusSeconds(4));
        try (var tooEarly = provider(redis, "too-early")) {
            assertThatThrownBy(tooEarly::getMachineId).isInstanceOf(CommonException.class)
                    .hasMessageContaining("No available Snowflake machine-id slot");
        }
        // Strictly past expiry + 5s grace, slot 0 is automatically reclaimed with floor = originalUpper + 1.
        redis.advance(Duration.ofSeconds(2));
        try (var next = provider(redis, "next-owner")) {
            assertThat(next.getMachineId()).isZero();
            assertThat(redis.slot(next.slotKey(0)).owner()).isEqualTo("next-owner");
            assertThat(redis.slot(next.slotKey(0)).floor()).isEqualTo(originalUpper + 1);
        }
    }

    @Test
    void changedRedisAuthorityAutoRebindsDuringRenewalAndStartupWithoutManualIntervention() {
        for (String newAuthority : List.of("b".repeat(40) + ":67", "c".repeat(40) + ":68")) {
            FakeRedisCluster redis = new FakeRedisCluster();
            try (var existing = provider(redis, "existing-pod:1111")) {
                assertThat(existing.getMachineId()).isZero();
                redis.runId = newAuthority;
                redis.advance(Duration.ofSeconds(15));
                // Running pod seamlessly auto-rebinds cursor to new run_id:epoch without losing its lease!
                assertThat(existing.renewOnce()).isEqualTo(1);
                existing.assertIssuanceAvailable();
                assertThat(redis.values.get(existing.cursorKey())).startsWith("V1|" + newAuthority + "|");
                // Brand new pod starting after Redis failover also succeeds immediately on slot 1.
                try (var newcomer = provider(redis, "newcomer-pod:2222")) {
                    assertThat(newcomer.getMachineId()).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void ownerConflictTriggersSelfHealingDynamicRebindToAnotherSlot() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner-a:1111")) {
            assertThat(provider.getMachineId()).isZero();
            // Another process forcibly took slot 0 -> renewOnce detects conflict and auto-rebinds to slot 1!
            redis.forceOwner(provider.slotKey(0), "other-owner:9999");
            assertThat(provider.renewOnce()).isEqualTo(1);
            assertThat(provider.getMachineId()).isEqualTo(1);
            assertThat(provider.isRecovering()).isFalse();
            assertThat(provider.isLeaseTerminated()).isFalse();
            AtomicLong seenMachine = new AtomicLong(-1);
            long id = provider.issueForMachine(machineId -> {
                seenMachine.set(machineId);
                return 100L + machineId;
            }, ignored -> redis.wallMillis);
            assertThat(seenMachine.get()).isEqualTo(1);
            assertThat(id).isEqualTo(101L);
            // Closing only releases slot 1 and never touches slot 0 owned by other-owner.
            provider.close();
            assertThat(redis.slot(provider.slotKey(0)).owner()).isEqualTo("other-owner:9999");
            assertThat(redis.slot(provider.slotKey(1)).state()).isEqualTo("R");
        }
    }

    @Test
    void transientRedisOutageEntersRecoveringWhenLeaseExpiresAndAutoHealsWhenRedisReturns() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner-outage:1111")) {
            assertThat(provider.getMachineId()).isZero();
            // Short blip while local lease still has 45s left -> stays ACTIVE without disrupting traffic.
            redis.advance(Duration.ofSeconds(15));
            redis.fail = true;
            assertThat(provider.renewOnce()).isEqualTo(-1);
            provider.assertIssuanceAvailable();
            assertThat(provider.isRecovering()).isFalse();

            // Prolonged outage past 60s lease + 5s grace -> enters RECOVERING (fail-closed, not TERMINAL).
            redis.advance(Duration.ofSeconds(52));
            assertThat(provider.renewOnce()).isEqualTo(-1);
            assertThat(provider.isRecovering()).isTrue();
            assertThat(provider.isLeaseTerminated()).isFalse();
            assertThatThrownBy(provider::assertIssuanceAvailable).isInstanceOf(CommonException.class);

            // Redis comes back online with a brand-new run_id -> provider auto-recovers!
            redis.fail = false;
            redis.runId = "d".repeat(40) + ":99";
            assertThat(provider.recoverOnce()).isEqualTo(1);
            assertThat(provider.isRecovering()).isFalse();
            provider.assertIssuanceAvailable();
            assertThat(provider.getMachineId()).isZero();
        }
    }

    @Test
    void missingCursorOrAnySlotAndCorruptRecordsDenyBeforeAnyWrite() {
        for (String damage : List.of("cursor", "slot", "corrupt")) {
            FakeRedisCluster redis = new FakeRedisCluster();
            if (damage.equals("cursor")) { redis.values.remove(redis.cursorKey()); }
            if (damage.equals("slot")) { redis.values.remove(redis.slotKey(1023)); }
            if (damage.equals("corrupt")) { redis.values.put(redis.slotKey(1023), "untrusted-history"); }
            Map<String, String> before = Map.copyOf(redis.values);
            try (var provider = provider(redis, "owner")) {
                assertThatThrownBy(provider::getMachineId).isInstanceOf(CommonException.class);
            }
            assertThat(redis.values).isEqualTo(before);
        }
    }

    @Test
    void missingSlotDuringRenewalEntersRecoveringAndDoesNotIssueUntilRepaired() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner")) {
            provider.getMachineId();
            redis.values.remove(provider.slotKey(0));
            assertThat(provider.renewOnce()).isZero();
            assertThat(provider.isRecovering()).isTrue();
            AtomicInteger generators = new AtomicInteger();
            assertThatThrownBy(() -> provider.issue(generators::incrementAndGet, ignored -> redis.nowMillis))
                    .isInstanceOf(CommonException.class);
            assertThat(generators).hasValue(0);
        }
    }

    @Test
    void renewalExtendsOnlyAStillConfirmedLeaseAndNeverExpiresPersistentKeys() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner")) {
            provider.getMachineId();
            redis.advance(Duration.ofSeconds(15));
            assertThat(provider.renewOnce()).isEqualTo(1);
            assertThat(redis.slot(provider.slotKey(0)).expiry()).isEqualTo(redis.nowMillis + LEASE.toMillis());
            assertThat(redis.lastRenewKeys).containsExactly(provider.cursorKey(), provider.slotKey(0));
            redis.advance(Duration.ofSeconds(45));
            provider.assertIssuanceAvailable();
            redis.advance(Duration.ofSeconds(16));
            assertThatThrownBy(provider::assertIssuanceAvailable).isInstanceOf(CommonException.class);
            assertThat(provider.isRecovering()).isTrue();
        }
    }

    @Test
    void aLateSuccessfulRenewalReplyTriggersRecoveryInsteadOfExtendingExpiredLease() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner")) {
            provider.getMachineId();
            redis.advance(Duration.ofSeconds(15));
            redis.afterRenew = () -> {
                redis.advanceLocal(Duration.ofSeconds(46));
                redis.fillActive("prod", "order-service");
            };
            // Old deadline already elapsed during renew -> enters recovery and stays RECOVERING when all slots are busy.
            assertThat(provider.renewOnce()).isZero();
            assertThat(provider.isRecovering()).isTrue();
            assertThatThrownBy(provider::assertIssuanceAvailable).isInstanceOf(CommonException.class);
        }
    }

    @Test
    void elapsedAcquireReplyIsRejectedAndNeverStartsIssuance() {
        FakeRedisCluster redis = new FakeRedisCluster();
        redis.afterAcquire = () -> redis.advanceLocal(LEASE.plusMillis(1));
        try (var provider = provider(redis, "owner")) {
            assertThatThrownBy(provider::getMachineId).isInstanceOf(CommonException.class);
            assertThatThrownBy(provider::assertIssuanceAvailable).isInstanceOf(CommonException.class);
        }
    }

    @Test
    void issuanceRechecksTheLeaseAfterGeneratorWaitAndChecksTheActualDecodedTimestamp() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "paused")) {
            provider.getMachineId();
            assertThatThrownBy(() -> provider.issue(() -> {
                redis.advanceLocal(LEASE.plusMillis(1));
                return 42;
            }, ignored -> redis.wallMillis)).isInstanceOf(CommonException.class);
            assertThat(provider.isRecovering()).isTrue();
        }
        FakeRedisCluster future = new FakeRedisCluster();
        try (var provider = provider(future, "future")) {
            provider.getMachineId();
            assertThatThrownBy(() -> provider.issue(() -> 42,
                    ignored -> future.slot(provider.slotKey(0)).upper() + 1)).isInstanceOf(CommonException.class);
            assertThat(provider.isRecovering()).isTrue();
        }
    }

    @Test
    void readinessRejectsWallClockOutsideTheGrantedRangeBeforeCallingTheGenerator() {
        FakeRedisCluster redis = new FakeRedisCluster();
        try (var provider = provider(redis, "owner")) {
            provider.getMachineId();
            redis.wallMillis = redis.slot(provider.slotKey(0)).upper() + 1;
            assertThatThrownBy(provider::assertIssuanceAvailable).isInstanceOf(CommonException.class);
            AtomicInteger generators = new AtomicInteger();
            assertThatThrownBy(() -> provider.issue(generators::incrementAndGet, ignored -> 0))
                    .isInstanceOf(CommonException.class);
            assertThat(generators).hasValue(0);
        }
    }

    @Test
    void closeDrainsAnInFlightGeneratorBeforeCasReleaseAndPreventsFurtherIssuance() throws Exception {
        FakeRedisCluster redis = new FakeRedisCluster();
        var provider = provider(redis, "owner");
        provider.getMachineId();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), closing = new CountDownLatch(1);
        AtomicBoolean inside = new AtomicBoolean();
        redis.beforeRelease = () -> assertThat(inside).isFalse();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var issued = workers.submit(() -> provider.issue(() -> {
                inside.set(true);
                entered.countDown();
                try { assertThat(release.await(3, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                inside.set(false);
                return 42;
            }, ignored -> redis.wallMillis));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var closed = workers.submit(() -> { closing.countDown(); provider.close(); });
            assertThat(closing.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(closed.isDone()).isFalse();
            release.countDown();
            assertThat(issued.get(3, TimeUnit.SECONDS)).isEqualTo(42);
            closed.get(3, TimeUnit.SECONDS);
            assertThat(redis.values.get(provider.slotKey(0))).startsWith("R|");
            assertThatThrownBy(() -> provider.issue(() -> 43, ignored -> redis.wallMillis))
                    .isInstanceOf(CommonException.class);
        } finally {
            release.countDown();
            provider.close();
        }
    }

    @Test
    void redisTransportFailureOnInitialAcquireWrapsInCommonExceptionAndMarksTerminated() {
        FakeRedisCluster redis = new FakeRedisCluster();
        redis.fail = true;
        try (var provider = provider(redis, "acquire")) {
            assertThatThrownBy(provider::getMachineId).isInstanceOf(CommonException.class)
                    .hasMessageContaining("Failed to allocate Snowflake machine-id from Redis")
                    .hasCauseInstanceOf(RedisException.class);
            assertThat(provider.isLeaseTerminated()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "prod:extra", "prod{1}", "prod}1", "prod env"})
    void rejectsInvalidEnvAndAppSegments(String invalid) {
        FakeRedisCluster redis = new FakeRedisCluster();
        assertThatThrownBy(() -> new RedisMachineIdProvider(redis.client(), invalid, "order-service", LEASE, RENEW))
                .isInstanceOf(CommonException.class).hasMessageContaining("egon.cola.component.id.redis.env");
        assertThatThrownBy(() -> new RedisMachineIdProvider(redis.client(), "prod", invalid, LEASE, RENEW))
                .isInstanceOf(CommonException.class).hasMessageContaining("egon.cola.component.id.redis.app");
    }

    @Test
    void rejectsInvalidLeaseAndRenewDurations() {
        FakeRedisCluster redis = new FakeRedisCluster();
        assertThatThrownBy(() -> new RedisMachineIdProvider(redis.client(), "prod", "order-service", Duration.ZERO, RENEW))
                .isInstanceOf(CommonException.class).hasMessageContaining("egon.cola.component.id.redis.lease-duration must be positive");
        assertThatThrownBy(() -> new RedisMachineIdProvider(redis.client(), "prod", "order-service", LEASE, LEASE))
                .isInstanceOf(CommonException.class)
                .hasMessageContaining("egon.cola.component.id.redis.renew-interval must be smaller than lease-duration");
    }

    private static RedisMachineIdProvider provider(FakeRedisCluster redis, String owner) {
        return provider(redis, "prod", "order-service", owner);
    }

    private static RedisMachineIdProvider provider(FakeRedisCluster redis, String env, String app, String owner) {
        return new RedisMachineIdProvider(redis.client(), env, app, LEASE, RENEW, GRACE, RECOVER, owner,
                () -> redis.nanoNanos, () -> redis.wallMillis);
    }

    /** Models the updated Lua semantics (auto-rebind authority, lowest-slot scan, expired-active reclamation). */
    static final class FakeRedisCluster {
        private final Map<String, String> values = new HashMap<>();
        private String runId = "a".repeat(40) + ":1";
        private long nowMillis = System.currentTimeMillis();
        private long wallMillis = nowMillis;
        private long nanoNanos;
        private boolean fail;
        private Runnable afterAcquire = () -> { }, afterRenew = () -> { }, beforeRelease = () -> { };
        private List<String> lastAcquisitionKeys = List.of(), lastRenewKeys = List.of(), lastReleaseKeys = List.of();

        private FakeRedisCluster() {
            provision("prod", "order-service");
            provision("test", "order-service");
            provision("prod", "user-service");
        }

        RedissonClient client() {
            RedissonClient client = mock(RedissonClient.class);
            RScript script = mock(RScript.class);
            when(client.getScript(any(Codec.class))).thenReturn(script);
            when(script.eval(any(), anyString(), any(), anyList(), any(Object[].class))).thenAnswer(invocation -> {
                Object[] args = invocation.getArguments();
                return evaluate(invocation.getArgument(1), invocation.getArgument(3), Arrays.copyOfRange(args, 4, args.length));
            });
            return client;
        }

        private synchronized Object evaluate(String script, List<Object> keys, Object[] args) {
            if (fail) { throw new RedisException("synthetic unavailable"); }
            String cursorKey = keys.getFirst().toString();
            String cursor = values.get(cursorKey);
            boolean release = script.contains("common-id:machine-lease:release");
            if (cursor == null) { return release ? -2L : List.of(-2L); }
            String[] parts = cursor.split("\\|");
            if (parts.length != 3 || !parts[0].equals("V1")) { return release ? -4L : List.of(-4L); }
            int pos = Integer.parseInt(parts[2]);
            boolean authorityChanged = !parts[1].equals(runId);

            if (script.contains("common-id:machine-lease:acquire")) {
                lastAcquisitionKeys = keys.stream().map(Object::toString).toList();
                if (keys.size() != 1025) { return List.of(-2L); }
                for (int i = 1; i < keys.size(); i++) {
                    if (!values.containsKey(keys.get(i).toString())) { return List.of(-2L); }
                    if (slot(keys.get(i).toString()) == null) { return List.of(-4L); }
                }
                String owner = args[0].toString();
                long lease = Long.parseLong(args[1].toString());
                long grace = args.length > 2 && args[2] != null && !args[2].toString().isEmpty()
                        ? Long.parseLong(args[2].toString()) : 5000L;
                int preferred = args.length > 3 && args[3] != null && !args[3].toString().isEmpty()
                        ? Integer.parseInt(args[3].toString()) : -1;

                if (preferred >= 0) {
                    List<Object> claimed = tryClaim(cursorKey, keys, preferred, owner, lease, grace);
                    if (claimed != null) {
                        afterAcquire.run();
                        return claimed;
                    }
                }
                for (int candidate = 0; candidate < 1024; candidate++) {
                    if (candidate == preferred) { continue; }
                    List<Object> claimed = tryClaim(cursorKey, keys, candidate, owner, lease, grace);
                    if (claimed != null) {
                        afterAcquire.run();
                        return claimed;
                    }
                }
                return List.of(0L);
            }
            String key = keys.get(1).toString();
            SlotRecordVO slot = slot(key);
            if (script.contains("common-id:machine-lease:renew")) {
                lastRenewKeys = keys.stream().map(Object::toString).toList();
                if (slot == null) { return List.of(-2L); }
                if (!slot.state().equals("A") || !slot.owner().equals(args[0]) || nowMillis >= slot.expiry()) {
                    return List.of(0L);
                }
                long upper = nowMillis + Long.parseLong(args[1].toString());
                if (upper < slot.upper() || nowMillis < slot.floor()) { return List.of(-5L); }
                if (authorityChanged) {
                    values.put(cursorKey, "V1|" + runId + "|" + pos);
                }
                values.put(key, "A|" + args[0] + "|" + upper + "|" + slot.floor() + "|" + upper);
                var reply = List.of(1L, Long.parseLong(args[3].toString()), nowMillis, upper, slot.floor(), upper, runId);
                afterRenew.run();
                return reply;
            }
            if (release) {
                lastReleaseKeys = keys.stream().map(Object::toString).toList();
                beforeRelease.run();
                if (slot == null) { return -2L; }
                if (slot.state().equals("A") && slot.owner().equals(args[0])) {
                    long hint = args.length > 2 && args[2] != null && !args[2].toString().isEmpty()
                            ? Long.parseLong(args[2].toString()) : 0L;
                    long safe = Math.max(slot.floor(), nowMillis + 2000L);
                    if (hint > 0) {
                        safe = Math.max(safe, hint + 1000L);
                    }
                    long releasedUpper = Math.min(slot.upper(), safe);
                    if (authorityChanged) {
                        values.put(cursorKey, "V1|" + runId + "|" + pos);
                    }
                    values.put(key, "R|" + releasedUpper);
                    return 1L;
                }
                return 0L;
            }
            throw new AssertionError("Unexpected Lua action");
        }

        private List<Object> tryClaim(String cursorKey, List<Object> keys, int candidate,
                                      String owner, long lease, long grace) {
            String key = keys.get(candidate + 1).toString();
            SlotRecordVO slot = slot(key);
            if (slot.state().equals("A") && slot.owner().equals(owner)
                    && nowMillis < slot.upper() && nowMillis >= slot.floor() && nowMillis + lease >= slot.upper()) {
                long newUpper = nowMillis + lease;
                values.put(key, "A|" + owner + "|" + newUpper + "|" + slot.floor() + "|" + newUpper);
                values.put(cursorKey, "V1|" + runId + "|" + ((candidate + 1) % 1024));
                return List.of(1L, (long) candidate, nowMillis, newUpper, slot.floor(), newUpper, runId);
            }
            boolean reclaimable = slot.state().equals("F")
                    || (slot.state().equals("R") && nowMillis > slot.upper())
                    || (slot.state().equals("A") && nowMillis > slot.upper() + grace);
            if (reclaimable) {
                long lower = slot.state().equals("F") ? 0 : slot.upper() + 1;
                long newUpper = nowMillis + lease;
                values.put(key, "A|" + owner + "|" + newUpper + "|" + lower + "|" + newUpper);
                values.put(cursorKey, "V1|" + runId + "|" + ((candidate + 1) % 1024));
                return List.of(1L, (long) candidate, nowMillis, newUpper, lower, newUpper, runId);
            }
            return null;
        }

        private void provision(String env, String app) {
            String prefix = "egon:cola:id:{" + env + ":" + app + "}:";
            values.put(prefix + "cursor", "V1|" + runId + "|0");
            for (int i = 0; i < 1024; i++) { values.put(prefix + "slot:" + i, "F|0"); }
        }
        private void fillActive(String env, String app) {
            String prefix = "egon:cola:id:{" + env + ":" + app + "}:slot:";
            for (int i = 0; i < 1024; i++) { forceOwner(prefix + i, "holder-" + i); }
        }
        private void forceOwner(String key, String owner) {
            long upper = nowMillis + LEASE.toMillis();
            values.put(key, "A|" + owner + "|" + upper + "|0|" + upper);
        }
        private SlotRecordVO slot(String key) {
            String value = values.get(key);
            if ("F|0".equals(value)) { return new SlotRecordVO("F", "", 0, 0, 0); }
            if (value == null) { return null; }
            try {
                String[] p = value.split("\\|");
                if (p.length == 2 && p[0].equals("R")) {
                    return new SlotRecordVO("R", "", 0, 0, Long.parseLong(p[1]));
                }
                if (p.length == 5 && p[0].equals("A")) {
                    return new SlotRecordVO("A", p[1], Long.parseLong(p[2]), Long.parseLong(p[3]), Long.parseLong(p[4]));
                }
                return null;
            } catch (NumberFormatException bad) { return null; }
        }
        private void advance(Duration duration) {
            nowMillis += duration.toMillis();
            advanceLocal(duration);
        }
        private void advanceLocal(Duration duration) {
            wallMillis += duration.toMillis();
            nanoNanos += duration.toNanos();
        }
        private String cursorKey() { return "egon:cola:id:{prod:order-service}:cursor"; }
        private String slotKey(int slot) { return "egon:cola:id:{prod:order-service}:slot:" + slot; }
        private record SlotRecordVO(String state, String owner, long expiry, long floor, long upper) { }
    }
}
