package top.egon.cola.component.rpc.provider.server;

import com.google.protobuf.Message;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import top.egon.cola.component.rpc.config.EgonRpcProperties;
import top.egon.cola.component.rpc.context.invocation.RpcFailureStage;
import top.egon.cola.component.rpc.context.invocation.RpcInvocationMetadata;
import top.egon.cola.component.rpc.context.invocation.RpcMetadataKeys;
import top.egon.cola.component.rpc.provider.binding.RpcProviderMethodBinding;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resource-side single-node RPC provider admission: authenticated identity, local physical rate,
 * and process concurrency capacity.
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class RpcProviderAdmissionComponent {

    @NonNull
    private final RpcAdmissionIdentityResolver identityResolver;

    @NonNull
    private final LocalRpcRateLimiter localRateLimiter;

    @NonNull
    private final Map<String, MethodPolicyVO> methods;

    @NonNull
    private final Semaphore concurrency;

    private volatile boolean methodsValidated;

    /** Compiles mutable deployment properties once; this constructor is called by the owning Bean factory. */
    public RpcProviderAdmissionComponent(RpcAdmissionIdentityResolver identityResolver,
                                         EgonRpcProperties.RpcProviderAdmissionConfig configuration) {
        this(identityResolver, new LocalRpcRateLimiter(), compileMethods(configuration),
                new Semaphore(configuration.getMaxConcurrent()));
    }

    public synchronized void validateMethods(Collection<RpcProviderMethodBinding> bindings) {
        methodsValidated = false;
        Objects.requireNonNull(bindings, "bindings");
        Map<String, RpcProviderMethodBinding> actual = new LinkedHashMap<>();
        for (RpcProviderMethodBinding binding : bindings) {
            Objects.requireNonNull(binding, "binding");
            String fullMethodName = binding.method().fullMethodName();
            if (actual.putIfAbsent(fullMethodName, binding) != null) {
                throw new IllegalArgumentException("RPC admission requires an unambiguous native method");
            }
        }
        methods.forEach((name, policy) -> {
            if (!actual.containsKey(name)) {
                throw new IllegalArgumentException("RPC admission refers to an unknown native method: " + name);
            }
        });
        methodsValidated = true;
    }

    public Permit acquire(String fullMethodName, Message request) {
        if (!methodsValidated) {
            throw rejected(Status.UNAVAILABLE, "admission-config", "RPC admission is not ready");
        }
        MethodPolicyVO policy = methods.get(fullMethodName);
        if (policy == null) {
            throw rejected(Status.PERMISSION_DENIED, "admission-policy", "RPC method admission is not approved");
        }
        if (request == null) {
            throw rejected(Status.INVALID_ARGUMENT, "request", "RPC request is required");
        }
        RpcAdmissionIdentityVO identity = resolveIdentity(fullMethodName, request);
        acquirePhysical(identity, fullMethodName, policy);
        if (!concurrency.tryAcquire()) {
            throw rejected(Status.RESOURCE_EXHAUSTED, "concurrency", "RPC provider concurrency is exhausted");
        }
        return new Permit(concurrency);
    }

    private RpcAdmissionIdentityVO resolveIdentity(String fullMethodName, Message request) {
        RpcAdmissionIdentityVO identity;
        try {
            identity = identityResolver.resolve(fullMethodName, request);
        } catch (StatusRuntimeException authenticationFailure) {
            Status status = switch (authenticationFailure.getStatus().getCode()) {
                case UNAUTHENTICATED -> Status.UNAUTHENTICATED;
                case PERMISSION_DENIED -> Status.PERMISSION_DENIED;
                default -> Status.UNAVAILABLE;
            };
            throw rejected(status, "authentication", status == Status.UNAVAILABLE
                    ? "RPC authentication is unavailable" : "RPC authentication or authorization failed");
        } catch (RuntimeException authenticationFailure) {
            log.warn("RPC admission identity unavailable failureType={}",
                    authenticationFailure.getClass().getSimpleName());
            throw rejected(Status.UNAVAILABLE, "authentication", "RPC authentication is unavailable");
        }
        if (identity == null) {
            throw rejected(Status.UNAUTHENTICATED, "authentication", "RPC authenticated identity is required");
        }
        return identity;
    }

    private void acquirePhysical(RpcAdmissionIdentityVO identity, String fullMethodName, MethodPolicyVO policy) {
        StringBuilder scope = new StringBuilder().append(identity.tenantId()).append(':');
        for (String value : List.of(identity.clientId(), identity.resource(), fullMethodName)) {
            scope.append(value.length()).append(':').append(value);
        }
        String keyHash = RpcInvocationMetadata.requestDigest(scope.toString().getBytes(StandardCharsets.UTF_8));
        if (!localRateLimiter.tryAcquire(keyHash, policy.physicalCapacity(), policy.physicalWindow())) {
            throw rejected(Status.RESOURCE_EXHAUSTED, "rate-limit", "RPC provider rate is exhausted");
        }
    }

    private StatusRuntimeException rejected(Status status, String errorType, String description) {
        Metadata trailers = new Metadata();
        RpcFailureStage.PROVIDER.put(trailers);
        trailers.put(RpcMetadataKeys.ERROR_TYPE, errorType);
        return status.withDescription(description).asRuntimeException(trailers);
    }

    private static Map<String, MethodPolicyVO> compileMethods(
            EgonRpcProperties.RpcProviderAdmissionConfig configuration) {
        Objects.requireNonNull(configuration, "configuration");
        if (!configuration.isConfigurationValid()) {
            throw new IllegalArgumentException("RPC admission configuration is invalid");
        }
        Map<String, MethodPolicyVO> compiled = new LinkedHashMap<>();
        configuration.getMethods().forEach((name, policy) -> compiled.put(name, new MethodPolicyVO(
                policy.getPhysicalCapacity(), policy.getPhysicalWindow())));
        return Map.copyOf(compiled);
    }

    private record MethodPolicyVO(long physicalCapacity, Duration physicalWindow) { }

    /** Ownership transfers to the actual invocation, including its asynchronous completion path. */
    public static final class Permit implements AutoCloseable {

        private final Semaphore concurrency;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(Semaphore concurrency) {
            this.concurrency = concurrency;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                concurrency.release();
            }
        }
    }
}
