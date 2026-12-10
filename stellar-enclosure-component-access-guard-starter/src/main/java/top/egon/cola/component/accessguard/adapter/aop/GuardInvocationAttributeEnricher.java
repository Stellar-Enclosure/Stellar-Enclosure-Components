package top.egon.cola.component.accessguard.adapter.aop;

import org.aopalliance.intercept.MethodInvocation;

import java.util.Map;

/**
 * Optional SPI that populates invocation attributes (such as Servlet HTTP request or Principal)
 * when an AOP-intercepted method runs.
 */
@FunctionalInterface
public interface GuardInvocationAttributeEnricher {

    void enrich(MethodInvocation invocation, Map<String, Object> attributes);
}
