package top.egon.cola.component.accessguard.core.plan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.core.env.Environment;
import top.egon.cola.component.accessguard.autoconfigure.AccessGuardProperties;

import java.util.Objects;

/**
 * Rebinds {@link AccessGuardProperties} from Spring {@link Environment} into
 * {@link PropertiesGuardPlanSource} whenever Tianshu publishes a dynamic YAML configuration update.
 *
 * <p>Deliberately avoids any compile-time dependency on {@code stellar-enclosure-tianshu-starter}
 * so the L3 Components layer remains acyclic with L4 platform services.</p>
 */
public final class AccessGuardRuntimeRefresher implements ApplicationListener<PayloadApplicationEvent<?>> {

    private static final Logger LOG = LoggerFactory.getLogger(AccessGuardRuntimeRefresher.class);
    private static final String TIANSHU_CHANGED_EVENT =
            "top.egon.cola.component.tianshu.model.config.DdcConfigurationChangedEvent";

    private final Environment environment;
    private final PropertiesGuardPlanSource planSource;

    public AccessGuardRuntimeRefresher(Environment environment, PropertiesGuardPlanSource planSource) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.planSource = Objects.requireNonNull(planSource, "planSource");
    }

    @Override
    public void onApplicationEvent(PayloadApplicationEvent<?> event) {
        Object payload = event.getPayload();
        if (payload != null && TIANSHU_CHANGED_EVENT.equals(payload.getClass().getName())) {
            refreshFromEnvironment();
        }
    }

    public long refreshFromEnvironment() {
        BindResult<AccessGuardProperties> bound = Binder.get(environment)
                .bind(AccessGuardProperties.PREFIX, AccessGuardProperties.class);
        AccessGuardProperties updated = bound.orElseGet(AccessGuardProperties::new);
        long version = planSource.refresh(updated);
        LOG.info("Access Guard runtime configuration refreshed from Environment version={} enabled={} rules={}",
                version, updated.isEnabled(), updated.getRules().size());
        return version;
    }
}
