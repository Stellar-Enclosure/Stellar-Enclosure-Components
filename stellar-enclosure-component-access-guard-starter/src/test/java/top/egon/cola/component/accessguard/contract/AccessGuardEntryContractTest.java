package top.egon.cola.component.accessguard.contract;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.framework.ProxyFactory;
import top.egon.cola.component.accessguard.adapter.aop.GuardBindingResolver;
import top.egon.cola.component.accessguard.adapter.aop.SpringAopAccessGuardAdvisor;
import top.egon.cola.component.accessguard.adapter.programmatic.DefaultAccessGuardClient;
import top.egon.cola.component.accessguard.api.AccessGuard;
import top.egon.cola.component.accessguard.api.GuardRequest;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.DefaultGuardEngine;
import top.egon.cola.component.accessguard.core.GuardAdmissionPipeline;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardExecutionCoordinator;
import top.egon.cola.component.accessguard.core.GuardOutcome;
import top.egon.cola.component.accessguard.core.GuardResolution;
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
import top.egon.cola.component.accessguard.observability.CompositeGuardEventPublisher;
import top.egon.cola.component.accessguard.observability.GuardEvent;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListPolicy;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AccessGuardEntryContractTest {

    private static final String RULE_ID = "contract";
    private static final String KEY_HASH =
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void aopAndProgrammaticEntriesHaveIdenticalOutcomes(Scenario scenario) {
        EntryResult expected = runProgrammatic(scenario);
        EntryResult actual = runAop(scenario);

        assertThat(actual).usingRecursiveComparison().isEqualTo(expected);
        assertThat(actual.businessCalls()).isEqualTo(expected.businessCalls());
    }

    private static EntryResult runProgrammatic(Scenario scenario) {
        List<GuardEvent> events = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        DefaultAccessGuardClient client = new DefaultAccessGuardClient(engine(scenario, events));
        GuardRequest request = new GuardRequest(RULE_ID, new Object[0], Map.of(), String.class, null);
        return invoke(calls, events, () -> client.execute(request, () -> business(calls)));
    }

    private static EntryResult runAop(Scenario scenario) {
        List<GuardEvent> events = new ArrayList<>();
        ContractTarget target = new ContractTarget();
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvisor(new SpringAopAccessGuardAdvisor(
                new GuardBindingResolver(), engine(scenario, events)));
        ContractTarget proxy = (ContractTarget) factory.getProxy();
        return invoke(target.calls, events, proxy::draw);
    }

    private static EntryResult invoke(AtomicInteger calls, List<GuardEvent> events, GuardedCall call) {
        try {
            Object value = call.run();
            GuardOutcome outcome = events.isEmpty() ? null : events.get(events.size() - 1).outcome();
            return new EntryResult(value, null, calls.get(),
                    outcome != null ? outcome.decision() : null,
                    outcome != null ? outcome.resolution() : null);
        } catch (AccessGuardRejectedException rejected) {
            return new EntryResult(null, rejected.getClass().getSimpleName(), calls.get(),
                    rejected.outcome().decision(), rejected.outcome().resolution());
        } catch (Throwable throwable) {
            return new EntryResult(null, throwable.getClass().getSimpleName(), calls.get(), null, null);
        }
    }

    private static DefaultGuardEngine engine(Scenario scenario, List<GuardEvent> events) {
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);
        LocalDenyListStore denyStore = new LocalDenyListStore(Clock.systemUTC(), 100);
        boolean denyEnabled = scenario == Scenario.DENY_HIT || scenario == Scenario.OBSERVE_ONLY_DENY;
        boolean allowEnabled = scenario == Scenario.ALLOW_MISS;
        boolean emergency = scenario == Scenario.EMERGENCY_BLOCK;
        GuardMode mode = scenario == Scenario.OBSERVE_ONLY_DENY ? GuardMode.OBSERVE_ONLY : GuardMode.ENFORCE;
        if (denyEnabled) {
            denyStore.add(RULE_ID, "v1", KEY_HASH, null);
        }
        GuardPlan plan = new GuardPlan(
                RULE_ID, true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(denyEnabled, "v1"),
                        new AdmissionConfig.AllowListConfig(allowEnabled, AllowListMode.GATE, "v1")),
                new ExecutionConfig(mode, emergency),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-1");
        GuardAdmissionPipeline pipeline = new GuardAdmissionPipeline(
                ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", plan, "fp"),
                (inv, cfg) -> new GuardKeyResolution(GuardKeyScope.GLOBAL, List.of(), KEY_HASH),
                List.of(new AllowListPolicy(allowStore), new DenyListPolicy(denyStore)),
                new DefaultFailurePolicyResolver(),
                () -> 1L,
                "LOCAL",
                "AOP");
        GuardExecutionCoordinator coordinator = new GuardExecutionCoordinator(
                () -> 1L,
                new CompositeGuardEventPublisher(List.of(events::add)));
        return new DefaultGuardEngine(pipeline, coordinator);
    }

    private static String business(AtomicInteger calls) {
        calls.incrementAndGet();
        return "ok";
    }

    enum Scenario {
        ALLOWED,
        DENY_HIT,
        ALLOW_MISS,
        EMERGENCY_BLOCK,
        OBSERVE_ONLY_DENY
    }

    @FunctionalInterface
    interface GuardedCall {
        Object run() throws Throwable;
    }

    record EntryResult(Object value, String exception, int businessCalls,
                       GuardDecision decision, GuardResolution resolution) {
    }

    static class ContractTarget {
        final AtomicInteger calls = new AtomicInteger();

        @AccessGuard(RULE_ID)
        String draw() {
            return business(calls);
        }
    }
}
