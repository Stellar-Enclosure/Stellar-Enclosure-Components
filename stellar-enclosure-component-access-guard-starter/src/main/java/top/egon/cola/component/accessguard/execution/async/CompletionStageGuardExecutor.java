package top.egon.cola.component.accessguard.execution.async;

import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.GuardExecutionResult;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.PreparedGuardExecution;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

public final class CompletionStageGuardExecutor {

    private final GuardEngine engine;

    public CompletionStageGuardExecutor(GuardEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    public <T> CompletionStage<T> guard(GuardInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        CompletionStage<PreparedGuardExecution> preparedStage;
        try {
            preparedStage = engine.prepareAsync(invocation);
            if (preparedStage == null) {
                preparedStage = CompletableFuture.completedFuture(engine.prepare(invocation));
            }
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
        return preparedStage.thenCompose(prepared -> {
            PreparedGuardExecution effective = prepared != null ? prepared : engine.prepare(invocation);
            return executePrepared(invocation, effective);
        });
    }

    private <T> CompletionStage<T> executePrepared(
            GuardInvocation invocation,
            PreparedGuardExecution prepared
    ) {
        prepared.stage("admission", prepared.admission());
        if (!prepared.admitted()) {
            prepared.finish(prepared.admission(), false, null);
            return CompletableFuture.failedFuture(new AccessGuardRejectedException(prepared.admission()));
        }

        CompletionStage<?> source;
        try {
            Object value = invocation.continuation().execute();
            if (!(value instanceof CompletionStage<?> stage)) {
                throw new IllegalStateException("CompletionStage method returned " + typeName(value));
            }
            source = stage;
        } catch (Throwable throwable) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", throwable);
            return CompletableFuture.failedFuture(throwable);
        }

        CompletionStage<CompletionStage<T>> composed = source.handle((value, failure) -> {
            if (failure == null) {
                return CompletionStageGuardExecutor.<T>completed(prepared, prepared.complete(value));
            }
            Throwable cause = unwrap(failure);
            if (cause instanceof CancellationException) {
                prepared.cancel();
                return CompletableFuture.<T>failedFuture(cause);
            }
            if (cause instanceof AccessGuardRejectedException rejected) {
                prepared.finish(rejected.outcome(), true, rejected);
                return CompletableFuture.<T>failedFuture(cause);
            }
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", cause);
            return CompletableFuture.<T>failedFuture(cause);
        });
        return composed.thenCompose(Function.identity());
    }

    @SuppressWarnings("unchecked")
    private static <T> CompletionStage<T> completed(
            PreparedGuardExecution prepared,
            GuardExecutionResult<Object> result
    ) {
        prepared.finish(result);
        return CompletableFuture.completedFuture((T) result.value());
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }
}
