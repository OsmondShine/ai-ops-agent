package com.example.aiops.distributed;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentDistributedRetryService {
    private final JdbcTemplate jdbc;
    public AgentDistributedRetryService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    public boolean scheduleRetry(String runId, String owner, long token, long delayMillis, int maxRetries,
                                 String errorCode) {
        int changed = jdbc.update("""
                UPDATE agent_run
                   SET status='RETRY_WAIT', execution_retry_count=execution_retry_count+1,
                       retry_at=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)),
                       error_code=?, error_message='Transient provider failure; retry scheduled',
                       lease_owner=NULL, lease_until=NULL, heartbeat_at=NULL,tenant_slot_acquired=0,
                       version=version+1
                 WHERE run_id=? AND status='RUNNING' AND tenant_slot_acquired=1 AND lease_owner=? AND fencing_token=?
                   AND lease_until>CURRENT_TIMESTAMP(6) AND execution_retry_count<?
                   AND (deadline_at IS NULL OR deadline_at>CURRENT_TIMESTAMP(6))
                """, delayMillis * 1000L, errorCode, runId, owner, token, maxRetries);
        if (changed != 1) return false;
        releaseTenantSlot(runId);
        jdbc.update("""
                UPDATE agent_step SET status='FAILED', error_code='LLM_PROVIDER_RETRY',
                       error_message='Transient provider failure; retry scheduled',
                       completed_at=CURRENT_TIMESTAMP(6)
                 WHERE run_id=? AND status='RUNNING'
                """, runId);
        jdbc.update("""
                INSERT INTO agent_event(run_id,event_type,event_payload)
                VALUES(?,'RUN_RETRY_SCHEDULED',JSON_OBJECT('delayMillis',?,'errorCode',?))
                """, runId, delayMillis, errorCode);
        return true;
    }

    @Transactional
    public boolean failPermanently(String runId, String owner, long token, String errorCode) {
        int changed = jdbc.update("""
                UPDATE agent_run SET status='FAILED',error_code=?,
                       error_message='Worker execution failed',
                       completed_at=CURRENT_TIMESTAMP(6),tenant_slot_acquired=0,
                       lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,version=version+1
                 WHERE run_id=? AND status='RUNNING' AND tenant_slot_acquired=1 AND lease_owner=? AND fencing_token=?
                   AND lease_until>CURRENT_TIMESTAMP(6)
                   AND (deadline_at IS NULL OR deadline_at>CURRENT_TIMESTAMP(6))
                """, errorCode, runId, owner, token);
        if (changed == 0) {
            int timedOut = jdbc.update("""
                    UPDATE agent_run SET status='TIMED_OUT',error_code='RUN_DEADLINE_EXCEEDED',
                           error_message='Run exceeded its deadline during Worker failure handling',
                           completed_at=CURRENT_TIMESTAMP(6),tenant_slot_acquired=0,
                           lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,version=version+1
                     WHERE run_id=? AND status='RUNNING' AND tenant_slot_acquired=1 AND lease_owner=? AND fencing_token=?
                       AND lease_until>CURRENT_TIMESTAMP(6) AND deadline_at<=CURRENT_TIMESTAMP(6)
                    """,runId,owner,token);
            if(timedOut==0) return false;
            releaseTenantSlot(runId);
            jdbc.update("""
                    UPDATE agent_step SET status='FAILED',error_code='RUN_DEADLINE_EXCEEDED',
                           error_message='Run exceeded its deadline',completed_at=CURRENT_TIMESTAMP(6)
                     WHERE run_id=? AND status='RUNNING'
                    """,runId);
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_TIMED_OUT',JSON_OBJECT('reason','DEADLINE_EXPIRED_DURING_FAILURE'))
                    """,runId);
            return true;
        }
        releaseTenantSlot(runId);
        jdbc.update("""
                UPDATE agent_step SET status='FAILED',error_code='WORKER_EXECUTION_FAILED',
                       error_message='Worker execution failed',completed_at=CURRENT_TIMESTAMP(6)
                 WHERE run_id=? AND status='RUNNING'
                """, runId);
        jdbc.update("""
                INSERT INTO agent_event(run_id,event_type,event_payload)
                VALUES(?,'RUN_FAILED',JSON_OBJECT('errorCode',?,'source','worker'))
                """, runId, errorCode);
        return true;
    }

    private void releaseTenantSlot(String runId) {
        jdbc.update("""
                UPDATE agent_tenant_runtime_limit q
                JOIN agent_run r ON r.tenant_id=q.tenant_id
                   SET q.running_count=GREATEST(0,q.running_count-1)
                 WHERE r.run_id=?
                """,runId);
    }
}
