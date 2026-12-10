package top.egon.cola.component.accessguard.adapter.aop;

import org.aopalliance.intercept.MethodInvocation;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import top.egon.cola.component.accessguard.key.contributor.ClientIpKeyContributor;
import top.egon.cola.component.accessguard.key.contributor.PrincipalKeyContributor;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Bridges active Servlet HTTP request and user Principal into AOP {@code GuardInvocation} attributes
 * without requiring {@code jakarta.servlet-api} as a compile-time dependency, so {@code CLIENT_IP},
 * {@code HTTP_HEADER}, and {@code PRINCIPAL} work out of the box in Spring MVC.
 */
public final class ServletGuardInvocationEnricher implements GuardInvocationAttributeEnricher {

    private static final ClassValue<MethodHandle> GET_REQUEST_HANDLE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            return findNoArgHandle(type, "getRequest");
        }
    };

    private static final ClassValue<MethodHandle> GET_USER_PRINCIPAL_HANDLE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            return findNoArgHandle(type, "getUserPrincipal");
        }
    };

    @Override
    public void enrich(MethodInvocation invocation, Map<String, Object> attributes) {
        RequestAttributes requestAttributes = RequestContextHolder.getRequestAttributes();
        if (requestAttributes == null) {
            return;
        }
        MethodHandle getRequest = GET_REQUEST_HANDLE.get(requestAttributes.getClass());
        if (getRequest == null) {
            return;
        }
        Object request;
        try {
            request = getRequest.invoke(requestAttributes);
        } catch (Throwable ignored) {
            return;
        }
        if (request == null) {
            return;
        }
        attributes.putIfAbsent(ClientIpKeyContributor.HTTP_REQUEST_ATTRIBUTE, request);
        MethodHandle getPrincipal = GET_USER_PRINCIPAL_HANDLE.get(request.getClass());
        if (getPrincipal != null) {
            try {
                Object principal = getPrincipal.invoke(request);
                if (principal != null) {
                    attributes.putIfAbsent(PrincipalKeyContributor.PRINCIPAL_ATTRIBUTE, principal);
                }
            } catch (Throwable ignored) {
                // Ignore if principal cannot be read from custom request wrapper.
            }
        }
    }

    private static MethodHandle findNoArgHandle(Class<?> type, String methodName) {
        try {
            Method method = type.getMethod(methodName);
            method.trySetAccessible();
            return MethodHandles.lookup().unreflect(method);
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return null;
        }
    }
}
