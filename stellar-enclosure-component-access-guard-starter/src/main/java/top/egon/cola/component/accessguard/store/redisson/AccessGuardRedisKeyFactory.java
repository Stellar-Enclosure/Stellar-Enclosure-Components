package top.egon.cola.component.accessguard.store.redisson;

import java.util.regex.Pattern;

public final class AccessGuardRedisKeyFactory {

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");

    private final String prefix;
    private final String application;

    public AccessGuardRedisKeyFactory(String prefix, String application) {
        this.prefix = requirePrefix(prefix);
        this.application = requireSegment(application, "application");
    }

    public String allowList(String ruleId, String dataVersion) {
        return list(ruleId, "allow-list", dataVersion);
    }

    public String denyList(String ruleId, String dataVersion) {
        return list(ruleId, "deny-list", dataVersion);
    }

    public String allowListCidr(String ruleId, String dataVersion) {
        return list(ruleId, "allow-list-cidr", dataVersion);
    }

    public String denyListCidr(String ruleId, String dataVersion) {
        return list(ruleId, "deny-list-cidr", dataVersion);
    }

    public String listInvalidationTopic() {
        return prefix + ':' + application + ":list-sync";
    }

    private String list(String ruleId, String policy, String dataVersion) {
        return prefix + ':' + application + ':' + requireSegment(ruleId, "ruleId")
                + ':' + policy + ':' + requireSegment(dataVersion, "dataVersion");
    }

    private static String requirePrefix(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("prefix must not be blank");
        }
        String trimmed = value.trim();
        for (int index = 0; index < trimmed.length(); index++) {
            char current = trimmed.charAt(index);
            boolean valid = Character.isLetterOrDigit(current)
                    || current == ':' || current == '.' || current == '_' || current == '-';
            if (!valid) {
                throw new IllegalArgumentException("Invalid Redis key prefix: " + value);
            }
        }
        return trimmed;
    }

    private static String requireSegment(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        String trimmed = value.trim();
        if (!SEGMENT.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid Redis key segment for " + name + ": " + value);
        }
        return trimmed;
    }
}
