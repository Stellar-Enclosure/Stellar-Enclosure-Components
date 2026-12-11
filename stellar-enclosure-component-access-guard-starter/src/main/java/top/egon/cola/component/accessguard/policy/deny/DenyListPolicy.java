package top.egon.cola.component.accessguard.policy.deny;

import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.policy.GuardContext;
import top.egon.cola.component.accessguard.policy.GuardPolicy;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.PolicyResult;
import top.egon.cola.component.accessguard.store.DenyListStore;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public final class DenyListPolicy implements GuardPolicy {

    private final DenyListStore store;

    public DenyListPolicy(DenyListStore store) {
        this.store = store;
    }

    @Override
    public GuardPolicyType type() {
        return GuardPolicyType.DENY_LIST;
    }

    @Override
    public PolicyResult evaluate(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.DenyListConfig config = admission.denyList();
        if (!config.enabled()) {
            return PolicyResult.pass();
        }
        boolean hit = config.matchesStatic(context.keyHash(), context.rawSubject(), context.clientIp())
                || store.containsEffective(
                context.ruleId(), config.dataVersion(), context.keyHash(), context.clientIp());
        return hit ? PolicyResult.reject(GuardDecision.DENY_LIST_HIT) : PolicyResult.pass();
    }

    @Override
    public CompletionStage<PolicyResult> evaluateAsync(GuardContext context, AdmissionConfig admission) {
        AdmissionConfig.DenyListConfig config = admission.denyList();
        if (!config.enabled()) {
            return CompletableFuture.completedFuture(PolicyResult.pass());
        }
        if (config.matchesStatic(context.keyHash(), context.rawSubject(), context.clientIp())) {
            return CompletableFuture.completedFuture(PolicyResult.reject(GuardDecision.DENY_LIST_HIT));
        }
        return store.containsEffectiveAsync(
                        context.ruleId(), config.dataVersion(), context.keyHash(), context.clientIp())
                .thenApply(hit -> Boolean.TRUE.equals(hit)
                        ? PolicyResult.reject(GuardDecision.DENY_LIST_HIT)
                        : PolicyResult.pass());
    }
}
