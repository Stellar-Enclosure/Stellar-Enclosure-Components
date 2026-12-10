package top.egon.cola.component.accessguard.adapter.aop;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import top.egon.cola.component.accessguard.core.GuardEngine;
import top.egon.cola.component.accessguard.core.GuardInvocation;
import top.egon.cola.component.accessguard.execution.async.CompletionStageGuardExecutor;
import top.egon.cola.component.accessguard.execution.reactive.ReactiveGuardExecutor;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

public final class SpringAopAccessGuardAdvisor extends StaticMethodMatcherPointcutAdvisor
        implements MethodInterceptor {

    private final GuardBindingResolver bindingResolver;
    private final Supplier<GuardEngine> engineSupplier;
    private final Supplier<CompletionStageGuardExecutor> completionStageExecutorSupplier;
    private final Supplier<ReactiveGuardExecutor> reactiveExecutorSupplier;
    private final Supplier<List<GuardInvocationAttributeEnricher>> enrichersSupplier;

    public SpringAopAccessGuardAdvisor(GuardBindingResolver bindingResolver, GuardEngine engine) {
        this(bindingResolver, engine, new CompletionStageGuardExecutor(engine), null);
    }

    public SpringAopAccessGuardAdvisor(
            GuardBindingResolver bindingResolver,
            GuardEngine engine,
            CompletionStageGuardExecutor completionStageExecutor,
            ReactiveGuardExecutor reactiveExecutor
    ) {
        this.bindingResolver = Objects.requireNonNull(bindingResolver, "bindingResolver");
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(completionStageExecutor, "completionStageExecutor");
        this.engineSupplier = () -> engine;
        this.completionStageExecutorSupplier = () -> completionStageExecutor;
        this.reactiveExecutorSupplier = () -> reactiveExecutor;
        this.enrichersSupplier = List::of;
        setAdvice(this);
        setOrder(Ordered.HIGHEST_PRECEDENCE + 100);
    }

    /**
     * Lazy constructor used by Spring auto-configuration so the infrastructure {@code Advisor}
     * never eagerly instantiates {@code GuardEngine} (or Redis/Jackson/Micrometer) during the
     * {@code BeanPostProcessor} phase.
     */
    public SpringAopAccessGuardAdvisor(
            GuardBindingResolver bindingResolver,
            ObjectProvider<GuardEngine> engineProvider,
            ObjectProvider<CompletionStageGuardExecutor> completionStageExecutorProvider,
            ObjectProvider<ReactiveGuardExecutor> reactiveExecutorProvider,
            ObjectProvider<GuardInvocationAttributeEnricher> enrichersProvider
    ) {
        this.bindingResolver = Objects.requireNonNull(bindingResolver, "bindingResolver");
        Objects.requireNonNull(engineProvider, "engineProvider");
        Objects.requireNonNull(completionStageExecutorProvider, "completionStageExecutorProvider");
        Objects.requireNonNull(reactiveExecutorProvider, "reactiveExecutorProvider");
        Objects.requireNonNull(enrichersProvider, "enrichersProvider");
        this.engineSupplier = engineProvider::getObject;
        this.completionStageExecutorSupplier = completionStageExecutorProvider::getObject;
        this.reactiveExecutorSupplier = reactiveExecutorProvider::getIfAvailable;
        this.enrichersSupplier = () -> enrichersProvider.orderedStream().toList();
        setAdvice(this);
        setOrder(Ordered.HIGHEST_PRECEDENCE + 100);
    }

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        return bindingResolver.resolve(method, targetClass).isPresent();
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Object target = invocation.getThis();
        Class<?> targetClass = target == null
                ? invocation.getMethod().getDeclaringClass()
                : AopUtils.getTargetClass(target);
        GuardBinding binding = bindingResolver.resolve(invocation.getMethod(), targetClass)
                .orElseThrow(() -> new IllegalStateException("Access Guard binding disappeared after proxy matching"));
        GuardInvocation guardInvocation = SpringAopGuardInvocation.create(invocation, binding, enrichersSupplier.get());
        Class<?> returnType = guardInvocation.executable() instanceof Method method
                ? method.getReturnType()
                : invocation.getMethod().getReturnType();
        if (CompletionStage.class.isAssignableFrom(returnType)) {
            return completionStageExecutorSupplier.get().guard(guardInvocation);
        }
        ReactiveGuardExecutor reactiveExecutor = reactiveExecutorSupplier.get();
        if (reactiveExecutor != null && reactiveExecutor.supports(returnType)) {
            return reactiveExecutor.guard(guardInvocation, returnType);
        }
        if (returnType.getName().startsWith("reactor.core.publisher.")) {
            throw new IllegalStateException("Reactive Access Guard method requires Reactor adapter");
        }
        return engineSupplier.get().execute(guardInvocation);
    }
}
