package top.egon.cola.component.accessguard.policy;

import top.egon.cola.component.accessguard.common.util.GuardHashes;

import java.util.Set;

public record GuardContext(
        String ruleId,
        long planVersion,
        String stateVersion,
        String keyHash,
        Set<GuardPolicyType> bypassedPolicies,
        String clientIp,
        String rawSubject
) {

    public GuardContext {
        if (ruleId == null || ruleId.isBlank()) {
            throw new IllegalArgumentException("ruleId must not be blank");
        }
        if (planVersion < 0) {
            throw new IllegalArgumentException("planVersion must not be negative");
        }
        if (stateVersion == null || stateVersion.isBlank()) {
            throw new IllegalArgumentException("stateVersion must not be blank");
        }
        GuardHashes.requireSha256Hex(keyHash);
        ruleId = ruleId.trim();
        stateVersion = stateVersion.trim();
        bypassedPolicies = bypassedPolicies == null ? Set.of() : Set.copyOf(bypassedPolicies);
        clientIp = (clientIp == null || clientIp.isBlank()) ? null : clientIp.trim();
        rawSubject = (rawSubject == null || rawSubject.isBlank()) ? null : rawSubject.trim();
    }

    public GuardContext(
            String ruleId,
            long planVersion,
            String stateVersion,
            String keyHash,
            Set<GuardPolicyType> bypassedPolicies
    ) {
        this(ruleId, planVersion, stateVersion, keyHash, bypassedPolicies, null, null);
    }

    public static GuardContext forPolicy(String ruleId, long planVersion, String stateVersion, String keyHash) {
        return new GuardContext(ruleId, planVersion, stateVersion, keyHash, Set.of(), null, null);
    }

    public static GuardContext forPolicy(
            String ruleId,
            long planVersion,
            String stateVersion,
            String keyHash,
            String clientIp
    ) {
        return new GuardContext(ruleId, planVersion, stateVersion, keyHash, Set.of(), clientIp, null);
    }

    public static GuardContext forPolicy(
            String ruleId,
            long planVersion,
            String stateVersion,
            String keyHash,
            String clientIp,
            String rawSubject
    ) {
        return new GuardContext(ruleId, planVersion, stateVersion, keyHash, Set.of(), clientIp, rawSubject);
    }

    public GuardContext withBypassedPolicies(Set<GuardPolicyType> policies) {
        return new GuardContext(ruleId, planVersion, stateVersion, keyHash, policies, clientIp, rawSubject);
    }

    @Override
    public String toString() {
        return "GuardContext[ruleId=" + ruleId
                + ", planVersion=" + planVersion
                + ", stateVersion=" + stateVersion
                + ", keyHash=<redacted>, bypassedPolicies=" + bypassedPolicies + "]";
    }
}
