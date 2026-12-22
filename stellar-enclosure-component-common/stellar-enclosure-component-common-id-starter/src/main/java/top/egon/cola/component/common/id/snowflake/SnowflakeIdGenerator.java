package top.egon.cola.component.common.id.snowflake;

import top.egon.cola.component.common.core.enums.ResultCode;
import top.egon.cola.component.common.core.exception.CommonException;
import top.egon.cola.component.common.id.generator.IdGenerator;
import top.egon.cola.component.common.id.provider.MachineIdProvider;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Static entry point for Snowflake ID generation.
 *
 * <p>The class is an inconstructible utility: {@link #initialize(Long, Duration)} binds exactly one
 * {@link SnowflakeLongIdGenerator} state engine per process, and {@link #nextLongId()} and
 * {@link #nextId()} delegate to that same engine. Repeated initialization with an identical
 * configuration and provider identity reuses the bound engine; a different binding is rejected because it would
 * silently reseed the sequence of a live generator. There is no default machine identifier and no
 * production reset.</p>
 */
public final class SnowflakeIdGenerator {

    /** Default maximum tolerated clock rollback. */
    public static final Duration DEFAULT_MAX_CLOCK_BACKWARD = Duration.ofMillis(5);

    private static final long MIN_MACHINE_ID = 0L;

    private static final long MAX_MACHINE_ID = 1023L;

    private static final Object BIND_MONITOR = new Object();

    private static volatile Binding binding;

    private SnowflakeIdGenerator() {
    }

    /**
     * Binds the process-wide Snowflake engine, or verifies that the already bound engine uses the
     * identical configuration.
     *
     * @param machineId explicitly assigned machine identifier in the range 0 to 1023
     * @param maxClockBackward maximum clock rollback that may be waited out
     * @throws CommonException when the configuration is invalid or conflicts with the bound engine
     */
    public static void initialize(Long machineId, Duration maxClockBackward) {
        initialize(machineId, maxClockBackward, null);
    }

    /** Binds the caller-resolved slot and its immutable issuance authority without allocating again. */
    public static void initialize(Long machineId, Duration maxClockBackward, MachineIdProvider provider) {
        if (machineId == null) {
            throw configurationFailure(
                    "egon.cola.component.id.machine-id must be configured when enabled=true");
        }
        if (machineId < MIN_MACHINE_ID || machineId > MAX_MACHINE_ID) {
            throw configurationFailure(
                    "egon.cola.component.id.machine-id must be between 0 and 1023: " + machineId);
        }
        if (maxClockBackward == null) {
            throw configurationFailure(
                    "egon.cola.component.id.max-clock-backward must not be null");
        }
        if (maxClockBackward.isNegative()) {
            throw configurationFailure(
                    "egon.cola.component.id.max-clock-backward must not be negative: " + maxClockBackward);
        }

        synchronized (BIND_MONITOR) {
            Binding current = binding;
            if (current != null) {
                if (current.machineId() == machineId && current.maxClockBackward().equals(maxClockBackward)
                        && current.provider() == provider) {
                    if (provider != null) {
                        provider.assertIssuanceAvailable();
                    }
                    return;
                }
                throw configurationFailure("Snowflake ID generation is already initialized with"
                        + " machineId=" + current.machineId() + ", maxClockBackward="
                        + current.maxClockBackward() + "; a live engine cannot be rebound to machineId="
                        + machineId + ", maxClockBackward=" + maxClockBackward + " or a different issuance authority");
            }
            SnowflakeLongIdGenerator engine = new SnowflakeLongIdGenerator(machineId, maxClockBackward);
            if (provider != null) {
                provider.assertIssuanceAvailable();
            }
            binding = new Binding(machineId, maxClockBackward, engine, provider);
        }
    }

    /**
     * Returns the next positive ID from the bound engine.
     *
     * @return a positive Snowflake ID
     * @throws CommonException when the engine has not been initialized
     */
    public static long nextLongId() {
        Binding current = boundBinding();
        if (current.provider() == null) {
            return current.engine().nextLongId();
        }
        return current.provider().issueForMachine(
                machineId -> current.engineFor(machineId).nextLongId(),
                SnowflakeIdGenerator::timestampMillis);
    }

    /**
     * Returns the decimal representation of the next positive ID from the bound engine.
     *
     * @return a positive Snowflake ID as a decimal string
     * @throws CommonException when the engine has not been initialized
     */
    public static String nextId() {
        return Long.toString(nextLongId());
    }

    private static long timestampMillis(long id) {
        if (id <= 0) {
            throw configurationFailure("Snowflake timestamp decoding requires a positive generated ID");
        }
        return SnowflakeIdLayout.EPOCH_MILLIS + SnowflakeIdLayout.elapsedMillis(id);
    }

    private static Binding boundBinding() {
        Binding current = binding;
        if (current == null) {
            throw configurationFailure("Snowflake ID generation is not initialized; configure"
                    + " egon.cola.component.id.machine-id or call SnowflakeIdGenerator.initialize"
                    + " before generating an " + IdGenerator.class.getSimpleName());
        }
        return current;
    }

    private static CommonException configurationFailure(String message) {
        return new CommonException(ResultCode.SYSTEM_ERROR.getCode(), ResultCode.SYSTEM_ERROR.getStatus(),
                message);
    }

    private static final class Binding {
        private final long machineId;
        private final Duration maxClockBackward;
        private final MachineIdProvider provider;
        private final ConcurrentHashMap<Long, SnowflakeLongIdGenerator> engines = new ConcurrentHashMap<>(4);
        private volatile long activeMachineId;
        private volatile SnowflakeLongIdGenerator activeEngine;

        private Binding(long machineId, Duration maxClockBackward, SnowflakeLongIdGenerator engine,
                        MachineIdProvider provider) {
            this.machineId = machineId;
            this.maxClockBackward = maxClockBackward;
            this.provider = provider;
            this.activeMachineId = machineId;
            this.activeEngine = Objects.requireNonNull(engine, "engine must not be null");
            this.engines.put(machineId, this.activeEngine);
        }

        private long machineId() {
            return machineId;
        }

        private Duration maxClockBackward() {
            return maxClockBackward;
        }

        private SnowflakeLongIdGenerator engine() {
            return activeEngine;
        }

        private MachineIdProvider provider() {
            return provider;
        }

        private SnowflakeLongIdGenerator engineFor(long targetMachineId) {
            if (activeMachineId == targetMachineId) {
                return activeEngine;
            }
            SnowflakeLongIdGenerator resolved = engines.computeIfAbsent(targetMachineId,
                    id -> new SnowflakeLongIdGenerator(id, maxClockBackward));
            activeEngine = resolved;
            activeMachineId = targetMachineId;
            return resolved;
        }
    }
}
