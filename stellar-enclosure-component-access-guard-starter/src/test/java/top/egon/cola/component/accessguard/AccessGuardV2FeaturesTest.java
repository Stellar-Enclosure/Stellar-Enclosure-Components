package top.egon.cola.component.accessguard;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import top.egon.cola.component.accessguard.api.AccessGuard;
import top.egon.cola.component.accessguard.api.AccessListManager;
import top.egon.cola.component.accessguard.api.GuardKey;
import top.egon.cola.component.accessguard.api.RiskField;
import top.egon.cola.component.accessguard.api.RiskMaskStrategy;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardAopAutoConfiguration;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardCoreAutoConfiguration;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardLocalStoreAutoConfiguration;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardObservabilityAutoConfiguration;
import top.egon.cola.component.accessguard.common.exception.AccessGuardRejectedException;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.plan.AccessGuardRuntimeRefresher;
import top.egon.cola.component.accessguard.risk.RiskAccessEventV1;
import top.egon.cola.component.accessguard.risk.RiskEventSink;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end verification of slimmed V2 Access Guard features:
 * Tianshu dynamic switches, OBSERVE_ONLY shadow mode, emergency-block-all + VIP bypass,
 * static + dynamic deny/allow lists, and @RiskField PII-safe RiskAccessEventV1 emission.
 */
class AccessGuardV2FeaturesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AccessGuardObservabilityAutoConfiguration.class,
                    AccessGuardLocalStoreAutoConfiguration.class,
                    AccessGuardCoreAutoConfiguration.class,
                    AccessGuardAopAutoConfiguration.class))
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues(
                    "egon.cola.component.access-guard.enabled=true",
                    "egon.cola.component.access-guard.key.hmac-secret=v2-risk-secret",
                    "egon.cola.component.access-guard.risk-audit.biz-code=payment",
                    "egon.cola.component.access-guard.risk-audit.app-name=payment-server",
                    "egon.cola.component.access-guard.risk-audit.env=prod",
                    "egon.cola.component.access-guard.risk-audit.hmac-secret-id=v1",
                    "egon.cola.component.access-guard.global-static-deny.keys[0]=u_global_bad",
                    "egon.cola.component.access-guard.rules.withdraw.mode=ENFORCE",
                    "egon.cola.component.access-guard.rules.withdraw.deny-list.enabled=true",
                    "egon.cola.component.access-guard.rules.withdraw.allow-list.enabled=true",
                    "egon.cola.component.access-guard.rules.withdraw.allow-list.mode=VIP_BYPASS",
                    "egon.cola.component.access-guard.rules.withdraw.allow-list.static-keys[0]=u_ops_vip");

    @Test
    void enforcesStaticAndDynamicDenyListsWithVipBypassAndRiskAudit() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            WithdrawService service = context.getBean(WithdrawService.class);
            AccessListManager listManager = context.getBean(AccessListManager.class);
            CapturingSink sink = context.getBean(CapturingSink.class);

            // Normal user allowed and RiskAccessEventV1 emitted with masked/hashed PII
            String result = service.withdraw("u_normal", "13812345678", new WithdrawPayload(50000L), "6222021234567890");
            assertThat(result).isEqualTo("ok:u_normal");
            assertThat(sink.events).hasSize(1);
            RiskAccessEventV1 okEvent = sink.events.get(0);
            assertThat(okEvent.scene()).isEqualTo("withdraw");
            assertThat(okEvent.service().bizCode()).isEqualTo("payment");
            assertThat(okEvent.guardDecision().allowed()).isTrue();
            assertThat(okEvent.guardDecision().wouldReject()).isFalse();
            assertThat(okEvent.businessOutcome().executed()).isTrue();
            assertThat(okEvent.businessOutcome().success()).isTrue();
            assertThat(okEvent.riskFeatures().get("mobile_hmac").toString()).startsWith("hmac_v1_");
            assertThat(okEvent.riskFeatures().get("mobile_hmac").toString()).doesNotContain("13812345678");
            assertThat(okEvent.riskFeatures().get("amount_fen")).isEqualTo(50000L);
            assertThat(okEvent.riskFeatures().get("card_masked")).isEqualTo("6222********7890");

            // Global static deny blocks immediately
            assertThatThrownBy(() -> service.withdraw("u_global_bad", "13900001111", new WithdrawPayload(100L), "6222000011112222"))
                    .isInstanceOf(AccessGuardRejectedException.class)
                    .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                            .isEqualTo(GuardDecision.DENY_LIST_HIT));

            // Dynamic deny via AccessListManager blocks normal user
            listManager.addDeny("withdraw", "v1", Map.of("userId", "u_normal"), Duration.ofMinutes(5));
            assertThatThrownBy(() -> service.withdraw("u_normal", "13812345678", new WithdrawPayload(100L), "6222021234567890"))
                    .isInstanceOf(AccessGuardRejectedException.class)
                    .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                            .isEqualTo(GuardDecision.DENY_LIST_HIT));

            // VIP whitelist bypasses even if dynamically denied
            listManager.addDeny("withdraw", "v1", Map.of("userId", "u_ops_vip"), Duration.ofMinutes(5));
            assertThat(service.withdraw("u_ops_vip", "13800009999", new WithdrawPayload(10L), "6222999988887777"))
                    .isEqualTo("ok:u_ops_vip");
        });
    }

    @Test
    void supportsTianshuDynamicSwitchesForEmergencyBlockObserveOnlyAndGlobalBypass() {
        runner.run(context -> {
            WithdrawService service = context.getBean(WithdrawService.class);
            AccessGuardRuntimeRefresher refresher = context.getBean(AccessGuardRuntimeRefresher.class);
            CapturingSink sink = context.getBean(CapturingSink.class);
            ConfigurableEnvironment env = (ConfigurableEnvironment) context.getEnvironment();

            // 1. Flip emergency-block-all=true dynamically via Environment (simulating Tianshu YAML push)
            env.getPropertySources().addFirst(new MapPropertySource("tianshu-override-1", Map.of(
                    "egon.cola.component.access-guard.rules.withdraw.emergency-block-all", "true")));
            refresher.refreshFromEnvironment();

            assertThatThrownBy(() -> service.withdraw("u_normal", "13812345678", new WithdrawPayload(100L), "6222021234567890"))
                    .isInstanceOf(AccessGuardRejectedException.class)
                    .satisfies(ex -> assertThat(((AccessGuardRejectedException) ex).outcome().decision())
                            .isEqualTo(GuardDecision.EMERGENCY_BLOCKED));
            // VIP smoke-test account still bypasses emergency block
            assertThat(service.withdraw("u_ops_vip", "13812345678", new WithdrawPayload(100L), "6222021234567890"))
                    .isEqualTo("ok:u_ops_vip");

            // 2. Switch scene to OBSERVE_ONLY: shadow-records wouldReject=true without blocking!
            sink.events.clear();
            env.getPropertySources().addFirst(new MapPropertySource("tianshu-override-2", Map.of(
                    "egon.cola.component.access-guard.rules.withdraw.mode", "OBSERVE_ONLY")));
            refresher.refreshFromEnvironment();

            assertThat(service.withdraw("u_normal", "13812345678", new WithdrawPayload(100L), "6222021234567890"))
                    .isEqualTo("ok:u_normal");
            assertThat(sink.events).hasSize(1);
            assertThat(sink.events.get(0).guardDecision().mode()).isEqualTo("OBSERVE_ONLY");
            assertThat(sink.events.get(0).guardDecision().allowed()).isTrue();
            assertThat(sink.events.get(0).guardDecision().wouldReject()).isTrue();
            assertThat(sink.events.get(0).guardDecision().decision()).isEqualTo("EMERGENCY_BLOCKED");

            // 3. Flip global enabled=false: bypasses everything with zero risk events
            sink.events.clear();
            env.getPropertySources().addFirst(new MapPropertySource("tianshu-override-3", Map.of(
                    "egon.cola.component.access-guard.enabled", "false",
                    "egon.cola.component.access-guard.rules.withdraw.mode", "ENFORCE")));
            refresher.refreshFromEnvironment();

            assertThat(service.withdraw("u_global_bad", "13812345678", new WithdrawPayload(100L), "6222021234567890"))
                    .isEqualTo("ok:u_global_bad");
            assertThat(sink.events).isEmpty();
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        CapturingSink capturingSink() {
            return new CapturingSink();
        }

        @Bean
        WithdrawService withdrawService() {
            return new WithdrawService();
        }
    }

    static class CapturingSink implements RiskEventSink {
        final List<RiskAccessEventV1> events = new CopyOnWriteArrayList<>();

        @Override
        public void emit(RiskAccessEventV1 event) {
            events.add(event);
        }
    }

    public record WithdrawPayload(long amountFen) {
    }

    static class WithdrawService {

        @AccessGuard("withdraw")
        public String withdraw(
                @GuardKey("userId") String userId,
                @RiskField(name = "mobile_hmac", mask = RiskMaskStrategy.HMAC_SHA256) String mobile,
                @RiskField(name = "amount_fen", path = "amountFen") WithdrawPayload payload,
                @RiskField(name = "card_masked", mask = RiskMaskStrategy.MASK_CARD) String cardNo
        ) {
            return "ok:" + userId;
        }
    }
}
