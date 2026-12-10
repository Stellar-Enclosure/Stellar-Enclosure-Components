package top.egon.cola.component.accessguard.execution;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class VirtualThreadTimeLimiter extends AbstractExecutorTimeLimiter {

    public VirtualThreadTimeLimiter() {
        this(Executors.newVirtualThreadPerTaskExecutor());
    }

    VirtualThreadTimeLimiter(ExecutorService executor) {
        super(executor, TimeLimiterType.VIRTUAL_THREAD);
    }
}
