package com.example.aiops.agent.runtime;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Local bounded delayed executor for synchronous Run retries.
 * It avoids sleeping on the request thread, but is intentionally not a durable worker scheduler.
 */
@Component
public class AgentRetryBackoffScheduler {
    private static final int MAX_PENDING_BACKOFFS = 128;
    private final Semaphore permits = new Semaphore(MAX_PENDING_BACKOFFS);
    private final ScheduledThreadPoolExecutor executor;

    public AgentRetryBackoffScheduler() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "agent-retry-scheduler-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ScheduledThreadPoolExecutor(1, factory);
        this.executor.setRemoveOnCancelPolicy(true);
        this.executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    public void await(long delayMillis) throws InterruptedException {
        if (delayMillis < 0) throw new IllegalArgumentException("Retry delay must be non-negative");
        if (!permits.tryAcquire()) {
            throw new RejectedExecutionException("Agent retry scheduler is at capacity");
        }
        ScheduledFuture<?> scheduled = null;
        CompletableFuture<Void> elapsed = new CompletableFuture<>();
        try {
            scheduled = executor.schedule(() -> elapsed.complete(null), delayMillis, TimeUnit.MILLISECONDS);
            elapsed.get();
        } catch (ExecutionException ex) {
            throw new IllegalStateException("Retry backoff scheduler failed", ex.getCause());
        } finally {
            if (scheduled != null && !elapsed.isDone()) scheduled.cancel(false);
            permits.release();
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
