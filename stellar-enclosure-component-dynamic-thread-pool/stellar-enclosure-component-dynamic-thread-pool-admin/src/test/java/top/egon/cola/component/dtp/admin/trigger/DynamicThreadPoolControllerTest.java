package top.egon.cola.component.dtp.admin.trigger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mapstruct.factory.Mappers;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.dtp.admin.trigger.converter.ResizeExecutorConverter;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.bind.annotation.CrossOrigin;
import top.egon.cola.component.common.trace.TraceContext;
import top.egon.cola.component.dtp.domain.model.entity.ExecutorSnapshot;
import top.egon.cola.component.dtp.domain.model.entity.ExecutorUpdateCommand;
import top.egon.cola.component.dtp.domain.model.valobj.ExecutorKind;
import top.egon.cola.component.dtp.registry.IRegistry;
import top.egon.cola.component.dtp.registry.model.DtpAuditEvent;
import top.egon.cola.component.dtp.registry.model.DtpConfigChangeMessage;
import top.egon.cola.component.dtp.admin.trigger.model.ResizeExecutorRequest;
import top.egon.cola.component.dtp.admin.trigger.model.VirtualLimitRequest;
import top.egon.cola.component.dtp.admin.types.Response;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @ClassName: DynamicThreadPoolControllerTest
 * @description: 动态线程池 Controller 单元测试
 * @author: 有罗敷的马同学
 * @datetime: 2026Year-03Month-31Day
 * @Version: 1.0
 */
@ExtendWith(MockitoExtension.class)
public class DynamicThreadPoolControllerTest {

    @Mock
    private IRegistry mockRegistry;

    @Spy
    private ResizeExecutorConverter converter = Mappers.getMapper(ResizeExecutorConverter.class);

    @Mock
    private ValidationUtils validation;

    @InjectMocks
    private DynamicThreadPoolController controller;

    @AfterEach
    public void tearDown() {
        TraceContext.clearOwnedKeys();
    }

    @Test
    public void shouldNotAllowWildcardCorsAtClassLevel() {
        CrossOrigin crossOrigin = DynamicThreadPoolController.class.getAnnotation(CrossOrigin.class);

        assertNull(crossOrigin);
    }

    @Test
    public void shouldQueryApps() {
        when(mockRegistry.queryApps()).thenReturn(Set.of("order-app"));

        Response<Set<String>> response = controller.queryApps();

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertEquals(Set.of("order-app"), response.getData());
    }

    @Test
    public void shouldQueryInstances() {
        when(mockRegistry.queryInstances("order-app")).thenReturn(Set.of("order-8093"));

        Response<Set<String>> response = controller.queryInstances("order-app");

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertEquals(Set.of("order-8093"), response.getData());
    }

    @Test
    public void shouldQueryExecutors() {
        ExecutorSnapshot snapshot = new ExecutorSnapshot();
        snapshot.setExecutorName("orderExecutor");
        when(mockRegistry.querySnapshots("order-app", "order-8093")).thenReturn(List.of(snapshot));

        Response<List<ExecutorSnapshot>> response = controller.queryExecutors("order-app", "order-8093");

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertEquals(1, response.getData().size());
        assertSame(snapshot, response.getData().get(0));
    }

    @Test
    public void shouldRejectGlobWildcardsInPathVariables() {
        Response<List<ExecutorSnapshot>> response = controller.queryExecutors("*", "order-8093");

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        verify(mockRegistry, never()).querySnapshots(any(), any());
    }

    @Test
    public void shouldRejectInvalidEventDateFormat() {
        Response<List<DtpAuditEvent>> response = controller.queryEvents("order-app", "2026-06-30");

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        verify(mockRegistry, never()).queryAuditEvents(any(), any());
    }

    @Test
    public void shouldQueryExecutor() {
        ExecutorSnapshot snapshot = new ExecutorSnapshot();
        snapshot.setExecutorName("orderExecutor");
        when(mockRegistry.querySnapshot("order-app", "order-8093", "orderExecutor")).thenReturn(snapshot);

        Response<ExecutorSnapshot> response = controller.queryExecutor("order-app", "order-8093", "orderExecutor");

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertSame(snapshot, response.getData());
    }

    @Test
    public void shouldPublishResizeMessage() {
        TraceContext requestContext = TraceContext.root("request-resize");
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);
        request.setKeepAliveSeconds(30L);
        request.setAllowCoreThreadTimeOut(true);
        request.setOperator("admin");
        when(mockRegistry.publishConfigChangeWithResult(any())).thenReturn(1L);

        Response<Boolean> response;
        try (TraceContext.Scope ignored = requestContext.open()) {
            response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);
        }

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertEquals(requestContext.traceId(), response.getTraceId());
        assertTrue(response.getData());
        ArgumentCaptor<DtpConfigChangeMessage> captor = ArgumentCaptor.forClass(DtpConfigChangeMessage.class);
        verify(mockRegistry).publishConfigChangeWithResult(captor.capture());
        DtpConfigChangeMessage message = captor.getValue();
        assertNotNull(message.getMessageId());
        assertTraceCarrier(message, requestContext);
        assertEquals("order-app", message.getAppName());
        assertEquals("order-8093", message.getInstanceId());
        assertEquals("orderExecutor", message.getExecutorName());
        assertEquals(ExecutorKind.PLATFORM_THREAD_POOL, message.getExecutorKind());
        assertEquals("admin", message.getOperator());
        assertNotNull(message.getTimestamp());
        ExecutorUpdateCommand command = message.getPayload();
        assertEquals("order-app", command.getAppName());
        assertEquals("order-8093", command.getInstanceId());
        assertEquals("orderExecutor", command.getExecutorName());
        assertEquals(ExecutorKind.PLATFORM_THREAD_POOL, command.getExecutorKind());
        assertEquals(4, command.getCorePoolSize());
        assertEquals(16, command.getMaximumPoolSize());
        assertEquals(30L, command.getKeepAliveSeconds());
        assertTrue(command.getAllowCoreThreadTimeOut());
        assertNull(command.getConcurrencyLimit());
        assertEquals("admin", command.getOperator());
    }

    @Test
    public void shouldPublishSpringTaskExecutorResizeMessage() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.SPRING_THREAD_POOL_TASK_EXECUTOR);
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);
        request.setOperator("admin");
        when(mockRegistry.publishConfigChangeWithResult(any())).thenReturn(1L);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "taskExecutor", request);

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertTrue(response.getData());
        ArgumentCaptor<DtpConfigChangeMessage> captor = ArgumentCaptor.forClass(DtpConfigChangeMessage.class);
        verify(mockRegistry).publishConfigChangeWithResult(captor.capture());
        DtpConfigChangeMessage message = captor.getValue();
        assertEquals(ExecutorKind.SPRING_THREAD_POOL_TASK_EXECUTOR, message.getExecutorKind());
        assertEquals(ExecutorKind.SPRING_THREAD_POOL_TASK_EXECUTOR, message.getPayload().getExecutorKind());
        assertEquals("taskExecutor", message.getExecutorName());
    }

    @Test
    public void shouldNotPublishInvalidResizeMessage() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        request.setCorePoolSize(16);
        request.setMaximumPoolSize(4);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("corePoolSize"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldNotPublishResizeWhenCoreTimeoutHasInvalidKeepAlive() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);
        request.setAllowCoreThreadTimeOut(true);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("keepAliveSeconds"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldNotPublishResizeWhenExecutorKindMissing() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("executorKind"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldNotPublishResizeWhenExecutorKindIsVirtual() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.VIRTUAL_THREAD_PER_TASK);
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("executorKind"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldNotPublishResizeWhenExecutorKindUnsupported() {
        ResizeExecutorRequest request = new ResizeExecutorRequest();
        request.setExecutorKind(ExecutorKind.UNKNOWN);
        request.setCorePoolSize(4);
        request.setMaximumPoolSize(16);

        Response<Boolean> response = controller.resizeExecutor("order-app", "order-8093", "orderExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("executorKind"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldPublishVirtualLimitMessage() {
        TraceContext requestContext = TraceContext.root("request-virtual-limit");
        VirtualLimitRequest request = new VirtualLimitRequest();
        request.setConcurrencyLimit(200);
        request.setOperator("ops");
        when(mockRegistry.publishConfigChangeWithResult(any())).thenReturn(1L);

        Response<Boolean> response;
        try (TraceContext.Scope ignored = requestContext.open()) {
            response = controller.updateVirtualLimit("order-app", "order-8093", "virtualExecutor", request);
        }

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertTrue(response.getData());
        ArgumentCaptor<DtpConfigChangeMessage> captor = ArgumentCaptor.forClass(DtpConfigChangeMessage.class);
        verify(mockRegistry).publishConfigChangeWithResult(captor.capture());
        DtpConfigChangeMessage message = captor.getValue();
        assertEquals(ExecutorKind.VIRTUAL_THREAD_PER_TASK, message.getExecutorKind());
        assertEquals("virtualExecutor", message.getExecutorName());
        assertEquals("ops", message.getOperator());
        assertEquals(ExecutorKind.VIRTUAL_THREAD_PER_TASK, message.getPayload().getExecutorKind());
        assertEquals(200, message.getPayload().getConcurrencyLimit());
        assertNull(message.getPayload().getCorePoolSize());
        assertNull(message.getPayload().getMaximumPoolSize());
        assertTraceCarrier(message, requestContext);
    }

    @Test
    public void shouldNotPublishInvalidVirtualLimitMessage() {
        VirtualLimitRequest request = new VirtualLimitRequest();
        request.setConcurrencyLimit(0);

        Response<Boolean> response = controller.updateVirtualLimit("order-app", "order-8093", "virtualExecutor", request);

        assertEquals(Response.Code.ILLEGAL_PARAMETER.getStatus(), response.getCode());
        assertFalse(response.getData());
        assertTrue(response.getInfo().contains("concurrencyLimit"));
        verify(mockRegistry, never()).publishConfigChangeWithResult(any());
    }

    @Test
    public void shouldQueryEvents() {
        DtpAuditEvent event = new DtpAuditEvent();
        event.setAppName("order-app");
        when(mockRegistry.queryAuditEvents("order-app", "20260630")).thenReturn(List.of(event));

        Response<List<DtpAuditEvent>> response = controller.queryEvents("order-app", "20260630");

        assertEquals(Response.Code.SUCCESS.getStatus(), response.getCode());
        assertEquals(1, response.getData().size());
        assertSame(event, response.getData().get(0));
    }

    @Test
    public void shouldReturnTraceIdFromTraceContext() {
        TraceContext traceContext = TraceContext.root("request-controller");
        when(mockRegistry.queryApps()).thenReturn(Set.of("order-app"));

        Response<Set<String>> response;
        try (TraceContext.Scope ignored = traceContext.open()) {
            response = controller.queryApps();
        }

        assertEquals(traceContext.traceId(), response.getTraceId());
    }

    private void assertTraceCarrier(DtpConfigChangeMessage message, TraceContext expected) {
        TraceContext extracted = TraceContext.fromHeaders(name -> {
            if (TraceContext.TRACEPARENT_HEADER.equals(name)) {
                return message.getTraceparent();
            }
            if (TraceContext.TRACESTATE_HEADER.equals(name)) {
                return message.getTracestate();
            }
            if (TraceContext.REQUEST_ID_HEADER.equals(name)) {
                return message.getRequestId();
            }
            return null;
        }, false);
        assertEquals(expected.traceId(), extracted.traceId());
        assertEquals(expected.requestId(), extracted.requestId());
        assertNotNull(extracted.parentSpanId());
        assertFalse(expected.spanId().equals(extracted.parentSpanId()));
    }

}
