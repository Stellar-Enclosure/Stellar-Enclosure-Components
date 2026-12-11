package top.egon.cola.component.rpc.provider.server;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.egon.cola.component.accessguard.api.AccessGuard;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardAopAutoConfiguration;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardCoreAutoConfiguration;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardLocalStoreAutoConfiguration;
import top.egon.cola.component.common.core.validation.ValidationUtils;
import top.egon.cola.component.rpc.annotation.EgonRpcMethod;
import top.egon.cola.component.rpc.annotation.EgonRpcProvider;
import top.egon.cola.component.rpc.annotation.EgonRpcService;
import top.egon.cola.component.rpc.config.EgonRpcProperties;
import top.egon.cola.component.rpc.config.RpcAccessGuardAutoConfiguration;
import top.egon.cola.component.rpc.context.invocation.RpcFailureStage;
import top.egon.cola.component.rpc.context.invocation.RpcMetadataKeys;
import top.egon.cola.component.rpc.contract.validation.RpcContractValidator;
import top.egon.cola.component.rpc.provider.binding.RpcProviderBeanScanner;
import top.egon.cola.component.rpc.provider.binding.RpcProviderMethodRegistry;
import top.egon.cola.component.rpc.provider.lifecycle.RpcProviderAvailabilityRegistry;
import top.egon.cola.component.rpc.support.TestGrpcDescriptorFixtures.UnaryFixtureGrpc;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RpcProviderAccessGuardComponentTest {

    private static final ValidationUtils VALIDATION_UTILS =
            new ValidationUtils(Validation.buildDefaultValidatorFactory().getValidator());

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            AccessGuardCoreAutoConfiguration.class,
                            AccessGuardLocalStoreAutoConfiguration.class,
                            AccessGuardAopAutoConfiguration.class,
                            RpcAccessGuardAutoConfiguration.class))
                    .withUserConfiguration(ProviderConfiguration.class)
                    .withPropertyValues(
                            "egon.cola.component.rpc.provider.enabled=true",
                            "egon.cola.component.access-guard.enabled=true",
                            "egon.cola.component.access-guard.key.hmac-secret=test-secret",
                            "egon.cola.component.access-guard.key.contributors[0]=GLOBAL",
                            "egon.cola.component.access-guard.rules.rpc-create.deny-list.enabled=true",
                            "egon.cola.component.access-guard.rules.rpc-create.deny-list.static-keys[0]=access-guard-global-v2");

    @Test
    void denyListGuardRejectsBeforeBusinessAndMapsPermissionDenied() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            GuardedProvider provider = context.getBean(GuardedProvider.class);
            RpcProviderMethodRegistry registry = new RpcProviderBeanScanner(
                    context, new RpcContractValidator(VALIDATION_UTILS)).scan();
            RpcProviderAvailabilityRegistry availability = new RpcProviderAvailabilityRegistry();
            registry.providers().forEach(binding -> availability.available(binding.serviceIdentity()));
            RpcServerServiceDefinitionFactory definitions = new RpcServerServiceDefinitionFactory(
                    availability, List.of(context.getBean(RpcAccessGuardExceptionMapper.class)));
            Server server = null;
            ManagedChannel channel = null;
            try {
                NettyServerBuilder builder = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0));
                definitions.create(registry).forEach(builder::addService);
                server = builder.build().start();
                channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();

                var method = new RpcContractValidator(VALIDATION_UTILS)
                        .validate(EchoContract.class)
                        .methods()
                        .getFirst()
                        .grpcMethod();

                ManagedChannel activeChannel = channel;
                assertThatThrownBy(() -> {
                    @SuppressWarnings("unchecked")
                    io.grpc.MethodDescriptor<com.google.protobuf.Message, com.google.protobuf.Message> desc =
                            (io.grpc.MethodDescriptor<com.google.protobuf.Message, com.google.protobuf.Message>)
                                    (io.grpc.MethodDescriptor<?, ?>) method;
                    ClientCalls.blockingUnaryCall(activeChannel, desc, CallOptions.DEFAULT, StringValue.of("req"));
                })
                        .isInstanceOf(StatusRuntimeException.class)
                        .satisfies(ex -> {
                            StatusRuntimeException statusEx = (StatusRuntimeException) ex;
                            assertThat(statusEx.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
                            assertThat(RpcFailureStage.from(statusEx.getTrailers())).contains(RpcFailureStage.PROVIDER);
                            assertThat(statusEx.getTrailers().get(RpcMetadataKeys.ERROR_TYPE)).isEqualTo("access-guard");
                        });
                assertThat(provider.calls()).isZero();
            } finally {
                if (channel != null) {
                    channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
                }
                if (server != null) {
                    server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
                }
            }
        });
    }

    @Test
    void standaloneRpcAdmissionEnforcesLocalRateAndConcurrencyWithoutRedis() {
        String fullMethodName = new RpcContractValidator(VALIDATION_UTILS)
                .validate(EchoContract.class)
                .methods()
                .getFirst()
                .fullMethodName();
        var policy = new EgonRpcProperties.RpcProviderMethodAdmissionConfig()
                .setPhysicalCapacity(2)
                .setPhysicalWindow(Duration.ofSeconds(10));
        var config = new EgonRpcProperties.RpcProviderAdmissionConfig()
                .setEnabled(true)
                .setMaxConcurrent(1)
                .setMethods(Map.of(fullMethodName, policy));
        RpcProviderAdmissionComponent admission = new RpcProviderAdmissionComponent(
                (method, req) -> new RpcAdmissionIdentityVO(1L, "svc-a", "res-a"),
                config);
        contextRunner.run(context -> {
            RpcProviderMethodRegistry registry = new RpcProviderBeanScanner(
                    context, new RpcContractValidator(VALIDATION_UTILS)).scan();
            admission.validateMethods(registry.methods(registry.providers().getFirst().serviceIdentity()));

            // Acquire first permit (consumes 1/2 rate tokens and 1/1 concurrency)
            try (RpcProviderAdmissionComponent.Permit first =
                         admission.acquire(fullMethodName, StringValue.of("a"))) {
                // Concurrent second call hits concurrency semaphore
                assertThatThrownBy(() -> admission.acquire(fullMethodName, StringValue.of("b")))
                        .isInstanceOf(StatusRuntimeException.class)
                        .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                                .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
            }
            // Third call after release exceeds physical capacity (2 tokens already used in 10s window)
            assertThatThrownBy(() -> admission.acquire(fullMethodName, StringValue.of("c")))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> {
                        StatusRuntimeException statusEx = (StatusRuntimeException) ex;
                        assertThat(statusEx.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
                        assertThat(statusEx.getTrailers().get(RpcMetadataKeys.ERROR_TYPE)).isEqualTo("rate-limit");
                    });
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class ProviderConfiguration {

        @Bean
        GuardedProvider guardedProvider() {
            return new GuardedProvider();
        }
    }

    @EgonRpcService(
            grpcClass = UnaryFixtureGrpc.class,
            group = "test",
            version = "1.0.0")
    interface EchoContract {

        @EgonRpcMethod(name = "Echo")
        StringValue echo(StringValue request);
    }

    @EgonRpcProvider
    static class GuardedProvider implements EchoContract {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        @AccessGuard("rpc-create")
        public StringValue echo(StringValue request) {
            calls.incrementAndGet();
            return StringValue.of("provider:" + request.getValue());
        }

        int calls() {
            return calls.get();
        }
    }
}
