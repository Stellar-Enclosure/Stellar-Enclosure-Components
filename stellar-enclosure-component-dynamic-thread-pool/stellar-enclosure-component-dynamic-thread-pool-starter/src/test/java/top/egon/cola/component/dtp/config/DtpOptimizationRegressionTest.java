package top.egon.cola.component.dtp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.config.Config;
import org.springframework.mock.env.MockEnvironment;
import top.egon.cola.component.dtp.domain.IDynamicThreadPoolService;
import top.egon.cola.component.dtp.domain.model.entity.ExecutorSnapshot;
import top.egon.cola.component.dtp.domain.model.entity.ExecutorUpdateCommand;
import top.egon.cola.component.dtp.domain.model.entity.UpdateResult;
import top.egon.cola.component.dtp.domain.model.valobj.ExecutorKind;
import top.egon.cola.component.dtp.executor.ManagedExecutor;
import top.egon.cola.component.dtp.executor.ManagedExecutorRegistry;
import top.egon.cola.component.dtp.executor.adapter.ThreadPoolExecutorManagedExecutor;
import top.egon.cola.component.dtp.metrics.DtpMeterBinder;
import top.egon.cola.component.dtp.registry.IRegistry;
import top.egon.cola.component.dtp.registry.model.DtpConfigChangeMessage;
import top.egon.cola.component.dtp.registry.redis.DtpRedisCodecFactory;
import top.egon.cola.component.dtp.trigger.listener.ThreadPoolConfigAdjustListener;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DtpOptimizationRegressionTest {

    @Test
    void redisObjectMapperRejectsArbitraryNonDtpPolymorphicTypes() {
        ObjectMapper mapper = DtpRedisCodecFactory.createRedisObjectMapper();
        String maliciousJson = "{\"@class\":\"javax.script.ScriptEngineManager\"}";

        assertThatThrownBy(() -> mapper.readValue(maliciousJson, Object.class))
                .isInstanceOf(InvalidTypeIdException.class);
    }

    @Test
    void redisSingleServerConfigOmitsBlankPassword() {
        Config config = DtpRedisCodecFactory.createSingleServerConfig(
                "127.0.0.1", 6379, "   ", 0, 10, 5, 10000, 5000, 3, 1000, 0, true);

        assertThat(config.useSingleServer().getPassword()).isNull();
    }

    @Test
    void resolveInstanceIdDoesNotCollideOnZeroRandomPort() {
        MockEnvironment environment = new MockEnvironment().withProperty("server.port", "0");
        DynamicThreadPoolAutoProperties properties = new DynamicThreadPoolAutoProperties();

        String instanceId = DynamicThreadPoolAutoConfig.resolveInstanceId(environment, properties, "order-service");

        assertThat(instanceId).startsWith("order-service-").isNotEqualTo("order-service-0");
    }

    @Test
    void listenerInvalidatesDedupKeyWhenUpdateThrowsSoRetryCanSucceed() {
        IDynamicThreadPoolService service = mock(IDynamicThreadPoolService.class);
        IRegistry registry = mock(IRegistry.class);
        UpdateResult ok = new UpdateResult();
        ok.setSuccess(true);
        when(service.updateExecutor(any()))
                .thenThrow(new IllegalStateException("transient failure"))
                .thenReturn(ok);

        ThreadPoolConfigAdjustListener listener = new ThreadPoolConfigAdjustListener(service, registry, "app", "inst");
        ExecutorUpdateCommand command = new ExecutorUpdateCommand();
        command.setAppName("app");
        command.setInstanceId("inst");
        command.setExecutorName("pool");
        command.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        command.setCorePoolSize(2);
        command.setMaximumPoolSize(4);

        DtpConfigChangeMessage message = new DtpConfigChangeMessage();
        message.setMessageId("msg-retry-1");
        message.setAppName("app");
        message.setInstanceId("inst");
        message.setExecutorName("pool");
        message.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        message.setPayload(command);

        listener.onMessage("topic", message);
        listener.onMessage("topic", message);

        verify(service, times(2)).updateExecutor(any());
        verify(registry, times(1)).recordAuditEvent(any());
    }

    @Test
    void meterBinderCachesSnapshotAcrossGaugesInSameScrape() {
        AtomicInteger snapshotCalls = new AtomicInteger();
        ExecutorSnapshot snapshot = new ExecutorSnapshot();
        snapshot.setAppName("app");
        snapshot.setInstanceId("inst");
        snapshot.setExecutorName("pool");
        snapshot.setExecutorKind(ExecutorKind.PLATFORM_THREAD_POOL);
        snapshot.setCorePoolSize(4);
        snapshot.setMaximumPoolSize(8);
        snapshot.setActiveCount(1);
        snapshot.setPoolSize(4);
        snapshot.setCompletedTaskCount(10L);
        snapshot.setQueueSize(2);
        snapshot.setRemainingCapacity(98);

        ManagedExecutor executor = mock(ManagedExecutor.class);
        when(executor.executorName()).thenReturn("pool");
        when(executor.snapshot()).thenAnswer(inv -> {
            snapshotCalls.incrementAndGet();
            return snapshot;
        });

        ManagedExecutorRegistry registry = new ManagedExecutorRegistry(List.of(executor));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DtpMeterBinder binder = new DtpMeterBinder(registry);
        binder.bindTo(meterRegistry);
        snapshotCalls.set(0);

        meterRegistry.getMeters().forEach(meter -> meter.measure().forEach(m -> m.getValue()));

        assertThat(snapshotCalls.get()).isEqualTo(1);
    }

    @Test
    void platformSnapshotIncludesResizeFormMetadata() {
        ThreadPoolExecutor raw = new ThreadPoolExecutor(
                2, 4, 45L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(50), new ThreadPoolExecutor.CallerRunsPolicy());
        raw.allowCoreThreadTimeOut(true);
        try {
            ThreadPoolExecutorManagedExecutor managed = new ThreadPoolExecutorManagedExecutor("app", "inst", "pool", raw);
            ExecutorSnapshot snapshot = managed.snapshot();

            assertThat(snapshot.getKeepAliveSeconds()).isEqualTo(45L);
            assertThat(snapshot.getAllowCoreThreadTimeOut()).isTrue();
            assertThat(snapshot.getQueueCapacity()).isEqualTo(50);
            assertThat(snapshot.getQueueResizable()).isFalse();
            assertThat(snapshot.getRejectedHandlerType()).isEqualTo("CallerRunsPolicy");
            assertThat(snapshot.getLargestPoolSize()).isNotNull();
        } finally {
            raw.shutdownNow();
        }
    }
}
