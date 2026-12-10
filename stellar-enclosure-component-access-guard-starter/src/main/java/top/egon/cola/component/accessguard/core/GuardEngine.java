package top.egon.cola.component.accessguard.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface GuardEngine {

    /**
     * Evaluates admission only; the default engine finishes the resulting outcome without running the continuation.
     */
    GuardOutcome evaluate(GuardInvocation invocation);

    /**
     * Creates the deferred lifecycle consumed by asynchronous and reactive adapters.
     */
    default PreparedGuardExecution prepare(GuardInvocation invocation) {
        throw new UnsupportedOperationException("GuardEngine does not support deferred execution");
    }

    /**
     * Non-blocking variant of {@link #prepare(GuardInvocation)} for reactive and CompletionStage adapters.
     */
    default CompletionStage<PreparedGuardExecution> prepareAsync(GuardInvocation invocation) {
        try {
            return CompletableFuture.completedFuture(prepare(invocation));
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    /**
     * Executes one invocation and returns the business or rejection-resolution value.
     */
    Object execute(GuardInvocation invocation) throws Throwable;
}
