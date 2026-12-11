package top.egon.cola.component.rpc.provider.server;

import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.rpc.context.invocation.RpcFailureStage;
import top.egon.cola.component.rpc.context.invocation.RpcMetadataKeys;

import java.util.Optional;

/** Maps Access Guard admission rejections and store failures to explicit gRPC statuses. */
public final class RpcAccessGuardExceptionMapper
        implements RpcProviderExceptionMapper {

    @Override
    public Optional<StatusRuntimeException> map(Throwable throwable) {
        if (throwable instanceof StoreOperationException) {
            return Optional.of(failure(Status.UNAVAILABLE, "access-guard-store",
                    "RPC provider access guard store is unavailable"));
        }
        if (!(throwable instanceof AccessGuardRejectedException rejected)) {
            return Optional.empty();
        }
        GuardDecision decision = rejected.outcome().decision();
        if (decision == GuardDecision.EMERGENCY_BLOCKED) {
            return Optional.of(failure(Status.UNAVAILABLE, "emergency-block",
                    "RPC provider temporarily blocked"));
        }
        if (decision == GuardDecision.DENY_LIST_HIT || decision == GuardDecision.ALLOW_LIST_MISS) {
            return Optional.of(failure(Status.PERMISSION_DENIED, "access-guard",
                    "RPC provider access denied"));
        }
        return Optional.empty();
    }

    private StatusRuntimeException failure(Status status, String errorType, String description) {
        Metadata trailers = new Metadata();
        RpcFailureStage.PROVIDER.put(trailers);
        trailers.put(RpcMetadataKeys.ERROR_TYPE, errorType);
        return status.withDescription(description).asRuntimeException(trailers);
    }
}
