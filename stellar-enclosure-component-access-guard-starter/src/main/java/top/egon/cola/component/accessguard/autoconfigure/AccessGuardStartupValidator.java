package top.egon.cola.component.accessguard.autoconfigure;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.util.ClassUtils;
import top.egon.cola.component.accessguard.adapter.aop.GuardBinding;
import top.egon.cola.component.accessguard.adapter.aop.GuardBindingResolver;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanResolver;
import top.egon.cola.component.accessguard.execution.reactive.ReactiveGuardExecutor;
import top.egon.cola.component.accessguard.store.AccessGuardStorageIntegration;
import top.egon.cola.component.common.core.validation.BaseValidator;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class AccessGuardStartupValidator extends BaseValidator implements SmartInitializingSingleton {

    private final AccessGuardProperties properties;
    private final GuardPlanResolver planResolver;
    private final GuardBindingResolver bindingResolver;
    private final ListableBeanFactory beanFactory;
    private final ObjectProvider<AccessGuardStorageIntegration> storageIntegrations;
    private final ObjectProvider<ReactiveGuardExecutor> reactiveExecutors;
    private final ValidationUtils validationUtils;

    public AccessGuardStartupValidator(
            AccessGuardProperties properties,
            GuardPlanResolver planResolver,
            GuardBindingResolver bindingResolver,
            ListableBeanFactory beanFactory,
            ObjectProvider<AccessGuardStorageIntegration> storageIntegrations,
            ObjectProvider<ReactiveGuardExecutor> reactiveExecutors,
            ValidationUtils validationUtils
    ) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.planResolver = Objects.requireNonNull(planResolver, "planResolver");
        this.bindingResolver = Objects.requireNonNull(bindingResolver, "bindingResolver");
        this.beanFactory = Objects.requireNonNull(beanFactory, "beanFactory");
        this.storageIntegrations = Objects.requireNonNull(storageIntegrations, "storageIntegrations");
        this.reactiveExecutors = Objects.requireNonNull(reactiveExecutors, "reactiveExecutors");
        this.validationUtils = Objects.requireNonNull(validationUtils, "validationUtils");
    }

    @Override
    protected ValidationUtils getValidationUtils() {
        return validationUtils;
    }

    @Override
    public void afterSingletonsInstantiated() {
        validateBean(properties);
        if (!properties.getRules().isEmpty()
                && (properties.getKey().getHmacSecret() == null
                || properties.getKey().getHmacSecret().isBlank())) {
            throw new IllegalStateException("Access Guard key HMAC secret must not be blank when rules are configured");
        }
        validateStorageIntegration();
        properties.getRules().keySet().forEach(planResolver::resolve);
        if (properties.getEngine() != AccessGuardEngine.DISABLED) {
            validateGuardedBeans();
        }
    }

    private void validateStorageIntegration() {
        if (properties.getStorage() != AccessGuardProperties.Storage.REDISSON) {
            return;
        }
        List<AccessGuardStorageIntegration> installed = storageIntegrations.orderedStream()
                .filter(integration -> AccessGuardProperties.Storage.REDISSON.name().equals(integration.storage()))
                .toList();
        if (installed.size() != 1) {
            throw new IllegalStateException(
                    "REDISSON storage requires exactly one Access Guard Redisson integration; found "
                            + installed.size());
        }
    }

    private void validateGuardedBeans() {
        Set<Class<?>> types = new LinkedHashSet<>();
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            Class<?> beanType = beanFactory.getType(beanName, false);
            if (beanType != null) {
                types.add(ClassUtils.getUserClass(beanType));
            }
        }
        types.forEach(this::validateGuardedType);
    }

    private void validateGuardedType(Class<?> type) {
        for (Method method : allMethods(type)) {
            bindingResolver.resolve(method, type).ifPresent(binding -> validateBinding(method, binding));
        }
    }

    private void validateBinding(Method method, GuardBinding binding) {
        if (isReactive(method) && reactiveExecutors.orderedStream().count() != 1L) {
            throw new IllegalStateException(
                    "Reactive Access Guard method requires exactly one Reactor adapter: "
                            + method.toGenericString());
        }
        GuardPlan plan = planResolver.resolve(binding.ruleId()).plan();
        validateDedicatedBinding(binding, plan);
    }

    private static boolean isReactive(Method method) {
        String returnType = method.getReturnType().getName();
        return "reactor.core.publisher.Mono".equals(returnType)
                || "reactor.core.publisher.Flux".equals(returnType);
    }

    private static void validateDedicatedBinding(GuardBinding binding, GuardPlan plan) {
        if (binding.kind() == GuardBinding.Kind.ACCESS) {
            return;
        }
        if (binding.kind() == GuardBinding.Kind.ALLOW_LIST && !plan.admission().allowList().enabled()) {
            throw new IllegalStateException(
                    "Dedicated @AllowListGuard binding requires allow-list to be enabled for rule " + plan.id());
        }
    }

    private static Set<Method> allMethods(Class<?> type) {
        Set<Method> methods = new LinkedHashSet<>(Arrays.asList(type.getMethods()));
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            methods.addAll(Arrays.asList(current.getDeclaredMethods()));
        }
        return methods;
    }
}
