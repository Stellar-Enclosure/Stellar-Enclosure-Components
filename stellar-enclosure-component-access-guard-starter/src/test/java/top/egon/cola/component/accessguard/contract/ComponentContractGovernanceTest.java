package top.egon.cola.component.accessguard.contract;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.accessguard.api.RiskMaskStrategy;
import top.egon.cola.component.accessguard.core.GuardDecision;
import top.egon.cola.component.accessguard.core.GuardEntryType;
import top.egon.cola.component.accessguard.core.GuardOutcome;
import top.egon.cola.component.accessguard.core.GuardResolution;
import top.egon.cola.component.accessguard.core.failure.FailurePoint;
import top.egon.cola.component.accessguard.core.failure.FailurePolicy;
import top.egon.cola.component.accessguard.core.plan.AdmissionConfig;
import top.egon.cola.component.accessguard.core.plan.ExecutionConfig;
import top.egon.cola.component.accessguard.core.plan.FailurePolicies;
import top.egon.cola.component.accessguard.core.plan.GuardMode;
import top.egon.cola.component.accessguard.core.plan.GuardPlan;
import top.egon.cola.component.accessguard.core.plan.GuardPlanSnapshot;
import top.egon.cola.component.accessguard.core.plan.GuardPlanValidator;
import top.egon.cola.component.accessguard.core.plan.KeyConfig;
import top.egon.cola.component.accessguard.core.plan.ObservabilityConfig;
import top.egon.cola.component.accessguard.policy.GuardPolicyType;
import top.egon.cola.component.accessguard.policy.allow.AllowListMode;
import top.egon.cola.component.common.core.enums.EgonEnum;
import top.egon.cola.component.common.core.enums.ErrorStatus;
import top.egon.cola.component.common.core.enums.ResultCode;
import top.egon.cola.component.common.core.exception.BusinessException;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.core.validation.BaseValidator;
import top.egon.cola.component.common.core.validation.ValidationUtils;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract governance for slimmed V2 Access Guard: custom exceptions, enums, validators,
 * and cross-module RPC integration invariants.
 */
class ComponentContractGovernanceTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");
    private static final Path RPC_MAIN_SOURCES =
            Path.of("../stellar-enclosure-component-rpc/stellar-enclosure-component-rpc-starter/src/main/java");
    private static final String EXCEPTION_PACKAGE =
            "top.egon.cola.component.accessguard.common.exception";

    private static final List<String> RELOCATED_TYPES = List.of(
            "top.egon.cola.component.accessguard.api.AccessGuardRejectedException",
            "top.egon.cola.component.accessguard.execution.ExecutorRejectedException",
            "top.egon.cola.component.accessguard.execution.TimeLimitExceededException",
            "top.egon.cola.component.accessguard.key.GuardKeyResolutionException",
            "top.egon.cola.component.accessguard.store.StoreOperationException");

    private static final Path[] GOVERNED_TEXT_ROOTS = {
            MAIN_SOURCES,
            Path.of("src/test/java"),
            RPC_MAIN_SOURCES,
            Path.of("../stellar-enclosure-component-rpc/stellar-enclosure-component-rpc-starter/src/test/java"),
            Path.of("README.md"),
            Path.of("README.zh-CN.md")};

    private static final Pattern PACKAGE = Pattern.compile("^package\\s+([\\w.]+)\\s*;");
    private static final Pattern ENUM_HEADER =
            Pattern.compile("^\\s*(?:[a-z]+\\s+)*enum\\s+(\\w+)([^{]*)\\{");
    private static final Pattern ENUM_CONSTANT =
            Pattern.compile("^\\s*([A-Z][A-Z0-9_]*)\\s*(?:\\(|,|;)");
    private static final Pattern EXPLICIT_CODE = Pattern.compile("\\(\\s*\\d+\\s*,");
    private static final Pattern EXCEPTION_DECLARATION =
            Pattern.compile("\\bclass\\s+(\\w*Exception)\\s+extends\\s+(\\w+)");

    @Test
    void customExceptionsAreOwnedByCommonExceptionAndTheNormalizedRoot() throws Exception {
        Map<String, String> declared = declaredExceptions();

        assertThat(declared).containsKeys(
                "AccessGuardRejectedException",
                "GuardKeyResolutionException",
                "StoreOperationException");

        List<String> wrongPackage = new ArrayList<>();
        declared.forEach((name, packageName) -> {
            if (!EXCEPTION_PACKAGE.equals(packageName)) {
                wrongPackage.add(name + " -> " + packageName);
            }
        });
        assertThat(wrongPackage).as("REQ-002 异常只在所属 common.exception").isEmpty();

        for (String name : declared.keySet()) {
            Class<?> type = commonException(name);
            assertThat(CommonException.class.isAssignableFrom(type))
                    .as("REQ-003 %s 必须以 CommonException 为祖先", name).isTrue();
            assertThat(type.getSuperclass().getSimpleName())
                    .as("REQ-003 %s 直接继承公共根", name)
                    .isIn("CommonException", "BusinessException");
        }
    }

    @Test
    void legacyStringCodesAreCarriedByTheCommonStatusGetter() throws Exception {
        Class<?> rejectedType = commonException("AccessGuardRejectedException");
        GuardOutcome outcome = GuardOutcome.rejected(
                "payment.withdraw", GuardDecision.DENY_LIST_HIT, "deny-list", 1L);
        CommonException rejection =
                (CommonException) rejectedType.getConstructor(GuardOutcome.class).newInstance(outcome);

        assertThat(BusinessException.class.isAssignableFrom(rejectedType)).isTrue();
        assertThat(rejection.getStatus()).isEqualTo("ACCESS_GUARD_REJECTED");
        assertThat(rejection.getCode()).isEqualTo(ResultCode.FORBIDDEN.getCode());
        assertThat(invoke(rejectedType, rejection, "outcome")).isSameAs(outcome);
        assertThat(List.of(rejectedType.getDeclaredMethods()))
                .noneMatch(method -> method.getName().equals("getCode") || method.getName().equals("code"));

        Class<?> keyFailureType = commonException("GuardKeyResolutionException");
        CommonException keyFailure = (CommonException) keyFailureType.getConstructor(String.class)
                .newInstance("REQUIRED_PART_MISSING");
        assertThat(keyFailure.getStatus()).isEqualTo("REQUIRED_PART_MISSING");

        Class<?> storeType = commonException("StoreOperationException");
        IOException storeCause = new IOException("redis");
        CommonException storeFailure = (CommonException) storeType
                .getConstructor(String.class, Throwable.class).newInstance("LIST_STORE_FAILED", storeCause);
        assertThat(storeFailure.getStatus()).isEqualTo("LIST_STORE_FAILED");
        assertThat(storeFailure.getCause()).isSameAs(storeCause);
        assertThat(storeFailure.isRetryable()).isFalse();
    }

    @Test
    void handwrittenEnumsImplementTheCommonEnumContract() throws Exception {
        List<String> headers = enumHeaders(MAIN_SOURCES);

        assertThat(headers).hasSize(16);
        List<String> missingContract = new ArrayList<>();
        for (String header : headers) {
            if (!header.contains(EgonEnum.class.getSimpleName())
                    && !header.contains(ErrorStatus.class.getSimpleName())) {
                missingContract.add(header);
            }
        }
        assertThat(missingContract).as("REQ-004 手写 enum 必须实现 EgonEnum 或 ErrorStatus").isEmpty();
        assertThat(enumConstantsWithoutExplicitCode(MAIN_SOURCES))
                .as("code 必须是显式字面量，不能来自 ordinal()").isEmpty();

        assertThat(codes(GuardPolicyType.class)).containsExactly(0, 1);
        assertThat(codes(GuardResolution.class)).containsExactly(0, 1, 2, 3, 4);
        assertThat(codes(GuardDecision.class)).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(codes(GuardMode.class)).containsExactly(0, 1, 2);
        assertThat(codes(RiskMaskStrategy.class)).containsExactly(0, 1, 2, 3);
        assertThat(codes(FailurePoint.class)).containsExactly(0, 1, 2);
        assertThat(GuardEntryType.values()).extracting(GuardEntryType::name)
                .containsExactly("AOP", "PROGRAMMATIC");
        assertThat(GuardPolicyType.DENY_LIST.id()).isEqualTo("deny-list");
        assertThat(GuardPolicyType.ALLOW_LIST.id()).isEqualTo("allow-list");
    }

    @Test
    void validatorsExtendTheCommonContractAndKeepTheirRelationRules() throws Exception {
        assertThat(BaseValidator.class.isAssignableFrom(GuardPlanValidator.class)).isTrue();
        assertThat(BaseValidator.class.isAssignableFrom(Class.forName(
                "top.egon.cola.component.accessguard.autoconfigure.AccessGuardStartupValidator"))).isTrue();

        GuardPlanValidator validator = newGuardPlanValidator();
        assertThatCode(() -> validator.validate(snapshot("draw"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> validator.validate(new GuardPlanSnapshot(
                "other", 1L, Instant.EPOCH, "test", snapshot("draw").plan(), "fingerprint")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("snapshot ruleId must match plan id");
    }

    @Test
    void conversionsStayOnTheCommonContractWithoutFakeMappers() throws Exception {
        String sources = text(MAIN_SOURCES);
        assertThat(sources).doesNotContain("BeanUtils");
        assertThat(sources).doesNotContain("BaseConverter");
        assertThat(RPC_MAIN_SOURCES).isDirectory();
        String mapper = read(RPC_MAIN_SOURCES.resolve(
                "top/egon/cola/component/rpc/provider/server/RpcAccessGuardExceptionMapper.java"));
        assertThat(mapper).contains("implements RpcProviderExceptionMapper");
        assertThat(mapper).doesNotContain("BaseConverter");
    }

    @Test
    void consumersReflectionNamesAndDocsDropTheLegacyLocations() throws Exception {
        for (Path root : GOVERNED_TEXT_ROOTS) {
            for (Path file : sources(root)) {
                if (file.getFileName().toString().equals("ComponentContractGovernanceTest.java")) {
                    continue;
                }
                String content = read(file);
                for (String legacy : RELOCATED_TYPES) {
                    assertThat(content)
                            .as("%s 不应引用已迁出类型 %s", file, legacy)
                            .doesNotContain(legacy);
                }
            }
        }
        String rpcAssembly = read(RPC_MAIN_SOURCES.resolve(
                "top/egon/cola/component/rpc/config/RpcAccessGuardAutoConfiguration.java"));
        assertThat(rpcAssembly).contains(EXCEPTION_PACKAGE + ".AccessGuardRejectedException");
    }

    private static GuardPlanValidator newGuardPlanValidator() throws Exception {
        Constructor<?> constructor = GuardPlanValidator.class.getDeclaredConstructors()[0];
        if (constructor.getParameterCount() == 0) {
            return (GuardPlanValidator) constructor.newInstance();
        }
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            return (GuardPlanValidator) constructor.newInstance(
                    new ValidationUtils(factory.getValidator()));
        }
    }

    private static GuardPlanSnapshot snapshot(String ruleId) {
        GuardPlan plan = new GuardPlan(
                ruleId,
                true,
                new KeyConfig(List.of("GLOBAL"), List.of(), "secret", List.of(), 1024),
                new AdmissionConfig(
                        new AdmissionConfig.DenyListConfig(true, "v1"),
                        new AdmissionConfig.AllowListConfig(false, AllowListMode.GATE, "v1")),
                new ExecutionConfig(GuardMode.ENFORCE, false),
                FailurePolicies.defaults(),
                ObservabilityConfig.defaults(),
                "state-v1");
        return new GuardPlanSnapshot(ruleId, 1L, Instant.EPOCH, "test", plan, "fingerprint");
    }

    private static Class<?> commonException(String simpleName) throws ClassNotFoundException {
        return Class.forName(EXCEPTION_PACKAGE + "." + simpleName);
    }

    private static Object invoke(Class<?> type, Object target, String methodName) throws Exception {
        Method method = type.getMethod(methodName);
        return method.invoke(target);
    }

    private static <E extends Enum<E> & EgonEnum> List<Integer> codes(Class<E> enumType) {
        List<Integer> result = new ArrayList<>();
        for (E value : enumType.getEnumConstants()) {
            result.add(value.getCode());
        }
        return result;
    }

    private static Map<String, String> declaredExceptions() throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        for (Path file : sources(MAIN_SOURCES)) {
            String content = read(file);
            Matcher pkg = PACKAGE.matcher(content);
            String packageName = pkg.find() ? pkg.group(1) : "";
            Matcher matcher = EXCEPTION_DECLARATION.matcher(content);
            while (matcher.find()) {
                result.put(matcher.group(1), packageName);
            }
        }
        return result;
    }

    private static List<String> enumHeaders(Path root) throws IOException {
        List<String> headers = new ArrayList<>();
        for (Path file : sources(root)) {
            for (String line : Files.readAllLines(file)) {
                Matcher matcher = ENUM_HEADER.matcher(line);
                if (matcher.find()) {
                    headers.add(matcher.group(1) + matcher.group(2));
                }
            }
        }
        return headers;
    }

    private static List<String> enumConstantsWithoutExplicitCode(Path root) throws IOException {
        List<String> missing = new ArrayList<>();
        for (Path file : sources(root)) {
            boolean inEnum = false;
            for (String line : Files.readAllLines(file)) {
                if (ENUM_HEADER.matcher(line).find()) {
                    inEnum = true;
                    continue;
                }
                if (!inEnum) {
                    continue;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                    continue;
                }
                Matcher constant = ENUM_CONSTANT.matcher(line);
                if (constant.find()) {
                    if (!EXPLICIT_CODE.matcher(line).find()) {
                        missing.add(file.getFileName() + ":" + constant.group(1));
                    }
                    if (trimmed.endsWith(";")) {
                        inEnum = false;
                    }
                } else {
                    inEnum = false;
                }
            }
        }
        return missing;
    }

    private static String text(Path root) throws IOException {
        StringBuilder builder = new StringBuilder();
        for (Path file : sources(root)) {
            builder.append(read(file)).append('\n');
        }
        return builder.toString();
    }

    private static List<Path> sources(Path root) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        if (Files.isRegularFile(root)) {
            return List.of(root);
        }
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path);
    }
}
