package com.example.aiops.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentRunQueryService {

    private static final int MAX_STEPS = 200;
    private static final int MAX_MESSAGES = 200;
    private static final int MAX_EVENTS = 500;

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public AgentRunQueryService(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    /**
     * The tenant and user must come from the authenticated server-side caller context.
     * A run owned by another user (or tenant) deliberately looks the same as a missing run.
     */
    @Transactional(readOnly = true)
    public AgentRunDetailResponse getRunDetail(String runId, String tenantId, String userId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank() || userId == null || userId.isBlank()) {
            throw new SecurityException("Caller identity is missing");
        }

        List<RunRow> runs = jdbcTemplate.query("""
                SELECT run_id, agent_code, task_description, request_json, status,
                       current_step, max_steps, total_tokens, total_tool_calls,
                       cancel_requested, retry_of_run_id, attempt_no, recovery_count, deadline_at,
                       final_answer, error_code, error_message, version, created_at, started_at, completed_at, updated_at
                  FROM agent_run
                 WHERE run_id = ? AND tenant_id = ? AND user_id = ?
                """, this::mapRun, runId, tenantId, userId);

        if (runs.isEmpty()) {
            throw new AgentRunNotFoundException(runId);
        }

        RunRow run = runs.getFirst();
        BoundedResult<AgentRunStepResponse> steps = queryBounded("""
                SELECT step_id, step_no, step_type, name, tool_call_id, status, input_json, output_json,
                       error_code, error_message, started_at, completed_at, duration_ms
                  FROM agent_step
                 WHERE run_id = ?
                 ORDER BY step_no ASC
                 LIMIT ?
                """, this::mapStep, runId, MAX_STEPS);

        BoundedResult<AgentRunMessageResponse> messages = queryBounded("""
                SELECT message_id, message_no, step_id, role, content, token_count, created_at,
                       tool_call_id, tool_name, tool_calls_json, metadata_json, provider, model,
                       finish_reason, prompt_tokens, completion_tokens
                  FROM agent_message
                 WHERE run_id = ?
                 ORDER BY message_no ASC
                 LIMIT ?
                """, this::mapMessage, runId, MAX_MESSAGES);

        BoundedResult<AgentRunEventResponse> events = queryBounded("""
                SELECT event_id, event_type, event_payload, created_at
                  FROM agent_event
                 WHERE run_id = ?
                 ORDER BY event_id ASC
                 LIMIT ?
                """, this::mapEvent, runId, MAX_EVENTS);

        return new AgentRunDetailResponse(
                run.runId(), run.agentCode(), run.taskDescription(), run.request(), run.status(),
                run.currentStep(), run.maxSteps(), run.totalTokens(), run.totalToolCalls(),
                run.cancelRequested(), run.retryOfRunId(), run.attemptNo(), run.recoveryCount(),
                run.deadlineAt(), run.finalAnswer(), run.errorCode(), run.errorMessage(),
                run.version(), run.createdAt(), run.startedAt(), run.completedAt(), run.updatedAt(),
                steps.items(), steps.truncated(), messages.items(), messages.truncated(),
                events.items(), events.truncated());
    }

    private <T> BoundedResult<T> queryBounded(
            String sql, RowMapper<T> mapper, String runId, int limit) {
        List<T> rows = jdbcTemplate.query(sql, mapper, runId, limit + 1);
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = List.copyOf(rows.subList(0, limit));
        } else {
            rows = List.copyOf(rows);
        }
        return new BoundedResult<>(rows, truncated);
    }

    private RunRow mapRun(ResultSet rs, int rowNum) throws SQLException {
        return new RunRow(
                rs.getString("run_id"),
                rs.getString("agent_code"),
                rs.getString("task_description"),
                readJson(rs.getString("request_json")),
                rs.getString("status"),
                rs.getInt("current_step"),
                rs.getInt("max_steps"),
                rs.getLong("total_tokens"),
                rs.getInt("total_tool_calls"),
                rs.getBoolean("cancel_requested"),
                rs.getString("retry_of_run_id"),
                rs.getInt("attempt_no"),
                rs.getInt("recovery_count"),
                instant(rs, "deadline_at"),
                rs.getString("final_answer"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "started_at"),
                instant(rs, "completed_at"),
                instant(rs, "updated_at"));
    }

    private AgentRunStepResponse mapStep(ResultSet rs, int rowNum) throws SQLException {
        long duration = rs.getLong("duration_ms");
        Long durationMs = rs.wasNull() ? null : duration;
        return new AgentRunStepResponse(
                rs.getString("step_id"), rs.getInt("step_no"), rs.getString("step_type"),
                rs.getString("name"), rs.getString("tool_call_id"), rs.getString("status"),
                readJson(rs.getString("input_json")), readJson(rs.getString("output_json")),
                rs.getString("error_code"), rs.getString("error_message"),
                instant(rs, "started_at"), instant(rs, "completed_at"), durationMs);
    }

    private AgentRunMessageResponse mapMessage(ResultSet rs, int rowNum) throws SQLException {
        int tokenCountValue = rs.getInt("token_count");
        Integer tokenCount = rs.wasNull() ? null : tokenCountValue;
        return new AgentRunMessageResponse(
                rs.getString("message_id"), rs.getInt("message_no"), rs.getString("step_id"),
                rs.getString("role"), rs.getString("content"), tokenCount,
                instant(rs, "created_at"), rs.getString("tool_call_id"), rs.getString("tool_name"),
                readJson(rs.getString("tool_calls_json")), readJson(rs.getString("metadata_json")),
                rs.getString("provider"), rs.getString("model"), rs.getString("finish_reason"),
                nullableInt(rs, "prompt_tokens"), nullableInt(rs, "completion_tokens"));
    }

    private AgentRunEventResponse mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new AgentRunEventResponse(
                rs.getLong("event_id"), rs.getString("event_type"),
                readJson(rs.getString("event_payload")), instant(rs, "created_at"));
    }

    private JsonNode readJson(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Stored Agent JSON payload is invalid", ex);
        }
    }

    private Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private record RunRow(
            String runId, String agentCode, String taskDescription, JsonNode request, String status,
            int currentStep, int maxSteps, long totalTokens, int totalToolCalls, boolean cancelRequested,
            String retryOfRunId, int attemptNo, int recoveryCount, Instant deadlineAt, String finalAnswer, String errorCode, String errorMessage, long version,
            Instant createdAt, Instant startedAt, Instant completedAt, Instant updatedAt) {
    }

    private record BoundedResult<T>(List<T> items, boolean truncated) {
    }
}
