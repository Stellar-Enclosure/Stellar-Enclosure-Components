package top.egon.cola.component.accessguard.core.plan;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultGuardPlanResolverTest {

    @Test
    void resolvesAndHotRefreshesPlansFromPropertiesSource() {
        AccessGuardProperties initial = new AccessGuardProperties();
        initial.getKey().setHmacSecret("secret");
        AccessGuardProperties.Rule rule = new AccessGuardProperties.Rule();
        rule.setMode(GuardMode.ENFORCE);
        initial.getRules().put("withdraw", rule);

        PropertiesGuardPlanSource source = new PropertiesGuardPlanSource(initial);
        AtomicInteger reloadCount = new AtomicInteger();
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory();
             DefaultGuardPlanResolver resolver = new DefaultGuardPlanResolver(
                     List.of(source),
                     new GuardPlanValidator(new ValidationUtils(factory.getValidator())),
                     event -> reloadCount.incrementAndGet())) {

            assertThat(resolver.resolve("withdraw").plan().execution().mode()).isEqualTo(GuardMode.ENFORCE);

            AccessGuardProperties updated = new AccessGuardProperties();
            updated.getKey().setHmacSecret("secret");
            AccessGuardProperties.Rule updatedRule = new AccessGuardProperties.Rule();
            updatedRule.setMode(GuardMode.OBSERVE_ONLY);
            updatedRule.setEmergencyBlockAll(true);
            updated.getRules().put("withdraw", updatedRule);

            source.refresh(updated);

            GuardPlanSnapshot refreshed = resolver.resolve("withdraw");
            assertThat(refreshed.plan().execution().mode()).isEqualTo(GuardMode.OBSERVE_ONLY);
            assertThat(refreshed.plan().execution().emergencyBlockAll()).isTrue();
            assertThat(reloadCount.get()).isGreaterThanOrEqualTo(1);
        }
    }
}
