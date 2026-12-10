package top.egon.cola.component.accessguard.execution;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class ThreadPoolTimeLimiter extends AbstractExecutorTimeLimiter {

    public ThreadPoolTimeLimiter(
            String name,
            int corePoolSize,
            int maxPoolSize,
            Duration keepAlive,
            int queueCapacity
    ) {
        super(createExecutor(name, corePoolSize, maxPoolSize, keepAlive, queueCapacity), TimeLimiterType.THREAD_POOL);
    }

    private static ThreadPoolExecutor createExecutor(
            String name,
            int corePoolSize,
            int maxPoolSize,
            Duration keepAlive,
            int queueCapacity
    ) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("thread-pool name must not be blank");
        }
        if (corePoolSize <= 0 || maxPoolSize < corePoolSize) {
            throw new IllegalArgumentException("thread-pool sizes are invalid");
        }
        if (keepAlive == null || keepAlive.isNegative()) {
            throw new IllegalArgumentException("thread-pool keepAlive must not be negative");
        }
        if (queueCapacity < 0) {
            throw new IllegalArgumentException("thread-pool queueCapacity must not be negative");
        }
        BlockingQueue<Runnable> queue = queueCapacity == 0
                ? new SynchronousQueue<>()
                : new ArrayBlockingQueue<>(queueCapacity);
        return new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                keepAlive.toNanos(),
                TimeUnit.NANOSECONDS,
                queue,
                Thread.ofPlatform().name(name.trim() + "-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }
}
