package com.example.aiops.distributed;

import com.example.aiops.context.ToolExecutionContext;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentRunSubmitService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    public AgentRunSubmitService(JdbcTemplate jdbc, JsonMapper json) { this.jdbc=jdbc; this.json=json; }

    @Transactional
    public String submit(ToolExecutionContext context, String serviceName, String question,
                         int lookbackMinutes, Instant deadline) {
        String runId=UUID.randomUUID().toString();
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
                    INSERT INTO agent_event(run_id,event_type,event_payload)
                    VALUES(?,'RUN_QUEUED',JSON_OBJECT('dispatch','outbox'))
                    """,runId);
            jdbc.update("""
                    INSERT INTO agent_outbox(outbox_id,aggregate_id,event_type,payload)
                    VALUES(?,?, 'AGENT_RUN_QUEUED', JSON_OBJECT('runId',?))
                    """,UUID.randomUUID().toString(),runId,runId);
            return runId;
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Cannot serialize queued Agent request",ex);
        }
    }
}
