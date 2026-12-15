package com.example.aiops.persistence;

import com.example.aiops.context.ToolExecutionContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional persistence boundary for one synchronous Agent run.
 * External LLM/tool calls are deliberately executed outside these transactions.
 */
@Service
public class AgentRunPersistenceService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public AgentRunPersistenceService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void createRun(String runId, ToolExecutionContext context, String taskDescription,
                         Object request) {
        jdbcTemplate.update("""
                INSERT INTO agent_run
                    (run_id, tenant_id, user_id, agent_code, task_description, request_json,
                     status, started_at)
                VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), 'RUNNING', CURRENT_TIMESTAMP(6))
                """,
                runId, context.tenantId(), context.userId(), "ops-diagnosis",
                taskDescription, toJson(request));
        appendEvent(runId, "RUN_CREATED", Map.of("agentCode", "ops-diagnosis"));
        appendMessage(runId, null, "USER", taskDescription);
        appendEvent(runId, "RUN_STARTED", Map.of());
    }

    @Transactional
    public StepRef startStep(String runId, String stepType, String name, Object input) {
        Integer nextStepNo = jdbcTemplate.queryForObject(
                "SELECT next_step_no FROM agent_run WHERE run_id = ? FOR UPDATE",
                Integer.class, runId);
        if (nextStepNo == null) {
            throw new IllegalStateException("Agent run not found: " + runId);
        }
        jdbcTemplate.update("""
                UPDATE agent_run
                   SET next_step_no = next_step_no + 1,
                       current_step = ?,
                       total_tool_calls = total_tool_calls + ?,
                       version = version + 1
                 WHERE run_id = ?
                """, nextStepNo, "TOOL".equals(stepType) ? 1 : 0, runId);

        String stepId = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO agent_step
                    (step_id, run_id, step_no, step_type, name, status, input_json)
                VALUES (?, ?, ?, ?, ?, 'RUNNING', CAST(? AS JSON))
                """, stepId, runId, nextStepNo, stepType, name, toJson(input));
        appendEvent(runId, "STEP_STARTED",
                Map.of("stepId", stepId, "stepNo", nextStepNo, "stepType", stepType, "name", name));
        return new StepRef(stepId, runId, nextStepNo);
    }

    @Transactional
    public void completeStep(StepRef step, Object output) {
        int updated = jdbcTemplate.update("""
                UPDATE agent_step
                   SET status = 'SUCCEEDED',
                       output_json = CAST(? AS JSON),
                       completed_at = CURRENT_TIMESTAMP(6),
                       duration_ms = TIMESTAMPDIFF(MICROSECOND, started_at, CURRENT_TIMESTAMP(6)) DIV 1000
                 WHERE step_id = ? AND run_id = ? AND status = 'RUNNING'
                """, toJson(output), step.stepId(), step.runId());
        if (updated != 1) {
            throw new IllegalStateException("Step is not RUNNING or does not exist: " + step.stepId());
        }
        appendEvent(step.runId(), "STEP_SUCCEEDED",
                Map.of("stepId", step.stepId(), "stepNo", step.stepNo()));
    }

    @Transactional
    public void failStep(StepRef step, String errorCode, String safeMessage) {
        int updated = jdbcTemplate.update("""
                UPDATE agent_step
                   SET status = 'FAILED', error_code = ?, error_message = ?,
                       completed_at = CURRENT_TIMESTAMP(6),
                       duration_ms = TIMESTAMPDIFF(MICROSECOND, started_at, CURRENT_TIMESTAMP(6)) DIV 1000
                 WHERE step_id = ? AND run_id = ? AND status = 'RUNNING'
                """, errorCode, safeMessage, step.stepId(), step.runId());
        if (updated == 1) {
            appendEvent(step.runId(), "STEP_FAILED",
                    Map.of("stepId", step.stepId(), "stepNo", step.stepNo(), "errorCode", errorCode));
        }
    }

    @Transactional
    public void completeRun(String runId, String answer) {
        int updated = jdbcTemplate.update("""
                UPDATE agent_run
                   SET status = 'SUCCEEDED', final_answer = ?, completed_at = CURRENT_TIMESTAMP(6),
                       version = version + 1
                 WHERE run_id = ? AND status = 'RUNNING'
                """, answer, runId);
        if (updated != 1) {
            throw new IllegalStateException("Agent run is not RUNNING: " + runId);
        }
        appendMessage(runId, null, "ASSISTANT", answer);
        appendEvent(runId, "RUN_SUCCEEDED", Map.of());
    }

    @Transactional
    public void failRun(String runId, String errorCode, String safeMessage) {
        int updated = jdbcTemplate.update("""
                UPDATE agent_run
                   SET status = 'FAILED', error_code = ?, error_message = ?,
                       completed_at = CURRENT_TIMESTAMP(6), version = version + 1
                 WHERE run_id = ? AND status = 'RUNNING'
                """, errorCode, safeMessage, runId);
        if (updated == 1) {
            appendEvent(runId, "RUN_FAILED", Map.of("errorCode", errorCode));
        }
    }

    private void appendMessage(String runId, String stepId, String role, String content) {
        Integer messageNo = jdbcTemplate.queryForObject(
                "SELECT next_message_no FROM agent_run WHERE run_id = ? FOR UPDATE",
                Integer.class, runId);
        if (messageNo == null) {
            throw new IllegalStateException("Agent run not found: " + runId);
        }
        jdbcTemplate.update("UPDATE agent_run SET next_message_no = next_message_no + 1 WHERE run_id = ?",
                runId);
        jdbcTemplate.update("""
                INSERT INTO agent_message (message_id, run_id, message_no, step_id, role, content)
                VALUES (?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), runId, messageNo, stepId, role, content);
    }

    private void appendEvent(String runId, String eventType, Object payload) {
        jdbcTemplate.update("""
                INSERT INTO agent_event (run_id, event_type, event_payload)
                VALUES (?, ?, CAST(? AS JSON))
                """, runId, eventType, toJson(payload));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Cannot serialize Agent persistence payload", ex);
        }
    }

    public record StepRef(String stepId, String runId, int stepNo) {
    }
}
