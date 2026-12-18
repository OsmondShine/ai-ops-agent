package com.example.aiops.distributed;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentOutboxFailureService {
    private final JdbcTemplate jdbc;
    public AgentOutboxFailureService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    public void recordFailure(String outboxId, String errorCode, int maxAttempts) {
        List<OutboxFailure> rows = jdbc.query("""
                SELECT aggregate_id,payload,event_type,publish_attempts,status
                  FROM agent_outbox WHERE outbox_id=? FOR UPDATE
                """, (rs,n)->new OutboxFailure(rs.getString("aggregate_id"),rs.getString("payload"),
                        rs.getString("event_type"),rs.getInt("publish_attempts"),rs.getString("status")),outboxId);
        if(rows.isEmpty() || !"PENDING".equals(rows.getFirst().status())) return;
        OutboxFailure row=rows.getFirst();
        int attempts=row.attempts()+1;
        if(attempts>=Math.max(1,maxAttempts)) {
            jdbc.update("""
                    INSERT INTO agent_outbox_dead_letter
                        (outbox_id,aggregate_id,event_type,payload,publish_attempts,last_error)
                    VALUES(?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE publish_attempts=VALUES(publish_attempts),
                        last_error=VALUES(last_error)
                    """,outboxId,row.aggregateId(),row.eventType(),row.payload(),attempts,errorCode);
            jdbc.update("""
                    UPDATE agent_outbox SET status='DEAD',publish_attempts=?,last_error=?
                     WHERE outbox_id=? AND status='PENDING'
                    """,attempts,errorCode,outboxId);
            jdbc.update("""
                    UPDATE agent_run SET status='FAILED',error_code='OUTBOX_PUBLISH_EXHAUSTED',
                           error_message='Task dispatch failed after bounded Outbox retries',
                           completed_at=CURRENT_TIMESTAMP(6),version=version+1
                     WHERE run_id=? AND status='QUEUED'
                    """,row.aggregateId());
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'OUTBOX_DEAD_LETTERED',JSON_OBJECT('outboxId',?,'attempts',?,'errorCode',?))
                    """,row.aggregateId(),outboxId,attempts,errorCode);
        } else {
            long delay=Math.min(300,1L << Math.min(attempts,8));
            jdbc.update("""
                    UPDATE agent_outbox SET publish_attempts=?,
                           available_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),last_error=?
                     WHERE outbox_id=? AND status='PENDING'
                    """,attempts,delay,errorCode,outboxId);
        }
    }

    private record OutboxFailure(String aggregateId,String payload,String eventType,int attempts,String status) {}
}
