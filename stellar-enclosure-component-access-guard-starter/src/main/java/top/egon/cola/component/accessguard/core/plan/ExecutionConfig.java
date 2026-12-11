package top.egon.cola.component.accessguard.core.plan;

import java.util.Objects;

/**
 * Runtime execution control for a guarded scene, dynamically switchable via Tianshu.
 *
 * @param mode              enforcement mode ({@code DISABLED}, {@code OBSERVE_ONLY}, or {@code ENFORCE})
 * @param emergencyBlockAll when {@code true}, rejects all non-bypassed callers with {@code EMERGENCY_BLOCKED}
 */
public record ExecutionConfig(
        GuardMode mode,
        boolean emergencyBlockAll
) {

    public ExecutionConfig {
        mode = Objects.requireNonNull(mode, "mode");
    }

    public static ExecutionConfig defaults() {
        return new ExecutionConfig(GuardMode.ENFORCE, false);
    }
}
