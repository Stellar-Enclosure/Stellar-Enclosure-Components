package top.egon.cola.component.accessguard.adapter.aop;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import top.egon.cola.component.accessguard.api.AccessGuard;
import top.egon.cola.component.accessguard.api.AllowListGuard;
import top.egon.cola.component.accessguard.api.GuardKey;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.DefaultGuardEngine;
import top.egon.cola.component.accessguard.core.GuardAdmissionPipeline;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardExecutionCoordinator;
import top.egon.cola.component.accessguard.core.failure.DefaultFailurePolicyResolver;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.key.CompositeGuardKeyResolver;
import top.egon.cola.component.accessguard.key.HmacSha256KeyHasher;
import top.egon.cola.component.accessguard.key.contributor.ArgumentKeyContributor;
import top.egon.cola.component.accessguard.observability.GuardEventPublisher;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListPolicy;
import top.egon.cola.component.accessguard.policy.deny.DenyListPolicy;
import top.egon.cola.component.accessguard.store.local.LocalAllowListStore;
import top.egon.cola.component.accessguard.store.local.LocalDenyListStore;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAopAccessGuardAdvisorTest {

    @Test
    void interceptsAccessGuardAndAllowListGuardMethods() {
        LocalAllowListStore allowStore = new LocalAllowListStore(Clock.systemUTC(), 100);
        LocalDenyListStore denyStore = new LocalDenyListStore(Clock.systemUTC(), 100);
        GuardPlan plan = new GuardPlan(
                "vip", true,
                new KeyConfig(List.of("ARGUMENT"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(false, "v1"),
                        new AdmissionConfig.AllowListConfig(true, AllowListMode.GATE, "v1", List.of("u_vip"), List.of())),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-1");
        DefaultGuardEngine engine = new DefaultGuardEngine(
                new GuardAdmissionPipeline(
                        ruleId -> new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", plan, "fp"),
                        new CompositeGuardKeyResolver(List.of(new ArgumentKeyContributor()), new HmacSha256KeyHasher()),
                        List.of(new AllowListPolicy(allowStore), new DenyListPolicy(denyStore)),
                        new DefaultFailurePolicyResolver(),
                        System::nanoTime, "LOCAL", "AOP"),
                new GuardExecutionCoordinator(System::nanoTime, GuardEventPublisher.noop()));

        ProxyFactory factory = new ProxyFactory(new SampleTarget());
        factory.setProxyTargetClass(true);
        factory.addAdvisor(new SpringAopAccessGuardAdvisor(new GuardBindingResolver(), engine));
        SampleTarget proxy = (SampleTarget) factory.getProxy();

        assertThat(proxy.vipOnly("u_vip")).isEqualTo("hello:u_vip");
        assertThatThrownBy(() -> proxy.vipOnly("u_guest"))
                .isInstanceOf(AccessGuardRejectedException.class)
                .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                        .isEqualTo(GuardDecision.ALLOW_LIST_MISS));
    }

    static class SampleTarget {

        @AllowListGuard("vip")
        public String vipOnly(@GuardKey("userId") String userId) {
            return "hello:" + userId;
        }

        @AccessGuard("vip")
        public String accessOnly(@GuardKey("userId") String userId) {
            return "access:" + userId;
        }
    }
}
