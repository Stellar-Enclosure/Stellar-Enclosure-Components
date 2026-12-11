package top.egon.cola.component.accessguard.autoconfigure;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.common.core.enums.EgonEnum;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Validated
@ConfigurationProperties(
        prefix = AccessGuardProperties.PREFIX,
        ignoreInvalidFields = false,
        ignoreUnknownFields = false)
@Getter
@Setter
public class AccessGuardProperties {

    public static final String PREFIX = "egon.cola.component.access-guard";

    private boolean enabled = true;

    private AccessGuardEngine engine = AccessGuardEngine.AOP;

    private Storage storage = Storage.LOCAL;

    private GuardMode defaultMode = GuardMode.ENFORCE;

    private Key key = new Key();

    private Redisson redisson = new Redisson();

    private Local local = new Local();

    private RiskAudit riskAudit = new RiskAudit();

    private StaticList globalStaticDeny = new StaticList();

    private Map<String, Rule> rules = new LinkedHashMap<>();

    public enum Storage implements EgonEnum {
        LOCAL(0, "LOCAL"),
        REDISSON(1, "REDISSON");

        private final int code;
        private final String message;

        Storage(int code, String message) {
            this.code = code;
            this.message = message;
        }

        @Override
        public int getCode() {
            return code;
        }

        @Override
        public String getMessage() {
            return message;
        }
    }

    @Getter
    @Setter
    public static class Key {

        private List<String> contributors = new ArrayList<>(List.of("ARGUMENT"));

        private List<String> trustedProxies = new ArrayList<>();

        private List<String> headers = new ArrayList<>();

        private String hmacSecret = "";

        private int maxPartLength = 1024;
    }

    @Getter
    @Setter
    public static class Redisson {

        private String clientBeanName = "redissonClient";

        private String keyPrefix = "egon:access-guard";

        private String application = "";

        private boolean listMirrorEnabled = true;

        private int listMirrorMaxEntries = 500_000;

        private Duration listMirrorSyncInterval = Duration.ofSeconds(60);

        private Duration listCacheTtl = Duration.ofSeconds(15);

        private int listCacheMaxEntries = 10_000;
    }

    @Getter
    @Setter
    public static class Local {

        private int maxEntries = 100_000;
    }

    @Getter
    @Setter
    public static class RiskAudit {

        private boolean enabled = true;

        private String hmacSecretId = "default";

        private double defaultSuccessSampleRate = 1.0d;

        private String bizCode = "";

        private String appName = "";

        private String env = "";
    }

    @Getter
    @Setter
    public static class StaticList {

        private List<String> keys = new ArrayList<>();

        private List<String> cidrs = new ArrayList<>();
    }

    @Getter
    @Setter
    public static class Rule {

        private boolean enabled = true;

        private GuardMode mode;

        private boolean emergencyBlockAll = false;

        private RuleKey key = new RuleKey();

        private DenyList denyList = new DenyList();

        private AllowList allowList = new AllowList();

        private Failures failurePolicies = new Failures();

        private Observability observability = new Observability();
    }

    @Getter
    @Setter
    public static class RuleKey {

        private List<String> contributors = new ArrayList<>();
    }

    @Getter
    @Setter
    public static class DenyList {

        private boolean enabled = false;

        private String dataVersion = "v1";

        private List<String> staticKeys = new ArrayList<>();

        private List<String> staticCidrs = new ArrayList<>();
    }

    @Getter
    @Setter
    public static class AllowList {

        private boolean enabled = false;

        private AllowListMode mode = AllowListMode.GATE;

        private String dataVersion = "v1";

        private List<String> staticKeys = new ArrayList<>();

        private List<String> staticCidrs = new ArrayList<>();
    }

    @Getter
    @Setter
    public static class Failures {

        private FailurePolicy keyResolution = FailurePolicy.FAIL_CLOSED;

        private FailurePolicy denyListStore = FailurePolicy.FAIL_OPEN;

        private FailurePolicy allowListStore = FailurePolicy.FAIL_CLOSED;
    }

    @Getter
    @Setter
    public static class Observability {

        private boolean finalEvents = true;

        private boolean stageEvents = false;

        private boolean metrics = true;

        private boolean logging = true;

        private boolean endpoint = true;

        private boolean riskAudit = true;

        private Double riskSuccessSampleRate;
    }
}
