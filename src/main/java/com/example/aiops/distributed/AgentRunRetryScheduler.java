package com.example.aiops.distributed;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class AgentRunRetryScheduler {
    private static final Logger log = LoggerFactory.getLogger(AgentRunRetryScheduler.class);
    private final JdbcTemplate jdbc;
    public AgentRunRetryScheduler(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Scheduled(fixedDelayString="${ops.agent.distributed.retry-poll-millis:1000}")
    @Transactional
    public void dispatchDueRetries() {
        List<String> due = jdbc.query("""
                SELECT run_id FROM agent_run
                 WHERE status='RETRY_WAIT' AND retry_at<=CURRENT_TIMESTAMP(6)
                   AND (deadline_at IS NULL OR deadline_at>CURRENT_TIMESTAMP(6))
                 ORDER BY retry_at LIMIT 50 FOR UPDATE SKIP LOCKED
                """, (rs, n) -> rs.getString(1));
        for (String runId : due) {
            int changed = jdbc.update("""
                    UPDATE agent_run SET status='QUEUED',retry_at=NULL,
                           error_code=NULL,error_message=NULL,version=version+1
                     WHERE run_id=? AND status='RETRY_WAIT'
                       AND retry_at<=CURRENT_TIMESTAMP(6)
                       AND (deadline_at IS NULL OR deadline_at>CURRENT_TIMESTAMP(6))
                    """, runId);
            if (changed != 1) continue;
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_RETRY_READY',JSON_OBJECT('dispatch','outbox'))
                    """, runId);
            int outbox = jdbc.update("""
                    UPDATE agent_outbox SET status='PENDING',available_at=CURRENT_TIMESTAMP(6),
                           published_at=NULL,last_error=NULL
                     WHERE aggregate_id=? AND event_type='AGENT_RUN_QUEUED'
                    """, runId);
            if (outbox == 0) {
                jdbc.update("""
                        INSERT INTO agent_outbox(outbox_id,aggregate_id,event_type,payload)
                        VALUES(?,?,'AGENT_RUN_QUEUED',JSON_OBJECT('runId',?))
                        """, UUID.randomUUID().toString(), runId, runId);
            }
            log.info("Durable retry is ready for dispatch: runId={}", runId);
        }
        List<String> expired = jdbc.query("""
                SELECT run_id FROM agent_run
                 WHERE status='RETRY_WAIT' AND deadline_at<=CURRENT_TIMESTAMP(6)
                 ORDER BY deadline_at LIMIT 50 FOR UPDATE SKIP LOCKED
                """,(rs,n)->rs.getString(1));
        for(String runId:expired) {
            int timedOut=jdbc.update("""
                    UPDATE agent_run SET status='TIMED_OUT',retry_at=NULL,
                           error_code='RUN_DEADLINE_EXCEEDED',
                           error_message='Run exceeded its deadline while waiting to retry',
                           completed_at=CURRENT_TIMESTAMP(6),version=version+1
                     WHERE run_id=? AND status='RETRY_WAIT' AND deadline_at<=CURRENT_TIMESTAMP(6)
                    """,runId);
            if(timedOut==1) jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_TIMED_OUT',JSON_OBJECT('reason','RETRY_WAIT_DEADLINE_EXPIRED'))
                    """,runId);
        }
    }
}
