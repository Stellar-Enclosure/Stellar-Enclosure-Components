package top.egon.cola.component.accessguard.execution;

import top.egon.cola.component.accessguard.common.exception.ExecutorRejectedException;
import top.egon.cola.component.accessguard.common.exception.GuardOperationException;
import top.egon.cola.component.accessguard.common.exception.TimeLimitExceededException;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

abstract class AbstractExecutorTimeLimiter implements TimeLimiter, AutoCloseable {

    private final ExecutorService executor;
    private final TimeLimiterType expectedType;

    protected AbstractExecutorTimeLimiter(ExecutorService executor, TimeLimiterType expectedType) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.expectedType = Objects.requireNonNull(expectedType, "expectedType");
    }

    @Override
    public final Object execute(GuardInvocation invocation, ExecutionConfig.TimeLimitConfig config) throws Throwable {
        Objects.requireNonNull(invocation, "invocation");
        validate(config);
        Future<Object> future;
        try {
            future = executor.submit(() -> {
                try {
                    return invocation.continuation().execute();
                } catch (Throwable throwable) {
                    throw new GuardOperationException(throwable);
                }
            });
        } catch (RejectedExecutionException exception) {
            throw new ExecutorRejectedException(exception);
        }
        try {
            return future.get(config.timeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException exception) {
            if (config.cancelRunningTask()) {
                future.cancel(true);
            }
            throw new TimeLimitExceededException(config.timeout());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            throw cause instanceof GuardOperationException operationException
                    ? operationException.getCause()
                    : cause;
        }
    }

    @Override
    public final void close() {
        executor.shutdownNow();
    }

    private void validate(ExecutionConfig.TimeLimitConfig config) {
        Objects.requireNonNull(config, "config");
        if (config.mode() != TimeLimitMode.ENFORCE || config.executor() != expectedType) {
            throw new IllegalArgumentException(expectedType + " is valid only for ENFORCE");
        }
    }
}
