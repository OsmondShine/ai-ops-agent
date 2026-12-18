package com.example.aiops.distributed;

import java.time.Duration;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentRunLeaseService {
    private final JdbcTemplate jdbc;
    public AgentRunLeaseService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    public Long claim(String runId, String owner, Duration leaseTtl) {
        int changed = jdbc.update("""
                UPDATE agent_run
                   SET status='RUNNING', lease_owner=?, lease_until=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)),
                       heartbeat_at=CURRENT_TIMESTAMP(6), started_at=COALESCE(started_at,CURRENT_TIMESTAMP(6)),
                       fencing_token=fencing_token+1, version=version+1
                 WHERE run_id=? AND status='QUEUED'
                """, owner, leaseTtl.toMillis()*1000L, runId);
        if (changed != 1) return null;
        Long token=jdbc.queryForObject("SELECT fencing_token FROM agent_run WHERE run_id=?", Long.class, runId);
        jdbc.update("""
                INSERT INTO agent_event(run_id,event_type,event_payload)
                VALUES(?,'RUN_STARTED',JSON_OBJECT('workerOwner',?,'fencingToken',?))
                """,runId,owner,token);
        return token;
    }

    public boolean renew(String runId, String owner, long token, Duration ttl) {
        return jdbc.update("""
                UPDATE agent_run SET lease_until=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)),
                       heartbeat_at=CURRENT_TIMESTAMP(6), version=version+1
                 WHERE run_id=? AND status='RUNNING' AND lease_owner=? AND fencing_token=?
                   AND lease_until>CURRENT_TIMESTAMP(6)
                """, ttl.toMillis()*1000L, runId, owner, token) == 1;
    }

    public boolean owns(String runId, String owner, long token) {
        List<Integer> rows = jdbc.query("""
                SELECT 1 FROM agent_run WHERE run_id=? AND status='RUNNING'
                  AND lease_owner=? AND fencing_token=? AND lease_until>CURRENT_TIMESTAMP(6)
                """, (rs,n)->rs.getInt(1), runId, owner, token);
        return !rows.isEmpty();
    }

    @Transactional
    public void release(String runId, String owner, long token) {
        jdbc.update("""
                UPDATE agent_run SET lease_owner=NULL, lease_until=NULL
                 WHERE run_id=? AND lease_owner=? AND fencing_token=?
                   AND (lease_until>CURRENT_TIMESTAMP(6) OR status IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT'))
                """, runId, owner, token);
    }
}
