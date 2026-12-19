package com.example.aiops.security;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.distributed.WorkerLeaseContext;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ApprovalService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ToolRiskPolicy policy;
    private final long ttlSeconds;

    public ApprovalService(JdbcTemplate jdbc, JsonMapper json, ToolRiskPolicy policy,
            @Value("${ops.agent.security.approval-ttl-seconds:1800}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.json = json;
        this.policy = policy;
        this.ttlSeconds = Math.max(60, Math.min(ttlSeconds, 86400));
    }

    /**
     * Returns null for READ_ONLY calls. For writes it either returns a one-use grant
     * bound to the exact call or commits a pending request and suspends the Run.
     */
    @Transactional(noRollbackFor = ApprovalRequiredException.class)
    public ApprovalGrant authorizeOrRequest(String runId, ToolExecutionContext caller,
            String toolCallId, ToolDescriptor tool, Map<String, Object> arguments) {
        if (tool.riskLevel() == ToolRiskLevel.READ_ONLY) return null;
        policy.requireEnabled(caller, tool);
        WorkerLeaseContext.Lease lease = WorkerLeaseContext.current();
        if (lease == null || !runId.equals(lease.runId())) {
            throw new SecurityException("Human approval is only available inside the active distributed Worker lease");
        }
        String digest = digest(tool.name(), arguments);
        String version = policy.policyVersion();
        List<ApprovalRow> matches = jdbc.query("""
                SELECT approval_id,status FROM agent_approval_request
                 WHERE run_id=? AND tool_call_id=? AND tool_name=?
                   AND argument_digest=? AND policy_version=? FOR UPDATE
                """, (rs, n) -> new ApprovalRow(rs.getString("approval_id"), rs.getString("status")),
                runId, toolCallId, tool.name(), digest, version);
        if (!matches.isEmpty()) {
            ApprovalRow row = matches.getFirst();
            if ("APPROVED".equals(row.status())) {
                int consumed = jdbc.update("""
                        UPDATE agent_approval_request a
                        JOIN agent_run r ON r.run_id=a.run_id
                           SET a.status='CONSUMED',a.consumed_at=CURRENT_TIMESTAMP(6)
                         WHERE a.approval_id=? AND a.status='APPROVED'
                           AND a.expires_at>CURRENT_TIMESTAMP(6)
                           AND r.run_id=? AND r.tenant_id=? AND r.user_id=? AND r.status='RUNNING'
                           AND r.lease_owner=? AND r.fencing_token=?
                           AND r.lease_until>CURRENT_TIMESTAMP(6)
                        """, row.approvalId(), runId, caller.tenantId(), caller.userId(),
                        lease.owner(), lease.fencingToken());
                if (consumed == 1) {
                    audit(caller.tenantId(), caller.userId(), "APPROVAL_CONSUMED",
                            row.approvalId(), Map.of("runId", runId, "toolName", tool.name(),
                                    "argumentDigest", digest, "policyVersion", version));
                    appendRunEvent(runId, "APPROVAL_CONSUMED",
                            Map.of("approvalId", row.approvalId(), "toolName", tool.name(),
                                    "argumentDigest", digest));
                    return new ApprovalGrant(runId, toolCallId, tool.name(), digest, version);
                }
                throw new SecurityException("Approval expired or was already consumed");
            }
            if ("PENDING".equals(row.status())) throw new ApprovalRequiredException(row.approvalId());
            throw new SecurityException("Approval is no longer executable: " + row.status());
        }

        String approvalId = UUID.randomUUID().toString();
        int required = policy.requiredApprovals(tool.riskLevel());
        String target = targetResource(arguments);
        String safeArguments = jsonText(sanitize(arguments));
        jdbc.update("""
                INSERT INTO agent_approval_request(
                    approval_id,run_id,tenant_id,requester_user_id,tool_call_id,tool_name,
                    risk_level,environment,target_resource,argument_digest,sanitized_arguments,
                    policy_version,required_approvals,status,expires_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,CAST(? AS JSON),?,?, 'PENDING',
                       TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))
                """, approvalId, runId, caller.tenantId(), caller.userId(), toolCallId,
                tool.name(), tool.riskLevel().name(), caller.environment(), target, digest,
                safeArguments, version, required, ttlSeconds);
        int changed = jdbc.update("""
                UPDATE agent_run SET status='WAITING_APPROVAL',version=version+1
                 WHERE run_id=? AND tenant_id=? AND user_id=? AND status='RUNNING'
                   AND lease_owner=? AND fencing_token=? AND lease_until>CURRENT_TIMESTAMP(6)
                """, runId, caller.tenantId(), caller.userId(), lease.owner(), lease.fencingToken());
        if (changed != 1) throw new IllegalStateException("Run is no longer eligible for approval");
        appendRunEvent(runId, "APPROVAL_REQUESTED", Map.of(
                "approvalId", approvalId, "toolName", tool.name(), "riskLevel", tool.riskLevel().name(),
                "targetResource", target, "argumentDigest", digest,
                "policyVersion", version, "requiredApprovals", required));
        audit(caller.tenantId(), caller.userId(), "APPROVAL_REQUESTED", approvalId,
                Map.of("runId", runId, "toolName", tool.name(), "riskLevel", tool.riskLevel().name(),
                        "targetResource", target, "argumentDigest", digest, "policyVersion", version));
        throw new ApprovalRequiredException(approvalId);
    }

    @Transactional
    public String decide(String approvalId, ToolExecutionContext approver, boolean approve, String reason) {
        requireIdentity(approver);
        String requiredPermission = approve ? "OPS_APPROVAL_APPROVE" : "OPS_APPROVAL_REJECT";
        requirePermission(approver, requiredPermission);
        List<DecisionRow> rows = jdbc.query("""
                SELECT approval_id,run_id,tenant_id,requester_user_id,environment,risk_level,
                       status,required_approvals,approval_count,expires_at,
                       (SELECT deadline_at IS NOT NULL AND deadline_at<=CURRENT_TIMESTAMP(6)
                          FROM agent_run WHERE run_id=agent_approval_request.run_id) AS deadline_expired
                  FROM agent_approval_request
                 WHERE approval_id=? AND tenant_id=? FOR UPDATE
                """, (rs, n) -> new DecisionRow(rs.getString("approval_id"), rs.getString("run_id"),
                rs.getString("tenant_id"), rs.getString("requester_user_id"), rs.getString("environment"),
                rs.getString("risk_level"), rs.getString("status"), rs.getInt("required_approvals"),
                rs.getInt("approval_count"), rs.getTimestamp("expires_at").toInstant(),
                rs.getBoolean("deadline_expired")),
                approvalId, approver.tenantId());
        if (rows.isEmpty()) throw new SecurityException("Approval request not found");
        DecisionRow row = rows.getFirst();
        if (!"PENDING".equals(row.status())) return row.status();
        if (!Instant.now().isBefore(row.expiresAt()) || row.deadlineExpired()) {
            expireLocked(row, "APPROVAL_EXPIRED");
            return "EXPIRED";
        }
        if (row.requesterUserId().equals(approver.userId())) {
            throw new SecurityException("Requester cannot approve or reject their own request");
        }
        if (approve && isProduction(row.environment())) {
            requirePermission(approver, "OPS_APPROVAL_PROD_APPROVE");
        }
        if (approve && "DESTRUCTIVE".equals(row.riskLevel())) {
            requirePermission(approver, "OPS_APPROVAL_DESTRUCTIVE_APPROVE");
        }
        if (!approve) {
            jdbc.update("""
                    INSERT INTO agent_approval_decision(approval_id,tenant_id,approver_user_id,decision,reason)
                    VALUES(?,?,?,'REJECT',?)
                    """, approvalId, approver.tenantId(), approver.userId(), safeReason(reason));
            jdbc.update("UPDATE agent_approval_request SET status='REJECTED',decided_at=CURRENT_TIMESTAMP(6) WHERE approval_id=? AND status='PENDING'",
                    approvalId);
            jdbc.update("""
                    UPDATE agent_run SET status='FAILED',error_code='APPROVAL_REJECTED',
                           error_message='Human approval was rejected',completed_at=CURRENT_TIMESTAMP(6),
                           version=version+1
                     WHERE run_id=? AND status='WAITING_APPROVAL'
                    """, row.runId());
            appendRunEvent(row.runId(), "APPROVAL_REJECTED",
                    Map.of("approvalId", approvalId, "approverUserId", approver.userId()));
            audit(approver.tenantId(), approver.userId(), "APPROVAL_REJECTED", approvalId,
                    Map.of("runId", row.runId(), "reason", safeReason(reason)));
            return "REJECTED";
        }

        int inserted = jdbc.update("""
                INSERT IGNORE INTO agent_approval_decision(
                    approval_id,tenant_id,approver_user_id,decision,reason)
                VALUES(?,?,?,'APPROVE',?)
                """, approvalId, approver.tenantId(), approver.userId(), safeReason(reason));
        if (inserted == 0) return "PENDING";
        int count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_approval_decision WHERE approval_id=? AND decision='APPROVE'",
                Integer.class, approvalId);
        jdbc.update("UPDATE agent_approval_request SET approval_count=? WHERE approval_id=? AND status='PENDING'",
                count, approvalId);
        audit(approver.tenantId(), approver.userId(), "APPROVAL_VOTE_RECORDED", approvalId,
                Map.of("runId", row.runId(), "approvalCount", count,
                        "requiredApprovals", row.requiredApprovals()));
        if (count < row.requiredApprovals()) return "PENDING";

        int approved = jdbc.update("""
                UPDATE agent_approval_request SET status='APPROVED',decided_at=CURRENT_TIMESTAMP(6)
                 WHERE approval_id=? AND status='PENDING'
                """, approvalId);
        if (approved != 1) return "PENDING";
        int queued = jdbc.update("""
                UPDATE agent_run SET status='QUEUED',error_code=NULL,error_message=NULL,
                       completed_at=NULL,version=version+1
                 WHERE run_id=? AND status='WAITING_APPROVAL'
                """, row.runId());
        if (queued != 1) throw new IllegalStateException("Run left WAITING_APPROVAL before approval completed");
        int outbox = jdbc.update("""
                UPDATE agent_outbox SET status='PENDING',available_at=CURRENT_TIMESTAMP(6),published_at=NULL
                 WHERE aggregate_id=? AND event_type='AGENT_RUN_QUEUED'
                """, row.runId());
        if (outbox != 1) throw new IllegalStateException("Run outbox record is missing");
        appendRunEvent(row.runId(), "APPROVAL_GRANTED",
                Map.of("approvalId", approvalId, "approvalCount", count));
        appendRunEvent(row.runId(), "RUN_QUEUED",
                Map.of("dispatch", "approval", "approvalId", approvalId));
        audit(approver.tenantId(), approver.userId(), "APPROVAL_GRANTED", approvalId,
                Map.of("runId", row.runId(), "approvalCount", count));
        return "APPROVED";
    }

    @Transactional(readOnly = true)
    public List<ApprovalSummary> list(ToolExecutionContext caller, String status, int limit) {
        requireIdentity(caller);
        boolean reviewer = caller.permissions().contains("OPS_APPROVAL_REVIEW");
        String normalized = status == null || status.isBlank() ? "PENDING" : status.toUpperCase();
        if (!Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED", "CONSUMED", "REVOKED").contains(normalized)) {
            throw new IllegalArgumentException("Unsupported approval status");
        }
        String sql = """
                SELECT approval_id,run_id,requester_user_id,tool_name,risk_level,environment,
                       target_resource,argument_digest,sanitized_arguments,required_approvals,
                       approval_count,status,requested_at,expires_at
                  FROM agent_approval_request
                 WHERE tenant_id=? AND status=?
                """ + (reviewer ? "" : " AND requester_user_id=?")
                + " ORDER BY requested_at DESC LIMIT ?";
        return reviewer
                ? jdbc.query(sql, this::mapSummary, caller.tenantId(), normalized, Math.max(1, Math.min(limit, 100)))
                : jdbc.query(sql, this::mapSummary, caller.tenantId(), normalized, caller.userId(),
                        Math.max(1, Math.min(limit, 100)));
    }

    @Transactional
    public int expirePending() {
        List<DecisionRow> expired = jdbc.query("""
                SELECT approval_id,run_id,tenant_id,requester_user_id,environment,risk_level,
                       status,required_approvals,approval_count,expires_at,
                       (SELECT deadline_at IS NOT NULL AND deadline_at<=CURRENT_TIMESTAMP(6)
                          FROM agent_run WHERE run_id=agent_approval_request.run_id) AS deadline_expired
                  FROM agent_approval_request
                 WHERE status='PENDING' AND
                       (expires_at<=CURRENT_TIMESTAMP(6) OR
                        (SELECT deadline_at IS NOT NULL AND deadline_at<=CURRENT_TIMESTAMP(6)
                           FROM agent_run WHERE run_id=agent_approval_request.run_id))
                 ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
                """, (rs, n) -> new DecisionRow(rs.getString("approval_id"), rs.getString("run_id"),
                rs.getString("tenant_id"), rs.getString("requester_user_id"), rs.getString("environment"),
                rs.getString("risk_level"), rs.getString("status"), rs.getInt("required_approvals"),
                rs.getInt("approval_count"), rs.getTimestamp("expires_at").toInstant(),
                rs.getBoolean("deadline_expired")));
        expired.forEach(row -> expireLocked(row, "APPROVAL_EXPIRED"));
        return expired.size();
    }

    private void expireLocked(DecisionRow row, String event) {
        jdbc.update("UPDATE agent_approval_request SET status='EXPIRED',decided_at=CURRENT_TIMESTAMP(6) WHERE approval_id=? AND status='PENDING'",
                row.approvalId());
        String runStatus = row.deadlineExpired() ? "TIMED_OUT" : "FAILED";
        String errorCode = row.deadlineExpired() ? "RUN_DEADLINE_EXCEEDED" : "APPROVAL_EXPIRED";
        String errorMessage = row.deadlineExpired()
                ? "Run deadline expired while waiting for human approval"
                : "Human approval request expired";
        jdbc.update("""
                UPDATE agent_run SET status=?,error_code=?,error_message=?,
                       completed_at=CURRENT_TIMESTAMP(6),version=version+1
                 WHERE run_id=? AND status='WAITING_APPROVAL'
                """, runStatus, errorCode, errorMessage, row.runId());
        appendRunEvent(row.runId(), row.deadlineExpired() ? "RUN_TIMED_OUT" : event,
                Map.of("approvalId", row.approvalId()));
        audit(row.tenantId(), row.requesterUserId(), event, row.approvalId(),
                Map.of("runId", row.runId()));
    }

    private ApprovalSummary mapSummary(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new ApprovalSummary(rs.getString("approval_id"), rs.getString("run_id"),
                rs.getString("requester_user_id"), rs.getString("tool_name"), rs.getString("risk_level"),
                rs.getString("environment"), rs.getString("target_resource"), rs.getString("argument_digest"),
                rs.getString("sanitized_arguments"), rs.getInt("required_approvals"),
                rs.getInt("approval_count"), rs.getString("status"),
                rs.getTimestamp("requested_at").toInstant(), rs.getTimestamp("expires_at").toInstant());
    }

    private void appendRunEvent(String runId, String type, Object payload) {
        jdbc.update("INSERT INTO agent_event(run_id,event_type,event_payload) VALUES(?,?,CAST(? AS JSON))",
                runId, type, jsonText(payload));
    }

    private void audit(String tenantId, String actor, String action, String approvalId, Object details) {
        jdbc.update("""
                INSERT INTO agent_security_audit(tenant_id,actor_user_id,action,resource_id,details_json)
                VALUES(?,?,?,?,CAST(? AS JSON))
                """, tenantId, actor, action, approvalId, jsonText(details));
    }

    private String digest(String toolName, Map<String, Object> arguments) {
        try {
            String canonical = json.writeValueAsString(new java.util.TreeMap<>(arguments));
            byte[] value = MessageDigest.getInstance("SHA-256")
                    .digest((toolName + "\n" + canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(value);
        } catch (JacksonException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Cannot calculate approval argument digest", ex);
        }
    }

    private String targetResource(Map<String, Object> args) {
        List<String> parts = new ArrayList<>();
        for (String key : List.of("service", "serviceName", "namespace", "cluster", "resource",
                "deployment", "pod", "environment")) {
            Object value = args.get(key);
            if (value != null && !value.toString().isBlank()) parts.add(key + "=" + value);
        }
        String value = String.join(",", parts);
        return value.length() > 512 ? value.substring(0, 512) : value;
    }

    private Object sanitize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> safe = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                String key = String.valueOf(k);
                String lower = key.toLowerCase();
                safe.put(key, lower.contains("password") || lower.contains("secret")
                        || lower.contains("token") || lower.contains("authorization")
                        || lower.contains("apikey") || lower.contains("privatekey")
                        ? "[REDACTED]" : sanitize(v));
            });
            return safe;
        }
        if (value instanceof List<?> list) return list.stream().map(this::sanitize).toList();
        if (value instanceof String text) return text.length() > 256 ? text.substring(0, 256) : text;
        return value;
    }

    private String jsonText(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JacksonException ex) { throw new IllegalArgumentException("Cannot serialize approval data", ex); }
    }

    private boolean isProduction(String environment) {
        return "prod".equalsIgnoreCase(environment) || "production".equalsIgnoreCase(environment);
    }

    private void requireIdentity(ToolExecutionContext caller) {
        if (caller == null || caller.tenantId() == null || caller.tenantId().isBlank()
                || caller.userId() == null || caller.userId().isBlank()) {
            throw new SecurityException("Authenticated caller identity is required");
        }
    }

    private void requirePermission(ToolExecutionContext caller, String permission) {
        if (!caller.permissions().contains(permission)) {
            throw new SecurityException("Missing approval permission: " + permission);
        }
    }

    private String safeReason(String reason) {
        if (reason == null || reason.isBlank()) return "";
        return reason.length() > 512 ? reason.substring(0, 512) : reason;
    }

    private record ApprovalRow(String approvalId, String status) {}
    private record DecisionRow(String approvalId, String runId, String tenantId, String requesterUserId,
            String environment, String riskLevel, String status, int requiredApprovals,
            int approvalCount, Instant expiresAt, boolean deadlineExpired) {}
}
