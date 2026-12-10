package top.egon.cola.component.accessguard.key.contributor;

import top.egon.cola.component.accessguard.common.exception.GuardKeyResolutionException;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

final class HttpRequestAccess {

    private static final ClassValue<AccessHandles> HANDLE_CACHE = new ClassValue<>() {
        @Override
        protected AccessHandles computeValue(Class<?> type) {
            return new AccessHandles(
                    findHandle(type, "getRemoteAddr"),
                    findHandle(type, "getHeader", String.class));
        }
    };

    private HttpRequestAccess() {
    }

    static String remoteAddress(Object request) {
        if (request == null) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_MISSING");
        }
        MethodHandle handle = HANDLE_CACHE.get(request.getClass()).remoteAddr();
        if (handle == null) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_UNREADABLE");
        }
        try {
            Object value = handle.invoke(request);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable throwable) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_UNREADABLE");
        }
    }

    static String header(Object request, String name) {
        if (request == null) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_MISSING");
        }
        MethodHandle handle = HANDLE_CACHE.get(request.getClass()).header();
        if (handle == null) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_UNREADABLE");
        }
        try {
            Object value = handle.invoke(request, name);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable throwable) {
            throw new GuardKeyResolutionException("HTTP_REQUEST_UNREADABLE");
        }
    }

    private static MethodHandle findHandle(Class<?> type, String methodName, Class<?>... parameterTypes) {
        try {
            Method method = type.getMethod(methodName, parameterTypes);
            method.trySetAccessible();
            return MethodHandles.lookup().unreflect(method);
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return null;
        }
    }

    private record AccessHandles(MethodHandle remoteAddr, MethodHandle header) {
    }
}
