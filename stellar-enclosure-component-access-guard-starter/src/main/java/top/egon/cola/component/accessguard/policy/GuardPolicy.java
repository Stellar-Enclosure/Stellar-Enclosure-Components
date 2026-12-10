package top.egon.cola.component.accessguard.policy;

import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface GuardPolicy {

    GuardPolicyType type();

    PolicyResult evaluate(GuardContext context, AdmissionConfig admission);

    default CompletionStage<PolicyResult> evaluateAsync(GuardContext context, AdmissionConfig admission) {
        try {
            return CompletableFuture.completedFuture(evaluate(context, admission));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }
}
