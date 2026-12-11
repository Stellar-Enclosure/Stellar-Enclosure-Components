package top.egon.cola.component.accessguard.execution.async;

import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.DefaultGuardEngine;
import top.egon.cola.component.accessguard.core.GuardAdmissionPipeline;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEntryType;
import top.egon.cola.component.accessguard.core.GuardExecutionCoordinator;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.GuardInvocationKind;
import top.egon.cola.component.accessguard.core.failure.DefaultFailurePolicyResolver;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.key.GuardKeyResolution;
import top.egon.cola.component.accessguard.key.GuardKeyScope;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListPolicy;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompletionStageGuardExecutorTest {

    private static final String KEY_HASH =
            "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";

    @Test
    void guardsAsyncStageAndPropagatesRejection() {
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);
        LocalDenyListStore denyStore = new LocalDenyListStore(Clock.systemUTC(), 100);
        GuardPlan plan = new GuardPlan(
                "async-op", true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(true, "v1"),
                        new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1")),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-1");
        DefaultGuardEngine engine = new DefaultGuardEngine(
                new GuardAdmissionPipeline(
                        ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", plan, "fp"),
                        (inv, cfg) -> new GuardKeyResolution(GuardKeyScope.GLOBAL, List.of(), KEY_HASH),
                        List.of(new AllowListPolicy(allowStore), new DenyListPolicy(denyStore)),
                        new DefaultFailurePolicyResolver(),
                        System::nanoTime, "LOCAL", "AOP"),
                new GuardExecutionCoordinator(System::nanoTime, GuardEventPublisher.noop()));
        CompletionStageGuardExecutor executor = new CompletionStageGuardExecutor(engine);

        GuardInvocation invocation = new GuardInvocation(
                "async-op", null, Object.class, null, new Object[0], Map.of(),
                GuardEntryType.AOP, GuardInvocationKind.OPERATION,
                () -> CompletableFuture.completedFuture("async-ok"));
        CompletionStage<String> ok = executor.guard(invocation);
        assertThat(ok.toCompletableFuture().join()).isEqualTo("async-ok");

        denyStore.add("async-op", "v1", KEY_HASH, null);
        CompletionStage<String> denied = executor.guard(invocation);
        assertThatThrownBy(() -> denied.toCompletableFuture().join())
                .hasCauseInstanceOf(AccessGuardRejectedException.class)
                .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex.getCause()).outcome().decision())
                        .isEqualTo(GuardDecision.DENY_LIST_HIT));
    }
}
