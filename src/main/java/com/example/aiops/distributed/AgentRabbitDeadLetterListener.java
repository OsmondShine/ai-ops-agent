package com.example.aiops.distributed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class AgentRabbitDeadLetterListener {
    private final JdbcTemplate jdbc;
    public AgentRabbitDeadLetterListener(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @RabbitListener(queues=DistributedQueueConfiguration.DEAD_QUEUE)
    @Transactional
    public void archive(String runId) {
        String body=runId==null?"":runId;
        String hash=sha256(body);
        jdbc.update("""
                INSERT IGNORE INTO agent_broker_dead_letter(run_id,message_hash,message_body,reason)
                VALUES(?,?,?,'RABBIT_DELIVERY_LIMIT_EXCEEDED')
                """,body,hash,body);
        List<String> statuses=jdbc.query("""
                SELECT status FROM agent_run WHERE run_id=? FOR UPDATE
                """,(rs,n)->rs.getString(1),body);
        if(statuses.isEmpty() || !"QUEUED".equals(statuses.getFirst())) return;
        int failed=jdbc.update("""
                UPDATE agent_run SET status='FAILED',error_code='BROKER_DELIVERY_EXHAUSTED',
                       error_message='RabbitMQ delivery limit exhausted; message archived in broker DLQ',
                       completed_at=CURRENT_TIMESTAMP(6),version=version+1
                 WHERE run_id=? AND status='QUEUED'
                """,body);
        if(failed==1) jdbc.update("""
                INSERT INTO agent_event(run_id,event_type,event_payload)
                VALUES(?,'RUN_FAILED',JSON_OBJECT('reason','BROKER_DELIVERY_EXHAUSTED'))
                """,body);
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable",ex);
        }
    }
}
