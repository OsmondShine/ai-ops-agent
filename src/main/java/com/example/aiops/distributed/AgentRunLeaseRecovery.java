package com.example.aiops.distributed;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class AgentRunLeaseRecovery {
    private static final Logger log=LoggerFactory.getLogger(AgentRunLeaseRecovery.class);
    private final JdbcTemplate jdbc;
    private final int maxRecoveries;

    @Autowired
    public AgentRunLeaseRecovery(JdbcTemplate jdbc,
            @Value("${ops.agent.distributed.max-recoveries:5}") int maxRecoveries) {
        this.jdbc=jdbc;
        this.maxRecoveries=Math.max(1,maxRecoveries);
    }

    public AgentRunLeaseRecovery(JdbcTemplate jdbc) { this(jdbc,5); }

    private record ExpiredRun(String runId,String status,String tenantId,
                              boolean slotAcquired,boolean deadlineExpired,int recoveryCount) {}

    @Scheduled(fixedDelayString="${ops.agent.distributed.recovery-poll-millis:5000}")
    @Transactional
    public void recoverExpiredLeases(){
        List<ExpiredRun> expired=jdbc.query("""
                SELECT run_id,status,tenant_id,tenant_slot_acquired,recovery_count,
                       (deadline_at IS NOT NULL AND deadline_at<=CURRENT_TIMESTAMP(6)) deadline_expired
                  FROM agent_run
                 WHERE status IN ('RUNNING','CANCEL_REQUESTED','WAITING_APPROVAL','QUEUED') AND lease_until IS NOT NULL
                   AND lease_until<=CURRENT_TIMESTAMP(6)
                 ORDER BY lease_until LIMIT 50 FOR UPDATE SKIP LOCKED
                """,(rs,n)->new ExpiredRun(rs.getString("run_id"),rs.getString("status"),
                rs.getString("tenant_id"),rs.getBoolean("tenant_slot_acquired"),
                rs.getBoolean("deadline_expired"),rs.getInt("recovery_count")));
        for(ExpiredRun item:expired){
            String runId=item.runId();
            if ("WAITING_APPROVAL".equals(item.status()) || "QUEUED".equals(item.status())) {
                int released = jdbc.update("""
                        UPDATE agent_run SET lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,
                               tenant_slot_acquired=0,version=version+1
                         WHERE run_id=? AND status=? AND lease_until<=CURRENT_TIMESTAMP(6)
                        """, runId, item.status());
                if (released == 1) {
                    releaseTenantSlot(item);
                    String event = "WAITING_APPROVAL".equals(item.status())
                            ? "APPROVAL_WORKER_LEASE_RELEASED" : "QUEUED_STALE_LEASE_RELEASED";
                    jdbc.update("""
                            INSERT INTO agent_event(run_id,event_type,event_payload)
                            VALUES(?,?,JSON_OBJECT('leaseReleased',true))
                            """, runId, event);
                }
                continue;
            }
            if("CANCEL_REQUESTED".equals(item.status())){
                int cancelled=jdbc.update("""
                        UPDATE agent_run SET status='CANCELLED',lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,
                               tenant_slot_acquired=0,completed_at=CURRENT_TIMESTAMP(6),
                               recovery_count=recovery_count+1,version=version+1
                         WHERE run_id=? AND status='CANCEL_REQUESTED' AND lease_until<=CURRENT_TIMESTAMP(6)
                        """,runId);
                if(cancelled==1) {
                    releaseTenantSlot(item);
                    jdbc.update("UPDATE agent_step SET status='FAILED',error_code='RUN_CANCELLED',error_message='Run cancelled after Worker lease expired',completed_at=CURRENT_TIMESTAMP(6) WHERE run_id=? AND status='RUNNING'",runId);
                    jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,'RUN_CANCELLED',JSON_OBJECT('reason','WORKER_LEASE_EXPIRED_AFTER_CANCEL'))",runId);
                }
                continue;
            }
            if(item.deadlineExpired()){
                int timedOut=jdbc.update("""
                        UPDATE agent_run SET status='TIMED_OUT',lease_owner=NULL,lease_until=NULL,
                               tenant_slot_acquired=0,completed_at=CURRENT_TIMESTAMP(6),
                               error_code='RUN_DEADLINE_EXCEEDED',error_message='Run deadline expired while Worker lease was abandoned',
                               recovery_count=recovery_count+1,version=version+1
                         WHERE run_id=? AND status='RUNNING' AND lease_until<=CURRENT_TIMESTAMP(6)
                        """,runId);
                if(timedOut==1) {
                    releaseTenantSlot(item);
                    jdbc.update("UPDATE agent_step SET status='FAILED',error_code='RUN_DEADLINE_EXCEEDED',error_message='Run deadline expired',completed_at=CURRENT_TIMESTAMP(6) WHERE run_id=? AND status='RUNNING'",runId);
                    jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,'RUN_TIMED_OUT',JSON_OBJECT('reason','WORKER_LEASE_EXPIRED_AFTER_DEADLINE'))",runId);
                }
                continue;
            }
            if(item.recoveryCount()>=maxRecoveries) {
                int failed=jdbc.update("""
                        UPDATE agent_run SET status='FAILED',lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,
                               tenant_slot_acquired=0,completed_at=CURRENT_TIMESTAMP(6),
                               error_code='WORKER_RECOVERY_EXHAUSTED',error_message='Worker lease recovery limit exhausted',
                               recovery_count=recovery_count+1,version=version+1
                         WHERE run_id=? AND status='RUNNING' AND lease_until<=CURRENT_TIMESTAMP(6)
                        """,runId);
                if(failed==1) {
                    releaseTenantSlot(item);
                    jdbc.update("UPDATE agent_step SET status='FAILED',error_code='WORKER_RECOVERY_EXHAUSTED',error_message='Worker recovery limit exhausted',completed_at=CURRENT_TIMESTAMP(6) WHERE run_id=? AND status='RUNNING'",runId);
                    jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,'RUN_FAILED',JSON_OBJECT('reason','WORKER_RECOVERY_EXHAUSTED'))",runId);
                }
                continue;
            }
            int changed=jdbc.update("""
                    UPDATE agent_run SET status='QUEUED',lease_owner=NULL,lease_until=NULL,
                           tenant_slot_acquired=0,heartbeat_at=NULL,
                           recovery_count=recovery_count+1,version=version+1
                     WHERE run_id=? AND status='RUNNING' AND lease_until<=CURRENT_TIMESTAMP(6)
                    """,runId);
            if(changed!=1)continue;
            releaseTenantSlot(item);
            jdbc.update("""
                    UPDATE agent_step SET status='FAILED',error_code='WORKER_LEASE_EXPIRED',
                           error_message='Worker lease expired; run will be redelivered',
                           completed_at=CURRENT_TIMESTAMP(6),
                           duration_ms=TIMESTAMPDIFF(MICROSECOND,started_at,CURRENT_TIMESTAMP(6)) DIV 1000
                     WHERE run_id=? AND status='RUNNING'
                    """,runId);
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_LEASE_EXPIRED',JSON_OBJECT('requeued',true))
                    """,runId);
            int outbox=jdbc.update("""
                    UPDATE agent_outbox SET status='PENDING',available_at=CURRENT_TIMESTAMP(6),
                           published_at=NULL,last_error=NULL
                     WHERE aggregate_id=? AND event_type='AGENT_RUN_QUEUED'
                    """,runId);
            if(outbox==0){
                jdbc.update("""
                        INSERT INTO agent_outbox(outbox_id,aggregate_id,event_type,payload)
                        VALUES(?,?,'AGENT_RUN_QUEUED',JSON_OBJECT('runId',?))
                        """,UUID.randomUUID().toString(),runId,runId);
            }
            log.warn("Expired worker lease recovered and requeued: runId={}",runId);
        }
    }

    private void releaseTenantSlot(ExpiredRun run) {
        if(run.slotAcquired()) jdbc.update("""
                UPDATE agent_tenant_runtime_limit
                   SET running_count=GREATEST(0,running_count-1)
                 WHERE tenant_id=?
                """,run.tenantId());
    }
}
