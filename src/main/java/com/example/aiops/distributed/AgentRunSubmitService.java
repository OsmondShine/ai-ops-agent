package com.example.aiops.distributed;

import com.example.aiops.context.ToolExecutionContext;
import java.time.Instant;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentRunSubmitService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final int defaultTenantConcurrency;
    private final int maxQueuedPerTenant;
    private final int maxQueuedGlobal;
    public AgentRunSubmitService(JdbcTemplate jdbc, JsonMapper json,
            @Value("${ops.agent.distributed.default-tenant-concurrency:2}") int defaultTenantConcurrency,
            @Value("${ops.agent.distributed.max-queued-per-tenant:100}") int maxQueuedPerTenant,
            @Value("${ops.agent.distributed.max-queued-global:5000}") int maxQueuedGlobal) {
        this.jdbc=jdbc; this.json=json;
        this.defaultTenantConcurrency=Math.max(1,defaultTenantConcurrency);
        this.maxQueuedPerTenant=Math.max(1,maxQueuedPerTenant);
        this.maxQueuedGlobal=Math.max(1,maxQueuedGlobal);
    }

    @Transactional
    public Submission submit(ToolExecutionContext context, String serviceName, String question,
                         int lookbackMinutes, Instant deadline, String idempotencyKey) {
        String runId=UUID.randomUUID().toString();
        String fingerprint=hash(serviceName,question,lookbackMinutes,context.environment());
        if(idempotencyKey!=null&&!idempotencyKey.isBlank()){
            if(idempotencyKey.length()>128)throw new IllegalArgumentException("Idempotency-Key must contain 1-128 characters");
            jdbc.update("""
                    INSERT INTO agent_request_idempotency(tenant_id,user_id,idempotency_key,request_hash,run_id)
                    VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE idempotency_key=VALUES(idempotency_key)
                    """,context.tenantId(),context.userId(),idempotencyKey,fingerprint,runId);
            List<Submission> existing=jdbc.query("""
                    SELECT run_id,request_hash FROM agent_request_idempotency
                     WHERE tenant_id=? AND user_id=? AND idempotency_key=? FOR UPDATE
                    """,(rs,n)->new Submission(rs.getString("run_id"),fingerprint.equals(rs.getString("request_hash")),false),
                    context.tenantId(),context.userId(),idempotencyKey);
            if(existing.isEmpty())throw new IllegalStateException("Idempotency reservation failed");
            if(!existing.getFirst().sameRequest())throw new com.example.aiops.persistence.AgentRunConflictException(
                    "Idempotency-Key was already used with a different request");
            if(!existing.getFirst().runId().equals(runId))return new Submission(existing.getFirst().runId(),true,true);
        }
        enforceQueueCapacity(context.tenantId());
        Map<String,Object> request=Map.of("serviceName",serviceName,"question",question,
                "lookbackMinutes",lookbackMinutes,"environment",context.environment());
        try {
            jdbc.update("""
                    INSERT INTO agent_run(run_id,tenant_id,user_id,agent_code,task_description,request_json,
                        execution_context_json,status,deadline_at)
                    VALUES(?,?,?,'ops-diagnosis',?,CAST(? AS JSON),CAST(? AS JSON),'QUEUED',?)
                    """,runId,context.tenantId(),context.userId(),question,
                    json.writeValueAsString(request),json.writeValueAsString(context.toMap()),Timestamp.from(deadline));
            jdbc.update("""
                    INSERT INTO agent_message(message_id,run_id,message_no,role,content,token_count)
                    VALUES(?,?,1,'USER',?,0)
                    """,UUID.randomUUID().toString(),runId,question);
            jdbc.update("UPDATE agent_run SET next_message_no=2 WHERE run_id=?",runId);
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_CREATED',JSON_OBJECT('agentCode','ops-diagnosis','dispatch','outbox'))
                    """,runId);
            jdbc.update("""
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_QUEUED',JSON_OBJECT('dispatch','outbox'))
                    """,runId);
            jdbc.update("""
                    INSERT INTO agent_outbox(outbox_id,aggregate_id,event_type,payload)
                    VALUES(?,?, 'AGENT_RUN_QUEUED', JSON_OBJECT('runId',?))
                    """,UUID.randomUUID().toString(),runId,runId);
            return new Submission(runId,true,false);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Cannot serialize queued Agent request",ex);
        }
    }

    private void enforceQueueCapacity(String tenantId) {
        jdbc.update("""
                INSERT INTO agent_tenant_runtime_limit(tenant_id,max_running,max_queued)
                VALUES(?,?,?) ON DUPLICATE KEY UPDATE max_running=VALUES(max_running),max_queued=VALUES(max_queued)
                """,tenantId,defaultTenantConcurrency,maxQueuedPerTenant);
        Integer maxAllowed=jdbc.queryForObject("SELECT max_queued FROM agent_tenant_runtime_limit WHERE tenant_id=? FOR UPDATE",Integer.class,tenantId);
        Integer tenantQueued=jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_run WHERE tenant_id=? AND status IN ('QUEUED','RETRY_WAIT')
                """,Integer.class,tenantId);
        jdbc.update("INSERT INTO agent_global_runtime_limit(singleton_id,max_queued) VALUES(1,?) ON DUPLICATE KEY UPDATE max_queued=VALUES(max_queued)",maxQueuedGlobal);
        Integer globalMaxAllowed=jdbc.queryForObject("SELECT max_queued FROM agent_global_runtime_limit WHERE singleton_id=1 FOR UPDATE",Integer.class);
        Integer globalQueued=jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_run WHERE status IN ('QUEUED','RETRY_WAIT')
                """,Integer.class);
        if(tenantQueued!=null && tenantQueued>=maxAllowed)
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Tenant task queue is full");
        if(globalQueued!=null && globalQueued>=globalMaxAllowed)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Agent task queue is full");
    }

    private String hash(String service,String question,int lookback,String environment) {
        String canonical=service.length()+":"+service+question.length()+":"+question+lookback+":"+environment.length()+":"+environment;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable",ex); }
    }
    public record Submission(String runId,boolean sameRequest,boolean replay) {}
}
