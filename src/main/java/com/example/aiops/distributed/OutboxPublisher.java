package com.example.aiops.distributed;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final DistributedRuntimeMetrics metrics;
    private final int batchSize;
    public OutboxPublisher(JdbcTemplate jdbc, RabbitTemplate rabbit, DistributedRuntimeMetrics metrics,
            @Value("${ops.agent.distributed.outbox-batch-size:50}") int batchSize) {
        this.jdbc = jdbc; this.rabbit = rabbit; this.metrics=metrics;
        this.batchSize=Math.max(1,Math.min(500,batchSize));
    }

    @Scheduled(fixedDelayString = "${ops.agent.distributed.outbox-poll-millis:500}")
    public void publishPending() {
        List<OutboxItem> batch = jdbc.query("""
                WITH ranked AS (
                    SELECT o.outbox_id,o.aggregate_id,o.created_at,
                           ROW_NUMBER() OVER (PARTITION BY r.tenant_id ORDER BY o.created_at,o.outbox_id) tenant_rank,
                           COALESCE(q.running_count,0) running_count,
                           COALESCE(q.max_running,2) max_running
                      FROM agent_outbox o
                      JOIN agent_run r ON r.run_id=o.aggregate_id
                      LEFT JOIN agent_tenant_runtime_limit q ON q.tenant_id=r.tenant_id
                     WHERE o.status='PENDING' AND o.available_at<=CURRENT_TIMESTAMP(6)
                       AND r.status='QUEUED'
                )
                SELECT outbox_id,aggregate_id FROM ranked
                 ORDER BY tenant_rank,(running_count/GREATEST(max_running,1)),created_at
                 LIMIT ?
                """, (rs, n) -> new OutboxItem(rs.getString(1), rs.getString(2)),batchSize);
        for (OutboxItem item : batch) {
            try {
                CorrelationData confirmation = new CorrelationData(item.id());
                rabbit.convertAndSend(DistributedQueueConfiguration.EXCHANGE,
                        DistributedQueueConfiguration.ROUTING_KEY, item.runId(), confirmation);
                CorrelationData.Confirm confirm = confirmation.getFuture().get(5, TimeUnit.SECONDS);
                if (!confirm.isAck()) throw new IllegalStateException("RabbitMQ did not confirm publish");
                metrics.outboxPublished();
                jdbc.update("""
                        UPDATE agent_outbox SET status='PUBLISHED', published_at=CURRENT_TIMESTAMP(6),
                               publish_attempts=publish_attempts+1, last_error=NULL
                         WHERE outbox_id=? AND status='PENDING'
                        """, item.id());
            } catch (Exception ex) {
                jdbc.update("""
                        UPDATE agent_outbox SET publish_attempts=publish_attempts+1,
                               available_at=TIMESTAMPADD(SECOND, LEAST(60, POW(2, LEAST(publish_attempts, 6))),
                               CURRENT_TIMESTAMP(6)), last_error=LEFT(?,512)
                         WHERE outbox_id=? AND status='PENDING'
                        """, ex.getClass().getSimpleName(), item.id());
                metrics.outboxPublishFailed();
                log.warn("Outbox publish failed; will retry: outboxId={}, runId={}", item.id(), item.runId());
            }
        }
    }
    private record OutboxItem(String id, String runId) {}
}
