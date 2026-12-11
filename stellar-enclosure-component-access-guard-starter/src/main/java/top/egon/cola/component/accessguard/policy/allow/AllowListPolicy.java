package top.egon.cola.component.accessguard.policy.allow;

import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;
import top.egon.cola.component.accessguard.store.AllowListStore;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class AllowListPolicy implements GuardPolicy {

    private final AllowListStore store;

    public AllowListPolicy(AllowListStore store) {
        this.store = store;
    }

    @Override
    public GuardPolicyType type() {
        return GuardPolicyType.ALLOW_LIST;
    }

    @Override
    public PolicyResult evaluate(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.AllowListConfig config = admission.allowList();
        if (!config.enabled()) {
            return PolicyResult.pass();
        }
        boolean member = config.matchesStatic(context.keyHash(), context.rawSubject(), context.clientIp())
                || store.containsEffective(
                context.ruleId(), config.dataVersion(), context.keyHash(), context.clientIp());
        return decide(config, member);
    }

    @Override
    public CompletionStage<PolicyResult> evaluateAsync(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.AllowListConfig config = admission.allowList();
        if (!config.enabled()) {
            return CompletableFuture.completedFuture(PolicyResult.pass());
        }
        if (config.matchesStatic(context.keyHash(), context.rawSubject(), context.clientIp())) {
            return CompletableFuture.completedFuture(decide(config, true));
        }
        return store.containsEffectiveAsync(
                        context.ruleId(), config.dataVersion(), context.keyHash(), context.clientIp())
                .thenApply(member -> decide(config, Boolean.TRUE.equals(member)));
    }

    private static PolicyResult decide(AdmissionConfig.AllowListConfig config, boolean member) {
        if (config.mode() == AllowListMode.GATE) {
            return member ? PolicyResult.pass() : PolicyResult.reject(GuardDecision.ALLOW_LIST_MISS);
        }
        if (!member) {
            return PolicyResult.pass();
        }
        return PolicyResult.passWithBypass(Set.of(GuardPolicyType.DENY_LIST));
    }
}
