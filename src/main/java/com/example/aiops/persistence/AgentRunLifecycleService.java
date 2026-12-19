package com.example.aiops.persistence;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.distributed.WorkerLeaseContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentRunLifecycleService {
    private final JdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final AgentRunPersistenceService persistence;

    public AgentRunLifecycleService(JdbcTemplate jdbc, JsonMapper jsonMapper,
                                     AgentRunPersistenceService persistence) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.persistence = persistence;
    }

    @Transactional
    public boolean requestCancel(String runId, String tenantId, String userId) {
        if (blank(tenantId) || blank(userId)) throw new SecurityException("Caller identity is missing");
        List<String> states = jdbc.query(
                "SELECT status FROM agent_run WHERE run_id=? AND tenant_id=? AND user_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId, tenantId, userId);
        if (states.isEmpty()) throw new AgentRunNotFoundException(runId);
        AgentRunStatus current = AgentRunStatus.valueOf(states.getFirst());
        if (current.terminal() || current == AgentRunStatus.FAILED || current == AgentRunStatus.TIMED_OUT) return false;
        if (current == AgentRunStatus.CANCEL_REQUESTED) return true;
        AgentRunStatus target = current == AgentRunStatus.PENDING || current == AgentRunStatus.QUEUED
                || current == AgentRunStatus.RETRY_WAIT || current == AgentRunStatus.WAITING_APPROVAL
                ? AgentRunStatus.CANCELLED : AgentRunStatus.CANCEL_REQUESTED;
        current.requireTransitionTo(target);
        int changed = jdbc.update("""
                UPDATE agent_run SET status=?, cancel_requested=1,
                       completed_at=CASE WHEN ?='CANCELLED' THEN CURRENT_TIMESTAMP(6) ELSE completed_at END,
                       version=version+1
                 WHERE run_id=? AND status=?
                """, target.name(), target.name(), runId, current.name());
        if (changed == 1 && current == AgentRunStatus.WAITING_APPROVAL) {
            jdbc.update("UPDATE agent_approval_request SET status='REVOKED' WHERE run_id=? AND status='PENDING'", runId);
            jdbc.update("""
                    INSERT INTO agent_security_audit(tenant_id,actor_user_id,action,resource_id,details_json)
                    VALUES(?,?, 'APPROVAL_REVOKED', ?, JSON_OBJECT('reason','run_cancelled'))
                    """, tenantId, userId, runId);
        }
        if (changed == 1) appendEvent(runId,
                target == AgentRunStatus.CANCELLED ? "RUN_CANCELLED" : "RUN_CANCEL_REQUESTED", Map.of());
        return changed == 1;
    }

    @Transactional(noRollbackFor = {RunCancelledException.class, RunTimedOutException.class})
    public void checkpoint(String runId, Instant deadline) {
        List<RunCheckpoint> rows = jdbc.query("""
                SELECT status, deadline_at, lease_owner, fencing_token, lease_until FROM agent_run WHERE run_id=? FOR UPDATE
                """, (rs, n) -> new RunCheckpoint(rs.getString("status"),
                rs.getTimestamp("deadline_at") == null ? null : rs.getTimestamp("deadline_at").toInstant(),
                rs.getString("lease_owner"), rs.getLong("fencing_token"),
                rs.getTimestamp("lease_until") == null ? null : rs.getTimestamp("lease_until").toInstant()), runId);
        if (rows.isEmpty()) throw new IllegalStateException("Agent run not found: " + runId);
        RunCheckpoint row = rows.getFirst();
        WorkerLeaseContext.Lease lease = WorkerLeaseContext.current();
        if (lease != null && lease.runId().equals(runId)
                && (!lease.owner().equals(row.leaseOwner())
                || lease.fencingToken() != row.fencingToken()
                || row.leaseUntil() == null || !Instant.now().isBefore(row.leaseUntil()))) {
            throw new AgentRunConflictException("Worker lease lost; stale fencing token rejected");
        }
        AgentRunStatus status = AgentRunStatus.valueOf(row.status());
        Instant effectiveDeadline = row.deadlineAt() == null ? deadline : row.deadlineAt();
        if (status == AgentRunStatus.CANCEL_REQUESTED) {
            transitionLocked(runId, status, AgentRunStatus.CANCELLED, "RUN_CANCELLED", Map.of());
            throw new RunCancelledException(runId);
        }
        if (status == AgentRunStatus.TIMED_OUT) throw new RunTimedOutException(runId);
        if (status != AgentRunStatus.RUNNING) {
            throw new IllegalStateException("Agent run is not executable: " + status);
        }
        if (!Instant.now().isBefore(effectiveDeadline)) {
            transitionLocked(runId, status, AgentRunStatus.TIMED_OUT, "RUN_TIMED_OUT",
                    Map.of("deadline", effectiveDeadline.toString()));
            throw new RunTimedOutException(runId);
        }
    }


    @Transactional
    public void scheduleRetryWait(String runId, long delayMillis) {
        if (delayMillis < 0) throw new IllegalArgumentException("Retry delay must be non-negative");
        List<String> states = jdbc.query("SELECT status FROM agent_run WHERE run_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId);
        if (states.isEmpty()) throw new AgentRunNotFoundException(runId);
        AgentRunStatus current = AgentRunStatus.valueOf(states.getFirst());
        if (current == AgentRunStatus.CANCELLED) throw new RunCancelledException(runId);
        current.requireTransitionTo(AgentRunStatus.RETRY_WAIT);
        int changed = jdbc.update("""
                UPDATE agent_run SET status='RETRY_WAIT',
                       retry_at=TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)),
                       version=version+1
                 WHERE run_id=? AND status=?
                """, delayMillis * 1000L, runId, current.name());
        if (changed != 1) throw new AgentRunConflictException("Run changed before retry scheduling");
        appendEvent(runId, "RUN_RETRY_WAIT", Map.of("delayMillis", delayMillis));
    }

    @Transactional(noRollbackFor = RunCancelledException.class)
    public void completeRetryWait(String runId) {
        List<String> states = jdbc.query("SELECT status FROM agent_run WHERE run_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), runId);
        if (states.isEmpty()) throw new AgentRunNotFoundException(runId);
        if ("CANCELLED".equals(states.getFirst())) throw new RunCancelledException(runId);
        if ("FAILED".equals(states.getFirst()) || "TIMED_OUT".equals(states.getFirst())) return;
        if (!"RETRY_WAIT".equals(states.getFirst())) {
            throw new AgentRunConflictException("Run is not waiting for retry");
        }
        AgentRunStatus.RETRY_WAIT.requireTransitionTo(AgentRunStatus.FAILED);
        int changed = jdbc.update("""
                UPDATE agent_run SET status='FAILED', retry_at=NULL, version=version+1
                 WHERE run_id=? AND status='RETRY_WAIT'
                """, runId);
        if (changed != 1) throw new AgentRunConflictException("Concurrent retry state transition");
        appendEvent(runId, "RUN_RETRY_READY", Map.of());
    }

    @Transactional
    public int recoverAbandonedRuns() {
        List<AbandonedRun> runs = jdbc.query("""
                SELECT run_id, status FROM agent_run
                 WHERE status IN ('RUNNING','CANCEL_REQUESTED','RETRY_WAIT')
                 ORDER BY created_at ASC FOR UPDATE
                """, (rs, n) -> new AbandonedRun(rs.getString("run_id"), rs.getString("status")));
        for (AbandonedRun run : runs) {
            jdbc.update("""
                    UPDATE agent_step SET status='FAILED', error_code='PROCESS_RESTARTED',
                           error_message='Execution interrupted by process restart',
                           completed_at=CURRENT_TIMESTAMP(6),
                           duration_ms=TIMESTAMPDIFF(MICROSECOND, started_at, CURRENT_TIMESTAMP(6)) DIV 1000
                     WHERE run_id=? AND status='RUNNING'
                    """, run.runId());
            if ("CANCEL_REQUESTED".equals(run.status())) {
                jdbc.update("""
                        UPDATE agent_run SET status='CANCELLED', cancel_requested=1, retry_at=NULL,
                               completed_at=CURRENT_TIMESTAMP(6), version=version+1
                         WHERE run_id=? AND status='CANCEL_REQUESTED'
                        """, run.runId());
                appendEvent(run.runId(), "RUN_CANCELLED",
                        Map.of("reason", "PROCESS_RESTARTED_AFTER_CANCEL_REQUEST"));
            } else {
                jdbc.update("""
                        UPDATE agent_run SET status='FAILED', error_code='PROCESS_RESTARTED',
                               error_message='Run interrupted by process restart', retry_at=NULL,
                               completed_at=CURRENT_TIMESTAMP(6), recovery_count=recovery_count+1,
                               version=version+1
                         WHERE run_id=? AND status=?
                        """, run.runId(), run.status());
                appendEvent(run.runId(), "RUN_RECOVERY_FAILED", Map.of(
                        "reason", "PROCESS_RESTARTED", "policy", "conservative_no_replay"));
            }
        }
        return runs.size();
    }

    /**
     * Creates the retry Run and links it to its parent in one transaction.
     * A failed precondition cannot leave behind an orphan retry Run.
     */
    @Transactional
    public int createRetryRun(String retryRunId, String parentRunId, ToolExecutionContext caller,
            String description, Object request, Instant deadline, String idempotencyKey, String requestHash) {
        // Reserve/lock the retry chain before inserting a child Run. Concurrent requests then
        // serialize on the root row and cannot deadlock on each other's uncommitted child rows.
        RetryReservation reservation = reserveRetryAttempt(parentRunId, caller.tenantId(), caller.userId());
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            persistence.createRunWithDeadline(retryRunId, caller, description, request, deadline);
        } else {
            AgentRunPersistenceService.RunSubmission submission = persistence.createRunIdempotent(
                    retryRunId, caller, description, request, idempotencyKey, requestHash, deadline);
            if (!submission.runId().equals(retryRunId)) {
                throw new AgentRunAlreadySubmittedException(submission.runId());
            }
        }
        linkRetryMetadata(parentRunId, retryRunId, caller.tenantId(), caller.userId(), reservation);
        return reservation.attemptNo();
    }

    private RetryReservation reserveRetryAttempt(String originalRunId, String tenantId, String userId) {
        // The root is always the first locked row for every attempt in this chain.
        List<String> roots = jdbc.query("""
                SELECT COALESCE(retry_root_run_id, run_id)
                  FROM agent_run
                 WHERE run_id=? AND tenant_id=? AND user_id=?
                """, (rs, n) -> rs.getString(1), originalRunId, tenantId, userId);
        if (roots.isEmpty()) throw new AgentRunNotFoundException(originalRunId);
        String rootRunId = roots.getFirst();

        List<Integer> counters = jdbc.query("""
                SELECT retry_count FROM agent_run
                 WHERE run_id=? AND tenant_id=? AND user_id=? FOR UPDATE
                """, (rs, n) -> rs.getInt(1), rootRunId, tenantId, userId);
        if (counters.isEmpty()) throw new AgentRunNotFoundException(rootRunId);
        int retryCount = counters.getFirst();
        if (retryCount >= 2) throw new AgentRunConflictException("Maximum retry attempts exceeded");

        // Locking read is a current read under InnoDB REPEATABLE READ. It observes a child
        // committed by the preceding retry transaction after this caller waited for the root lock.
        List<String> activeAttempts = jdbc.query("""
                SELECT run_id FROM agent_run
                 WHERE (run_id=? OR retry_root_run_id=?) AND run_id<>?
                   AND status IN ('PENDING','QUEUED','RUNNING','WAITING_APPROVAL','RETRY_WAIT','CANCEL_REQUESTED')
                 FOR UPDATE
                """, (rs, n) -> rs.getString(1), rootRunId, rootRunId, originalRunId);
        if (!activeAttempts.isEmpty()) {
            throw new AgentRunConflictException("An Attempt in this retry chain is still active");
        }

        List<String> parentStates = jdbc.query("""
                SELECT status FROM agent_run
                 WHERE run_id=? AND tenant_id=? AND user_id=? FOR UPDATE
                """, (rs, n) -> rs.getString(1), originalRunId, tenantId, userId);
        if (parentStates.isEmpty()) throw new AgentRunNotFoundException(originalRunId);
        AgentRunStatus parentStatus = AgentRunStatus.valueOf(parentStates.getFirst());
        if (parentStatus == AgentRunStatus.CANCELLED) throw new RunCancelledException(originalRunId);
        if (parentStatus != AgentRunStatus.FAILED && parentStatus != AgentRunStatus.TIMED_OUT
                && parentStatus != AgentRunStatus.RETRY_WAIT) {
            throw new AgentRunConflictException("Only FAILED, TIMED_OUT or RETRY_WAIT runs can be retried");
        }
        if (parentStatus == AgentRunStatus.RETRY_WAIT) {
            parentStatus.requireTransitionTo(AgentRunStatus.FAILED);
            int ready = jdbc.update("""
                    UPDATE agent_run SET status='FAILED', retry_at=NULL, version=version+1
                     WHERE run_id=? AND status='RETRY_WAIT'
                    """, originalRunId);
            if (ready != 1) throw new AgentRunConflictException("Retry wait state changed concurrently");
            appendEvent(originalRunId, "RUN_RETRY_READY", Map.of());
        }

        int changedRoot = jdbc.update("""
                UPDATE agent_run SET retry_count=retry_count+1, version=version+1
                 WHERE run_id=? AND tenant_id=? AND user_id=? AND retry_count=?
                """, rootRunId, tenantId, userId, retryCount);
        if (changedRoot != 1) throw new AgentRunConflictException("Concurrent retry request rejected");
        return new RetryReservation(rootRunId, retryCount + 2);
    }

    private void linkRetryMetadata(String originalRunId, String retryRunId, String tenantId, String userId,
                                   RetryReservation reservation) {
        int changed = jdbc.update("""
                UPDATE agent_run SET retry_of_run_id=?, retry_root_run_id=?, attempt_no=?, version=version+1
                 WHERE run_id=? AND tenant_id=? AND user_id=? AND status='RUNNING'
                """, originalRunId, reservation.rootRunId(), reservation.attemptNo(),
                retryRunId, tenantId, userId);
        if (changed != 1) throw new AgentRunConflictException("Retry Run is missing or not RUNNING");
        appendEvent(retryRunId, "RUN_RETRY_CREATED",
                Map.of("retryOfRunId", originalRunId, "rootRunId", reservation.rootRunId(),
                        "attemptNo", reservation.attemptNo()));
        appendEvent(reservation.rootRunId(), "RUN_RETRY_STARTED",
                Map.of("retryRunId", retryRunId, "attemptNo", reservation.attemptNo()));
    }

    private record AbandonedRun(String runId, String status) {}
    private record RetryReservation(String rootRunId, int attemptNo) {}
    private record RunCheckpoint(String status, Instant deadlineAt, String leaseOwner, long fencingToken, Instant leaseUntil) {}

    private void transitionLocked(String runId, AgentRunStatus from, AgentRunStatus to,
                                  String event, Object payload) {
        from.requireTransitionTo(to);
        int changed = jdbc.update("""
                UPDATE agent_run SET status=?, cancel_requested=?,
                       completed_at=CURRENT_TIMESTAMP(6), version=version+1
                 WHERE run_id=? AND status=?
                """, to.name(), to == AgentRunStatus.CANCELLED, runId, from.name());
        if (changed != 1) throw new IllegalStateException("Concurrent Run state transition");
        appendEvent(runId, event, payload);
    }

    private void appendEvent(String runId, String type, Object payload) {
        try {
            jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,?,CAST(? AS JSON))",
                    runId, type, jsonMapper.writeValueAsString(payload));
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Cannot serialize lifecycle event", ex);
        }
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }
}
