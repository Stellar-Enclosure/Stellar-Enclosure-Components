package top.egon.cola.component.rpc.provider.server;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.common.exception.StoreOperationException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardOutcome;
import top.egon.cola.component.rpc.context.invocation.RpcFailureStage;
import top.egon.cola.component.rpc.context.invocation.RpcMetadataKeys;

import static org.assertj.core.api.Assertions.assertThat;

class RpcAccessGuardExceptionMapperTest {

    private final RpcAccessGuardExceptionMapper mapper =
            new RpcAccessGuardExceptionMapper();

    @Test
    void mapsDenyAndAllowRejectionsToPermissionDenied() {
        StatusRuntimeException deny = mapper.map(new AccessGuardRejectedException(
                GuardOutcome.rejected("rpc.order.create", GuardDecision.DENY_LIST_HIT, "deny-list", 1L)))
                .orElseThrow();
        assertThat(deny.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(RpcFailureStage.from(deny.getTrailers())).contains(RpcFailureStage.PROVIDER);
        assertThat(deny.getTrailers().get(RpcMetadataKeys.ERROR_TYPE)).isEqualTo("access-guard");

        StatusRuntimeException allowMiss = mapper.map(new AccessGuardRejectedException(
                GuardOutcome.rejected("rpc.order.create", GuardDecision.ALLOW_LIST_MISS, "allow-list", 1L)))
                .orElseThrow();
        assertThat(allowMiss.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    void mapsEmergencyBlockToUnavailable() {
        StatusRuntimeException mapped = mapper.map(new AccessGuardRejectedException(
                GuardOutcome.rejected("sensitive-rule", GuardDecision.EMERGENCY_BLOCKED, "emergency-block", 1L)))
                .orElseThrow();
        assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(mapped.getTrailers().get(RpcMetadataKeys.ERROR_TYPE)).isEqualTo("emergency-block");
        assertThat(mapped.getMessage()).doesNotContain("sensitive-rule");
    }

    @Test
    void mapsStoreOperationExceptionToUnavailableWithoutLeakingDetails() {
        StatusRuntimeException mapped = mapper.map(new StoreOperationException(
                "sensitive-redis-address", new IllegalStateException("secret credential"))).orElseThrow();
        assertThat(mapped.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(mapped.getTrailers().get(RpcMetadataKeys.ERROR_TYPE)).isEqualTo("access-guard-store");
        assertThat(mapped.getMessage()).doesNotContain("sensitive-redis-address", "secret credential");
        assertThat(mapped.getCause()).isNull();
    }

    @Test
    void ignoresNonAccessGuardFailures() {
        assertThat(mapper.map(new IllegalStateException("business failure"))).isEmpty();
    }
}
