package top.egon.cola.component.accessguard.execution.reactive;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.core.PreparedGuardExecution;

import java.util.Objects;
import java.util.concurrent.CompletionStage;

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
            prepared.finish(prepared.admission(), false, null);
            return Mono.error(new AccessGuardRejectedException(prepared.admission()));
        }
        Object value;
        try {
            value = invocation.continuation().execute();
        } catch (Throwable throwable) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", throwable);
            return Mono.error(throwable);
        }
        if (!(value instanceof Mono<?> source)) {
            IllegalStateException invalid = new IllegalStateException("Mono guard method did not return Mono");
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", invalid);
            return Mono.error(invalid);
        }
        return withCancellation(prepared, source
                .doOnSuccess(terminalValue -> prepared.finish(prepared.complete(terminalValue)))
                .onErrorResume(error -> {
                    if (error instanceof AccessGuardRejectedException rejected) {
                        prepared.finish(rejected.outcome(), true, rejected);
                    } else {
                        prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", error);
                    }
                    return Mono.error(error);
                }));
    }

    private Flux<?> executeFlux(GuardInvocation invocation, PreparedGuardExecution prepared) {
        prepared.stage("admission", prepared.admission());
        if (!prepared.admitted()) {
            prepared.finish(prepared.admission(), false, null);
            return Flux.error(new AccessGuardRejectedException(prepared.admission()));
        }
        Object value;
        try {
            value = invocation.continuation().execute();
        } catch (Throwable throwable) {
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", throwable);
            return Flux.error(throwable);
        }
        if (!(value instanceof Flux<?> source)) {
            IllegalStateException invalid = new IllegalStateException("Flux guard method did not return Flux");
            prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", invalid);
            return Flux.error(invalid);
        }
        return withCancellation(prepared, source
                .doOnComplete(() -> prepared.finish(prepared.complete(null)))
                .onErrorResume(error -> {
                    if (error instanceof AccessGuardRejectedException rejected) {
                        prepared.finish(rejected.outcome(), true, rejected);
                    } else {
                        prepared.recordFailure(GuardDecision.BUSINESS_EXCEPTION, "BUSINESS_EXCEPTION", error);
                    }
                    return Flux.error(error);
                }));
    }

    private static <T> Mono<T> withCancellation(PreparedGuardExecution prepared, Mono<T> publisher) {
        return publisher.doFinally(signalType -> {
            if (signalType == SignalType.CANCEL) {
                prepared.cancel();
            }
        });
    }

    private static <T> Flux<T> withCancellation(PreparedGuardExecution prepared, Flux<T> publisher) {
        return publisher.doFinally(signalType -> {
            if (signalType == SignalType.CANCEL) {
                prepared.cancel();
            }
        });
    }
}
