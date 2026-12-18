package com.example.aiops.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owns durable Run lifecycle transitions. Every transition and its event are committed
 * in one local database transaction; this service never performs external calls.
 */
@Service
public class AgentRunLifecycleService {
    private final JdbcTemplate jdbc;

    public AgentRunLifecycleService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public boolean requestCancel(String runId, String tenantId, String userId) {
        if (blank(tenantId) || blank(userId)) throw new SecurityException("Caller identity is missing");
        List<String> states = jdbc.query(
                "SELECT status FROM agent_run WHERE run_id=? AND tenant_id=? AND user_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId, tenantId, userId);
        if (states.isEmpty()) throw new AgentRunNotFoundException(runId);
        AgentRunStatus current = AgentRunStatus.valueOf(states.getFirst());
        if (current.terminal()) return false;
        if (current == AgentRunStatus.CANCEL_REQUESTED) return true;
        current.requireTransitionTo(AgentRunStatus.CANCEL_REQUESTED);
        int changed = jdbc.update("""
                UPDATE agent_run SET status='CANCEL_REQUESTED', cancel_requested=1,
                       version=version+1
                 WHERE run_id=? AND status=? AND version=(SELECT v FROM
                       (SELECT version AS v FROM agent_run WHERE run_id=?) locked)
                """, runId, current.name(), runId);
        if (changed == 1) appendEvent(runId, "RUN_CANCEL_REQUESTED", Map.of());
        return changed == 1;
    }

    /** Called only at safe points before/after LLM and Tool calls. */
    @Transactional
    public void checkpoint(String runId, Instant deadline) {
        List<String> rows = jdbc.query(
                "SELECT status FROM agent_run WHERE run_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId);
        if (rows.isEmpty()) throw new IllegalStateException("Agent run not found: " + runId);
        AgentRunStatus status = AgentRunStatus.valueOf(rows.getFirst());
        if (status == AgentRunStatus.CANCEL_REQUESTED) {
            transitionLocked(runId, status, AgentRunStatus.CANCELLED, "RUN_CANCELLED", Map.of());
            throw new RunCancelledException(runId);
        }
        if (status == AgentRunStatus.TIMED_OUT) throw new RunTimedOutException(runId);
        if (status != AgentRunStatus.RUNNING) {
            throw new IllegalStateException("Agent run is not executable: " + status);
        }
        if (!Instant.now().isBefore(deadline)) {
            transitionLocked(runId, status, AgentRunStatus.TIMED_OUT, "RUN_TIMED_OUT",
                    Map.of("deadline", deadline.toString()));
            throw new RunTimedOutException(runId);
        }
    }

    @Transactional
    public int recoverAbandonedRuns() {
        List<String> runIds = jdbc.query(
                "SELECT run_id FROM agent_run WHERE status IN ('RUNNING','CANCEL_REQUESTED') FOR UPDATE",
                (rs, n) -> rs.getString(1));
        for (String runId : runIds) {
            jdbc.update("""
                    UPDATE agent_step SET status='FAILED', error_code='PROCESS_RESTARTED',
                           error_message='Execution interrupted by process restart',
                           completed_at=CURRENT_TIMESTAMP(6),
                           duration_ms=TIMESTAMPDIFF(MICROSECOND, started_at, CURRENT_TIMESTAMP(6)) DIV 1000
                     WHERE run_id=? AND status='RUNNING'
                    """, runId);
            jdbc.update("""
                    UPDATE agent_run SET status='FAILED', error_code='PROCESS_RESTARTED',
                           error_message='Run interrupted by process restart',
                           completed_at=CURRENT_TIMESTAMP(6), version=version+1
                     WHERE run_id=? AND status IN ('RUNNING','CANCEL_REQUESTED')
                    """, runId);
            appendEvent(runId, "RUN_RECOVERY_FAILED", Map.of(
                    "reason", "PROCESS_RESTARTED",
                    "policy", "conservative_no_replay"));
        }
        return runIds.size();
    }

    @Transactional
    public void markFailed(String runId, String errorCode, String safeMessage) {
        List<String> rows = jdbc.query(
                "SELECT status FROM agent_run WHERE run_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId);
        if (rows.isEmpty()) return;
        AgentRunStatus current = AgentRunStatus.valueOf(rows.getFirst());
        if (current.terminal()) return;
        current.requireTransitionTo(AgentRunStatus.FAILED);
        int changed = jdbc.update("""
                UPDATE agent_run SET status='FAILED', error_code=?, error_message=?,
                       completed_at=CURRENT_TIMESTAMP(6), version=version+1
                 WHERE run_id=? AND status=?
                """, errorCode, safeMessage, runId, current.name());
        if (changed == 1) appendEvent(runId, "RUN_FAILED", Map.of("errorCode", errorCode));
    }

    private void transitionLocked(String runId, AgentRunStatus from, AgentRunStatus to,
                                  String event, Object payload) {
        from.requireTransitionTo(to);
        int changed = jdbc.update("""
                UPDATE agent_run SET status=?, cancel_requested=?, completed_at=CURRENT_TIMESTAMP(6),
                       version=version+1
                 WHERE run_id=? AND status=?
                """, to.name(), to == AgentRunStatus.CANCELLED, runId, from.name());
        if (changed != 1) throw new IllegalStateException("Concurrent Run state transition");
        appendEvent(runId, event, payload);
    }

    private void appendEvent(String runId, String type, Object payload) {
        try {
            String json = new tools.jackson.databind.json.JsonMapper().writeValueAsString(payload);
            jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,?,CAST(? AS JSON))",
                    runId, type, json);
        } catch (tools.jackson.core.JacksonException ex) {
            throw new IllegalArgumentException("Cannot serialize lifecycle event", ex);
        }
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }
}
