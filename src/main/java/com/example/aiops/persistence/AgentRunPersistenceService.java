package com.example.aiops.persistence;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.distributed.WorkerLeaseContext;
import java.util.Map;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional persistence boundary for one synchronous Agent run.
 * External LLM/tool calls are deliberately executed outside these transactions.
 */
@Service
public class AgentRunPersistenceService {

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public AgentRunPersistenceService(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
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
    public void createRunWithDeadline(String runId, ToolExecutionContext context, String taskDescription,
                                      Object request, Instant deadline) {
        createRun(runId, context, taskDescription, request);
        setRunDeadline(runId, deadline);
    }

    /**
     * Atomically reserves a caller-scoped idempotency key, creates the Run and persists its deadline.
     */
    @Transactional
    public RunSubmission createRunIdempotent(String runId, ToolExecutionContext context,
            String taskDescription, Object request, String idempotencyKey, String requestHash, Instant deadline) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("Idempotency-Key must contain 1-128 characters");
        }
        jdbcTemplate.update("""
                INSERT INTO agent_request_idempotency
                    (tenant_id, user_id, idempotency_key, request_hash, run_id)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE idempotency_key=VALUES(idempotency_key)
                """, context.tenantId(), context.userId(), idempotencyKey, requestHash, runId);
        List<RunSubmission> rows = jdbcTemplate.query("""
                SELECT run_id, request_hash FROM agent_request_idempotency
                 WHERE tenant_id=? AND user_id=? AND idempotency_key=?
                """, (rs, n) -> new RunSubmission(rs.getString("run_id"),
                        requestHash.equals(rs.getString("request_hash"))),
                context.tenantId(), context.userId(), idempotencyKey);
        if (rows.isEmpty()) throw new IllegalStateException("Idempotency reservation failed");
        RunSubmission existing = rows.getFirst();
        if (!existing.sameRequest()) {
            throw new AgentRunConflictException("Idempotency-Key was already used with a different request");
        }
        if (!existing.runId().equals(runId)) return existing;
        createRun(runId, context, taskDescription, request);
        setRunDeadline(runId, deadline);
        return existing;
    }

    public record RunSubmission(String runId, boolean sameRequest) {}

    @Transactional
    public void updateIdempotentRun(String tenantId, String userId, String idempotencyKey, String runId) {
        int changed = jdbcTemplate.update("""
                UPDATE agent_request_idempotency SET run_id=?
                 WHERE tenant_id=? AND user_id=? AND idempotency_key=?
                """, runId, tenantId, userId, idempotencyKey);
        if (changed != 1) throw new AgentRunConflictException("Idempotency reservation was lost");
    }

    @Transactional
    public void setRunDeadline(String runId, Instant deadline) {
        int changed = jdbcTemplate.update("""
                UPDATE agent_run SET deadline_at=?, version=version+1
                 WHERE run_id=? AND status='RUNNING'
                """, Timestamp.from(deadline), runId);
        if (changed != 1) throw new IllegalStateException("Agent run is not RUNNING: " + runId);
        appendEvent(runId, "RUN_DEADLINE_SET", Map.of("deadline", deadline.toString()));
    }

    @Transactional
    public StepRef startStep(String runId, String stepType, String name, Object input) {
        return startStep(runId, stepType, name, input, null);
    }

    @Transactional
    public StepRef startStep(String runId, String stepType, String name, Object input, String toolCallId) {
        assertWorkerFence(runId);
        List<RunStepCounter> counters = jdbcTemplate.query("""
                SELECT status, next_step_no FROM agent_run WHERE run_id=? FOR UPDATE
                """, (rs, n) -> new RunStepCounter(rs.getString("status"), rs.getInt("next_step_no")), runId);
        if (counters.isEmpty()) throw new IllegalStateException("Agent run not found: " + runId);
        if (!"RUNNING".equals(counters.getFirst().status())) {
            throw new AgentRunConflictException("Cannot start a Step while Run is " + counters.getFirst().status());
        }
        int nextStepNo = counters.getFirst().nextStepNo();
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
                    (step_id, run_id, step_no, step_type, name, tool_call_id, status, input_json)
                VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', CAST(? AS JSON))
                """, stepId, runId, nextStepNo, stepType, name, toolCallId, toJson(input));
        appendEvent(runId, "STEP_STARTED",
                Map.of("stepId", stepId, "stepNo", nextStepNo, "stepType", stepType, "name", name));
        return new StepRef(stepId, runId, nextStepNo);
    }

    @Transactional
    public void completeStep(StepRef step, Object output) {
        assertWorkerFence(step.runId());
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
        assertWorkerFence(step.runId());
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

    @Transactional(noRollbackFor = {RunCancelledException.class, RunTimedOutException.class})
    public void completeRun(String runId, String answer) {
        assertWorkerFence(runId);
        List<RunLifecycleRow> rows = jdbcTemplate.query("""
                SELECT status, deadline_at FROM agent_run WHERE run_id=? FOR UPDATE
                """, (rs, n) -> new RunLifecycleRow(rs.getString("status"),
                rs.getTimestamp("deadline_at") == null ? null : rs.getTimestamp("deadline_at").toInstant()), runId);
        if (rows.isEmpty()) throw new IllegalStateException("Agent run not found: " + runId);
        RunLifecycleRow row = rows.getFirst();
        if ("CANCEL_REQUESTED".equals(row.status())) {
            AgentRunStatus.CANCEL_REQUESTED.requireTransitionTo(AgentRunStatus.CANCELLED);
            jdbcTemplate.update("""
                    UPDATE agent_run SET status='CANCELLED', cancel_requested=1,
                           completed_at=CURRENT_TIMESTAMP(6), version=version+1
                     WHERE run_id=? AND status='CANCEL_REQUESTED'
                    """, runId);
            appendEvent(runId, "RUN_CANCELLED", Map.of("reason", "cancel_requested_before_completion"));
            throw new RunCancelledException(runId);
        }
        if (!"RUNNING".equals(row.status())) {
            throw new AgentRunConflictException("Run cannot complete from state " + row.status());
        }
        if (row.deadlineAt() != null && !Instant.now().isBefore(row.deadlineAt())) {
            AgentRunStatus.RUNNING.requireTransitionTo(AgentRunStatus.TIMED_OUT);
            jdbcTemplate.update("""
                    UPDATE agent_run SET status='TIMED_OUT', completed_at=CURRENT_TIMESTAMP(6),
                           error_code='RUN_DEADLINE_EXCEEDED', error_message='Run exceeded its deadline',
                           version=version+1 WHERE run_id=? AND status='RUNNING'
                    """, runId);
            appendEvent(runId, "RUN_TIMED_OUT", Map.of("deadline", row.deadlineAt().toString()));
            throw new RunTimedOutException(runId);
        }
        AgentRunStatus.RUNNING.requireTransitionTo(AgentRunStatus.SUCCEEDED);
        int updated = jdbcTemplate.update("""
                UPDATE agent_run
                   SET status='SUCCEEDED', final_answer=?, completed_at=CURRENT_TIMESTAMP(6),
                       version=version+1
                 WHERE run_id=? AND status='RUNNING'
                """, answer, runId);
        if (updated != 1) throw new AgentRunConflictException("Concurrent Run completion rejected");
        appendMessage(runId, null, "ASSISTANT", answer);
        appendEvent(runId, "RUN_SUCCEEDED", Map.of());
    }

    @Transactional
    public void failRun(String runId, String errorCode, String safeMessage) {
        assertWorkerFence(runId);
        List<RunLifecycleRow> rows = jdbcTemplate.query("""
                SELECT status, deadline_at FROM agent_run WHERE run_id=? FOR UPDATE
                """, (rs, n) -> new RunLifecycleRow(rs.getString("status"),
                rs.getTimestamp("deadline_at") == null ? null : rs.getTimestamp("deadline_at").toInstant()), runId);
        if (rows.isEmpty()) return;
        RunLifecycleRow row = rows.getFirst();
        if ("SUCCEEDED".equals(row.status()) || "FAILED".equals(row.status())
                || "CANCELLED".equals(row.status()) || "TIMED_OUT".equals(row.status())) return;

        String target;
        String event;
        String finalCode = errorCode;
        String finalMessage = safeMessage;
        if ("CANCEL_REQUESTED".equals(row.status())) {
            AgentRunStatus.CANCEL_REQUESTED.requireTransitionTo(AgentRunStatus.CANCELLED);
            target = "CANCELLED";
            event = "RUN_CANCELLED";
            finalCode = null;
            finalMessage = null;
        } else if (row.deadlineAt() != null && !Instant.now().isBefore(row.deadlineAt())) {
            AgentRunStatus.RUNNING.requireTransitionTo(AgentRunStatus.TIMED_OUT);
            target = "TIMED_OUT";
            event = "RUN_TIMED_OUT";
            finalCode = "RUN_DEADLINE_EXCEEDED";
            finalMessage = "Run exceeded its deadline";
        } else if ("RUNNING".equals(row.status())) {
            AgentRunStatus.RUNNING.requireTransitionTo(AgentRunStatus.FAILED);
            target = "FAILED";
            event = "RUN_FAILED";
        } else {
            return;
        }
        int updated = jdbcTemplate.update("""
                UPDATE agent_run SET status=?, error_code=?, error_message=?,
                       completed_at=CURRENT_TIMESTAMP(6), version=version+1
                 WHERE run_id=? AND status=?
                """, target, finalCode, finalMessage, runId, row.status());
        if (updated == 1) appendEvent(runId, event,
                target.equals("FAILED") ? Map.of("errorCode", errorCode) : Map.of("reason", target));
    }

    @Transactional
    public void appendAssistantMessage(String runId, String content, Object toolCalls,
                                       String provider, String model, String finishReason,
                                       Integer promptTokens, Integer completionTokens,
                                       int totalTokens, boolean tokenUsageEstimated) {
        assertWorkerFence(runId);
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("tokenUsageEstimated", tokenUsageEstimated);
        metadata.put("iterationProtocol", "user-controlled");
        int updated = jdbcTemplate.update("""
                UPDATE agent_run SET total_tokens = total_tokens + ?, version = version + 1
                 WHERE run_id = ? AND status = 'RUNNING'
                """, totalTokens, runId);
        if (updated != 1) throw new IllegalStateException("Agent run is not RUNNING: " + runId);
        appendMessage(runId, null, "ASSISTANT", content == null ? "" : content,
                null, null, toolCalls, metadata, provider, model, finishReason, promptTokens, completionTokens);
        int count = toolCalls instanceof java.util.Collection<?> c ? c.size() : 0;
        appendEvent(runId, "LLM_RESPONSE_RECORDED", Map.of(
                "toolCallCount", count, "totalTokens", totalTokens,
                "tokenUsageEstimated", tokenUsageEstimated));
    }

    @Transactional
    public void appendToolMessage(String runId, String toolCallId, String toolName, String content) {
        assertWorkerFence(runId);
        appendMessage(runId, null, "TOOL", content, toolCallId, toolName,
                List.of(), Map.of("sanitized", true), null, null, null, null, null);
        appendEvent(runId, "TOOL_RESULT_RECORDED",
                Map.of("toolCallId", toolCallId, "toolName", toolName));
    }

    private void appendMessage(String runId, String stepId, String role, String content) {
        appendMessage(runId, stepId, role, content, null, null,
                List.of(), Map.of(), null, null, null, null, null);
    }

    private void appendMessage(String runId, String stepId, String role, String content,
                               String toolCallId, String toolName, Object toolCalls, Object metadata,
                               String provider, String model, String finishReason,
                               Integer promptTokens, Integer completionTokens) {
        Integer messageNo = jdbcTemplate.queryForObject(
                "SELECT next_message_no FROM agent_run WHERE run_id = ? FOR UPDATE",
                Integer.class, runId);
        if (messageNo == null) throw new IllegalStateException("Agent run not found: " + runId);
        jdbcTemplate.update("UPDATE agent_run SET next_message_no = next_message_no + 1 WHERE run_id = ?", runId);
        jdbcTemplate.update("""
                INSERT INTO agent_message
                    (message_id, run_id, message_no, step_id, role, content, tool_call_id, tool_name,
                     tool_calls_json, metadata_json, provider, model, finish_reason,
                     prompt_tokens, completion_tokens, token_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON), CAST(? AS JSON), ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID().toString(), runId, messageNo, stepId, role, content,
                toolCallId, toolName, toJson(toolCalls), toJson(metadata), provider, model,
                finishReason, promptTokens, completionTokens,
                (promptTokens == null ? 0 : promptTokens) + (completionTokens == null ? 0 : completionTokens));
    }

    private void appendEvent(String runId, String eventType, Object payload) {
        jdbcTemplate.update("""
                INSERT INTO agent_event (run_id, event_type, event_payload)
                VALUES (?, ?, CAST(? AS JSON))
                """, runId, eventType, toJson(payload));
    }


    private void assertWorkerFence(String runId) {
        WorkerLeaseContext.Lease lease = WorkerLeaseContext.current();
        if (lease == null || !lease.runId().equals(runId)) return;
        Integer owned = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM agent_run
                 WHERE run_id=? AND status='RUNNING' AND lease_owner=? AND fencing_token=?
                   AND lease_until>CURRENT_TIMESTAMP(6)
                """, Integer.class, runId, lease.owner(), lease.fencingToken());
        if (owned == null || owned != 1) {
            throw new AgentRunConflictException("Stale Worker fencing token rejected for Run " + runId);
        }
    }

    private String toJson(Object value) {
        try {
            return jsonMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Cannot serialize Agent persistence payload", ex);
        }
    }

    private record RunLifecycleRow(String status, Instant deadlineAt) {}

    private record RunStepCounter(String status, int nextStepNo) {}

    public record StepRef(String stepId, String runId, int stepNo) {
    }
}
