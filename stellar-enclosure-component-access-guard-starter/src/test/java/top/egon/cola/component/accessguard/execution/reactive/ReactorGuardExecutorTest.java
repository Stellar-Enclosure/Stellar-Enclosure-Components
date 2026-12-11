package top.egon.cola.component.accessguard.execution.reactive;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReactorGuardExecutorTest {

    private static final String KEY_HASH =
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";

    @Test
    void guardsMonoAndPropagatesRejection() {
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);
        LocalDenyListStore denyStore = new LocalDenyListStore(Clock.systemUTC(), 100);
        GuardPlan plan = new GuardPlan(
                "mono-op", true,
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
        ReactorGuardExecutor executor = new ReactorGuardExecutor(engine);

        GuardInvocation invocation = new GuardInvocation(
                "mono-op", null, Object.class, null, new Object[0], Map.of(),
                GuardEntryType.AOP, GuardInvocationKind.OPERATION,
                () -> Mono.just("mono-ok"));
        @SuppressWarnings("unchecked")
        Mono<String> ok = (Mono<String>) executor.guard(invocation, Mono.class);
        assertThat(ok.block()).isEqualTo("mono-ok");

        denyStore.add("mono-op", "v1", KEY_HASH, null);
        @SuppressWarnings("unchecked")
        Mono<String> denied = (Mono<String>) executor.guard(invocation, Mono.class);
        assertThatThrownBy(denied::block)
                .isInstanceOf(AccessGuardRejectedException.class)
                .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                        .isEqualTo(GuardDecision.DENY_LIST_HIT));
    }
}
