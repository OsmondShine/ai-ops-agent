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

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    public OutboxPublisher(JdbcTemplate jdbc, RabbitTemplate rabbit) {
        this.jdbc = jdbc; this.rabbit = rabbit;
    }

    @Scheduled(fixedDelayString = "${ops.agent.distributed.outbox-poll-millis:500}")
    public void publishPending() {
        List<OutboxItem> batch = jdbc.query("""
                SELECT outbox_id, aggregate_id FROM agent_outbox
                 WHERE status='PENDING' AND available_at<=CURRENT_TIMESTAMP(6)
                 ORDER BY created_at LIMIT 50
                """, (rs, n) -> new OutboxItem(rs.getString(1), rs.getString(2)));
        for (OutboxItem item : batch) {
            try {
                CorrelationData confirmation = new CorrelationData(item.id());
                rabbit.convertAndSend(DistributedQueueConfiguration.EXCHANGE,
                        DistributedQueueConfiguration.ROUTING_KEY, item.runId(), confirmation);
                CorrelationData.Confirm confirm = confirmation.getFuture().get(5, TimeUnit.SECONDS);
                if (!confirm.isAck()) throw new IllegalStateException("RabbitMQ did not confirm publish");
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
                log.warn("Outbox publish failed; will retry: outboxId={}, runId={}", item.id(), item.runId());
            }
        }
    }
    private record OutboxItem(String id, String runId) {}
}
