package com.example.aiops.distributed;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class AgentTenantQuotaReconciler {
    private final JdbcTemplate jdbc;
    public AgentTenantQuotaReconciler(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Scheduled(fixedDelayString="${ops.agent.distributed.quota-reconcile-millis:30000}")
    @Transactional
    public void reconcile() {
        jdbc.update("""
                UPDATE agent_run
                   SET tenant_slot_acquired=0
                 WHERE tenant_slot_acquired=1
                   AND status NOT IN ('RUNNING','CANCEL_REQUESTED')
                """);
        jdbc.update("""
                UPDATE agent_tenant_runtime_limit q
                LEFT JOIN (
                    SELECT tenant_id,COUNT(*) AS active_count
                      FROM agent_run
                     WHERE status IN ('RUNNING','CANCEL_REQUESTED') AND tenant_slot_acquired=1
                     GROUP BY tenant_id
                ) active ON active.tenant_id=q.tenant_id
                   SET q.running_count=COALESCE(active.active_count,0)
                """);
    }
}
