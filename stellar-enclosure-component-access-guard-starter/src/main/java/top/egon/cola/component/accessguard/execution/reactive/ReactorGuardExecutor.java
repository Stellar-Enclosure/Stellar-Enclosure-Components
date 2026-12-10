package top.egon.cola.component.accessguard.execution.reactive;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.GuardExecutionResult;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.PreparedGuardExecution;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.execution.TimeLimitMode;

import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;

public final class ReactorGuardExecutor implements ReactiveGuardExecutor {

    private final GuardEngine engine;

    public ReactorGuardExecutor(GuardEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    @Override
    public boolean supports(Class<?> returnType) {
        return Mono.class.isAssignableFrom(returnType) || Flux.class.isAssignableFrom(returnType);
    }

    @Override
    public Object guard(GuardInvocation invocation, Class<?> returnType) {
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(returnType, "returnType");
        if (Mono.class.isAssignableFrom(returnType)) {
            return Mono.defer(() -> prepareMonoStage(invocation)
                    .flatMap(prepared -> executeMono(invocation, prepared)));
        }
        if (Flux.class.isAssignableFrom(returnType)) {
            return Flux.defer(() -> prepareMonoStage(invocation)
                    .flatMapMany(prepared -> executeFlux(invocation, prepared)));
        }
        throw new IllegalArgumentException("Unsupported reactive return type " + returnType.getName());
    }

    private Mono<PreparedGuardExecution> prepareMonoStage(GuardInvocation invocation) {
        CompletionStage<PreparedGuardExecution> stage;
        try {
            stage = engine.prepareAsync(invocation);
            if (stage == null) {
                return Mono.just(engine.prepare(invocation));
            }
        } catch (Throwable throwable) {
            return Mono.error(throwable);
        }
        return Mono.fromCompletionStage(stage)
                .switchIfEmpty(Mono.fromSupplier(() -> engine.prepare(invocation)));
    }

    private Mono<?> executeMono(GuardInvocation invocation, PreparedGuardExecution prepared) {
        prepared.stage("admission", prepared.admission());
        if (!prepared.admitted()) {
            return withCancellation(prepared, resolveMono(prepared, prepared::resolveAdmission));
        }
        Object value;
        try {
            value = invocation.continuation().execute();
        } catch (Throwable throwable) {
            return withCancellation(prepared, handleMonoBusinessFailure(prepared, throwable));
        }
        if (!(value instanceof Mono<?> source)) {
            IllegalStateException invalid = new IllegalStateException("Mono guard method did not return Mono");
            return withCancellation(prepared, handleMonoBusinessFailure(prepared, invalid));
        }
        Mono<Object> timed = mono(applyTimeout(source, prepared.execution().timeLimit()));
        return withCancellation(prepared, timed
                .doOnSuccess(terminalValue -> prepared.finish(prepared.complete(terminalValue)))
                .onErrorResume(error -> resolveMonoFailure(prepared, error)));
    }

    private Flux<?> executeFlux(GuardInvocation invocation, PreparedGuardExecution prepared) {
        prepared.stage("admission", prepared.admission());
        if (!prepared.admitted()) {
            return withCancellation(prepared, resolveFlux(prepared, prepared::resolveAdmission));
        }
        Object value;
        try {
            value = invocation.continuation().execute();
        } catch (Throwable throwable) {
            return withCancellation(prepared, handleFluxBusinessFailure(prepared, throwable));
        }
        if (!(value instanceof Flux<?> source)) {
            IllegalStateException invalid = new IllegalStateException("Flux guard method did not return Flux");
            return withCancellation(prepared, handleFluxBusinessFailure(prepared, invalid));
        }
        Flux<Object> timed = flux(applyTimeout(source, prepared.execution().timeLimit()));
        return withCancellation(prepared, timed
                .doOnComplete(() -> prepared.finish(prepared.complete(null)))
                .onErrorResume(error -> resolveFluxFailure(prepared, error)));
    }

    private Mono<Object> resolveMonoFailure(PreparedGuardExecution prepared, Throwable error) {
        if (error instanceof AccessGuardRejectedException rejected) {
            prepared.finish(rejected.outcome());
            return Mono.error(error);
        }
        if (error instanceof TimeoutException) {
            return resolveMono(prepared, () -> prepared.resolveFailure(
                    GuardDecision.TIME_LIMIT_EXCEEDED, "TIME_LIMIT_EXCEEDED"));
        }
        return handleMonoBusinessFailure(prepared, error);
    }

    private Flux<Object> resolveFluxFailure(PreparedGuardExecution prepared, Throwable error) {
        if (error instanceof AccessGuardRejectedException rejected) {
            prepared.finish(rejected.outcome());
            return Flux.error(error);
        }
        if (error instanceof TimeoutException) {
            return resolveFlux(prepared, () -> prepared.resolveFailure(
                    GuardDecision.TIME_LIMIT_EXCEEDED, "TIME_LIMIT_EXCEEDED"));
        }
        return handleFluxBusinessFailure(prepared, error);
    }

    private Mono<Object> handleMonoBusinessFailure(PreparedGuardExecution prepared, Throwable error) {
        if (error instanceof Error || !prepared.execution().rejection().handleBusinessException()) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION");
            return Mono.error(error);
        }
        return resolveMono(prepared, () -> prepared.resolveFailure(
                GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION"));
    }

    private Flux<Object> handleFluxBusinessFailure(PreparedGuardExecution prepared, Throwable error) {
        if (error instanceof Error || !prepared.execution().rejection().handleBusinessException()) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION");
            return Flux.error(error);
        }
        return resolveFlux(prepared, () -> prepared.resolveFailure(
                GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION"));
    }

    private static Mono<Object> resolveMono(
            PreparedGuardExecution prepared,
            Resolution resolution
    ) {
        try {
            GuardExecutionResult<Object> result = resolution.resolve();
            Object value = result.value();
            Mono<Object> resolved;
            if (value instanceof Mono<?> mono) {
                resolved = mono(mono);
            } else if (value instanceof Flux<?>) {
                resolved = Mono.error(new IllegalStateException("Mono guard fallback returned Flux"));
            } else {
                resolved = Mono.justOrEmpty(value);
            }
            return resolved
                    .doOnSuccess(ignored -> prepared.finish(result))
                    .doOnError(error -> finishResolutionError(prepared, result, error));
        } catch (AccessGuardRejectedException exception) {
            prepared.finish(exception.outcome());
            return Mono.error(exception);
        } catch (Throwable throwable) {
            prepared.finishResolutionFailure(prepared.admission());
            return Mono.error(throwable);
        }
    }

    private static Flux<Object> resolveFlux(
            PreparedGuardExecution prepared,
            Resolution resolution
    ) {
        try {
            GuardExecutionResult<Object> result = resolution.resolve();
            Object value = result.value();
            Flux<Object> resolved;
            if (value instanceof Flux<?> flux) {
                resolved = flux(flux);
            } else if (value instanceof Mono<?>) {
                resolved = Flux.error(new IllegalStateException("Flux guard fallback returned Mono"));
            } else {
                resolved = value == null ? Flux.empty() : Flux.just(value);
            }
            return resolved
                    .doOnComplete(() -> prepared.finish(result))
                    .doOnError(error -> finishResolutionError(prepared, result, error));
        } catch (AccessGuardRejectedException exception) {
            prepared.finish(exception.outcome());
            return Flux.error(exception);
        } catch (Throwable throwable) {
            prepared.finishResolutionFailure(prepared.admission());
            return Flux.error(throwable);
        }
    }

    private static void finishResolutionError(
            PreparedGuardExecution prepared,
            GuardExecutionResult<Object> result,
            Throwable error
    ) {
        if (error instanceof AccessGuardRejectedException rejected) {
            prepared.finish(rejected.outcome());
        } else {
            prepared.finishResolutionFailure(result.outcome());
        }
    }

    private static <T> Mono<T> applyTimeout(Mono<T> source, ExecutionConfig.TimeLimitConfig timeLimit) {
        return timeLimit.enabled() && timeLimit.mode() == TimeLimitMode.ENFORCE
                ? source.timeout(timeLimit.timeout())
                : source;
    }

    private static <T> Flux<T> applyTimeout(Flux<T> source, ExecutionConfig.TimeLimitConfig timeLimit) {
        return timeLimit.enabled() && timeLimit.mode() == TimeLimitMode.ENFORCE
                ? source.timeout(timeLimit.timeout())
                : source;
    }

    @SuppressWarnings("unchecked")
    private static Mono<Object> mono(Mono<?> source) {
        return (Mono<Object>) source;
    }

    @SuppressWarnings("unchecked")
    private static Flux<Object> flux(Flux<?> source) {
        return (Flux<Object>) source;
    }

    private static Mono<?> withCancellation(PreparedGuardExecution prepared, Mono<?> source) {
        return source.doFinally(signal -> cancelIfNecessary(prepared, signal));
    }

    private static Flux<?> withCancellation(PreparedGuardExecution prepared, Flux<?> source) {
        return source.doFinally(signal -> cancelIfNecessary(prepared, signal));
    }

    private static void cancelIfNecessary(PreparedGuardExecution prepared, SignalType signal) {
        if (signal == SignalType.CANCEL) {
            prepared.cancel();
        }
    }

    @FunctionalInterface
    private interface Resolution {

        GuardExecutionResult<Object> resolve() throws Throwable;
    }
}
