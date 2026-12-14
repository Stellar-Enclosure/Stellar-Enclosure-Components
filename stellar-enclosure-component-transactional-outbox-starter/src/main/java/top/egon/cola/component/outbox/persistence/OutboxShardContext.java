package top.egon.cola.component.outbox.persistence;

import java.util.function.Supplier;

/** Supplies the exact shard key to each synchronous mapper invocation. */
public final class OutboxShardContext {

    private static final ThreadLocal<Integer> SLOT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> FIXED_ZERO_TENANT = new ThreadLocal<>();

    private OutboxShardContext() {
    }

    public static int currentSlot() {
        Integer slot = SLOT.get();
        return slot == null ? 0 : slot;
    }

    public static boolean isFixedZeroTenant() {
        Boolean fixed = FIXED_ZERO_TENANT.get();
        return fixed == null || fixed;
    }

    public static boolean isActive() {
        return SLOT.get() != null;
    }

    public static <T> T withSlot(int slot, Supplier<T> action) {
        return withSlot(slot, true, action);
    }

    public static <T> T withSlot(int slot, boolean fixedZeroTenant, Supplier<T> action) {
        if (slot < 0 || action == null) {
            throw new IllegalArgumentException("OUTBOX_SHARD_SLOT_INVALID");
        }
        Integer previous = SLOT.get();
        Boolean previousFixed = FIXED_ZERO_TENANT.get();
        SLOT.set(slot);
        FIXED_ZERO_TENANT.set(fixedZeroTenant);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                SLOT.remove();
            } else {
                SLOT.set(previous);
            }
            if (previousFixed == null) {
                FIXED_ZERO_TENANT.remove();
            } else {
                FIXED_ZERO_TENANT.set(previousFixed);
            }
        }
    }
}
