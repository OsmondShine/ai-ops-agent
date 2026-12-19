package com.example.aiops.distributed;

import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentRunLeaseService {
    private final JdbcTemplate jdbc;
    private final int defaultTenantConcurrency;

    public AgentRunLeaseService(JdbcTemplate jdbc,
            @Value("${ops.agent.distributed.default-tenant-concurrency:2}") int defaultTenantConcurrency) {
        this.jdbc = jdbc;
        this.defaultTenantConcurrency = Math.max(1, defaultTenantConcurrency);
    }

    @Transactional
    public Long claim(String runId, String owner, Duration leaseTtl) {
        List<String> tenants = jdbc.query("""
                SELECT tenant_id FROM agent_run WHERE run_id=? AND status='QUEUED' FOR UPDATE
                """, (rs,n) -> rs.getString(1), runId);
        if (tenants.isEmpty()) return null;
        String tenantId = tenants.getFirst();
        jdbc.update("""
                INSERT INTO agent_tenant_runtime_limit(tenant_id,max_running,max_queued)
                VALUES(?,?,100) ON DUPLICATE KEY UPDATE tenant_id=VALUES(tenant_id)
                """, tenantId, defaultTenantConcurrency);
        List<Integer> slots = jdbc.query("""
                SELECT running_count,max_running FROM agent_tenant_runtime_limit
                 WHERE tenant_id=? FOR UPDATE
                """, (rs,n) -> rs.getInt("running_count") < rs.getInt("max_running") ? 1 : 0, tenantId);
        if (slots.isEmpty() || slots.getFirst() == 0) return null;

        int changed = jdbc.update("""
                UPDATE agent_run
                   SET status='RUNNING', lease_owner=?, lease_until=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)),
                       heartbeat_at=CURRENT_TIMESTAMP(6), started_at=COALESCE(started_at,CURRENT_TIMESTAMP(6)),
                       fencing_token=fencing_token+1, tenant_slot_acquired=1, version=version+1
                 WHERE run_id=? AND status='QUEUED' AND tenant_slot_acquired=0
                """, owner, leaseTtl.toMillis()*1000L, runId);
        if (changed != 1) return null;
        jdbc.update("UPDATE agent_tenant_runtime_limit SET running_count=running_count+1 WHERE tenant_id=?", tenantId);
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
        List<LeaseReleaseRow> rows = jdbc.query("""
                SELECT tenant_id,status,tenant_slot_acquired FROM agent_run
                 WHERE run_id=? AND lease_owner=? AND fencing_token=? FOR UPDATE
                """, (rs,n)->new LeaseReleaseRow(rs.getString("tenant_id"),rs.getString("status"),
                        rs.getBoolean("tenant_slot_acquired")), runId, owner, token);
        if (rows.isEmpty()) return;
        LeaseReleaseRow row = rows.getFirst();
        if (!List.of("SUCCEEDED","FAILED","CANCELLED","TIMED_OUT","RETRY_WAIT","QUEUED","WAITING_APPROVAL").contains(row.status())) return;
        jdbc.update("""
                UPDATE agent_run SET lease_owner=NULL,lease_until=NULL,heartbeat_at=NULL,
                       tenant_slot_acquired=0
                 WHERE run_id=? AND lease_owner=? AND fencing_token=?
                """,runId,owner,token);
        if (row.slotAcquired()) {
            jdbc.update("""
                    UPDATE agent_tenant_runtime_limit
                       SET running_count=GREATEST(0,running_count-1)
                     WHERE tenant_id=?
                    """,row.tenantId());
        }
    }

    private record LeaseReleaseRow(String tenantId,String status,boolean slotAcquired) {}
}
