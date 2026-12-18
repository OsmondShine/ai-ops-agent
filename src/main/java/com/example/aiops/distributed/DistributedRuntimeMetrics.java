package com.example.aiops.distributed;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Counter;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class DistributedRuntimeMetrics {
    private final JdbcTemplate jdbc;
    private final RabbitAdmin rabbitAdmin;
    private final Counter started, succeeded, failed, retries, duplicateDeliveries, outboxPublished, outboxPublishFailed,
            capacityDeferred, leaseLost, fenced, cancelled, timedOut;
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private final AtomicLong queued = new AtomicLong(), running = new AtomicLong(),
            retryWaiting = new AtomicLong(), pendingOutbox = new AtomicLong(), deadOutbox = new AtomicLong(), leaseRecoveries = new AtomicLong(),
            oldestOutboxAgeSeconds = new AtomicLong(), expiredLeases = new AtomicLong(), rabbitQueueDepth = new AtomicLong(), rabbitDlqDepth = new AtomicLong(), brokerDeadLetters = new AtomicLong();

    public DistributedRuntimeMetrics(MeterRegistry registry, JdbcTemplate jdbc, WorkerDrainLifecycle drain, RabbitAdmin rabbitAdmin) {
        this.jdbc = jdbc;
        this.rabbitAdmin = rabbitAdmin;
        started = registry.counter("aiops.worker.started");
        succeeded = registry.counter("aiops.worker.succeeded");
        failed = registry.counter("aiops.worker.failed");
        retries = registry.counter("aiops.worker.retry.scheduled");
        duplicateDeliveries = registry.counter("aiops.worker.duplicate.delivery");
        capacityDeferred = registry.counter("aiops.worker.tenant.capacity.deferred");
        outboxPublished = registry.counter("aiops.outbox.published");
        outboxPublishFailed = registry.counter("aiops.outbox.publish.failed");
        cancelled = registry.counter("aiops.worker.cancelled");
        timedOut = registry.counter("aiops.worker.timed.out");
        leaseLost = registry.counter("aiops.worker.lease.lost");
        fenced = registry.counter("aiops.worker.fencing.rejected");
        registry.gauge("aiops.worker.active", activeWorkers);
        registry.gauge("aiops.worker.draining", drain, value -> value.isDraining() ? 1 : 0);
        registry.gauge("aiops.runs.queued", queued);
        registry.gauge("aiops.runs.running", running);
        registry.gauge("aiops.runs.retry.waiting", retryWaiting);
        registry.gauge("aiops.outbox.pending", pendingOutbox);
        registry.gauge("aiops.outbox.dead", deadOutbox);
        registry.gauge("aiops.worker.lease.recoveries", leaseRecoveries);
        registry.gauge("aiops.outbox.oldest.age.seconds", oldestOutboxAgeSeconds);
        registry.gauge("aiops.worker.lease.expired", expiredLeases);
        registry.gauge("aiops.rabbit.queue.depth", rabbitQueueDepth);
        registry.gauge("aiops.rabbit.dlq.depth", rabbitDlqDepth);
        registry.gauge("aiops.rabbit.dlq.archived", brokerDeadLetters);
    }

    public void outboxPublished() { outboxPublished.increment(); }
    public void outboxPublishFailed() { outboxPublishFailed.increment(); }
    public void workerStarted() { activeWorkers.incrementAndGet(); started.increment(); }
    public void workerFinished() { activeWorkers.updateAndGet(v -> Math.max(0, v - 1)); }
    public void workerSucceeded() { succeeded.increment(); }
    public void workerFailed() { failed.increment(); }
    public void workerCancelled() { cancelled.increment(); }
    public void workerTimedOut() { timedOut.increment(); }
    public void retryScheduled() { retries.increment(); }
    public void duplicateDelivery() { duplicateDeliveries.increment(); }
    public void tenantCapacityDeferred() { capacityDeferred.increment(); }
    public void leaseLost() { leaseLost.increment(); }
    public void workerLeaseFenced() { fenced.increment(); }

    @Scheduled(fixedDelayString="${ops.agent.distributed.metrics-refresh-millis:10000}")
    public void refreshDatabaseGauges() {
        try {
            queued.set(count("QUEUED"));
            running.set(count("RUNNING"));
            retryWaiting.set(count("RETRY_WAIT"));
            pendingOutbox.set(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_outbox WHERE status='PENDING'", Long.class));
            deadOutbox.set(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_outbox_dead_letter", Long.class));
            leaseRecoveries.set(jdbc.queryForObject(
                    "SELECT COALESCE(SUM(recovery_count),0) FROM agent_run", Long.class));
            oldestOutboxAgeSeconds.set(jdbc.queryForObject("""
                    SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),CURRENT_TIMESTAMP(6)),0)
                      FROM agent_outbox WHERE status='PENDING'
                    """,Long.class));
            expiredLeases.set(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM agent_run
                     WHERE status IN ('RUNNING','CANCEL_REQUESTED')
                       AND lease_until<=CURRENT_TIMESTAMP(6)
                    """,Long.class));
            QueueInformation queueInfo=rabbitAdmin.getQueueInfo(DistributedQueueConfiguration.QUEUE);
            QueueInformation dlqInfo=rabbitAdmin.getQueueInfo(DistributedQueueConfiguration.DEAD_QUEUE);
            rabbitQueueDepth.set(queueInfo==null?0:queueInfo.getMessageCount());
            rabbitDlqDepth.set(dlqInfo==null?0:dlqInfo.getMessageCount());
            brokerDeadLetters.set(jdbc.queryForObject("SELECT COUNT(*) FROM agent_broker_dead_letter",Long.class));
        } catch (RuntimeException ignored) {
            // Metrics must never become a dependency of task execution.
        }
    }

    private long count(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_run WHERE status=?", Long.class, status);
    }
}
