package com.example.aiops.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class SecurityAuditService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public SecurityAuditService(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public void append(String tenantId, String actor, String action, String resourceId, Object details) {
        if (blank(tenantId) || blank(actor) || blank(action) || blank(resourceId)) {
            throw new IllegalArgumentException("Audit tenant, actor, action and resource are required");
        }
        jdbc.update("""
                INSERT IGNORE INTO agent_security_audit_head(tenant_id,last_hash)
                VALUES(?,'0000000000000000000000000000000000000000000000000000000000000000')
                """, tenantId);
        String previous = jdbc.queryForObject("""
                SELECT last_hash FROM agent_security_audit_head WHERE tenant_id=? FOR UPDATE
                """, String.class, tenantId);
        String eventId = UUID.randomUUID().toString();
        Instant occurredAt = Instant.now();
        Map<String,Object> payload = new TreeMap<>();
        payload.put("eventId", eventId);
        payload.put("tenantId", tenantId);
        payload.put("actorUserId", actor);
        payload.put("action", action);
        payload.put("resourceId", resourceId);
        payload.put("details", details == null ? Map.of() : details);
        payload.put("occurredAt", occurredAt.toString());
        String canonical = write(payload);
        String hash = sha256(previous + "\n" + canonical);
        jdbc.update("""
                INSERT INTO agent_security_audit(
                    tenant_id,actor_user_id,action,resource_id,details_json,
                    event_id,previous_hash,event_hash,canonical_payload,created_at)
                VALUES(?,?,?,?,CAST(? AS JSON),?,?,?, ?,?)
                """, tenantId, actor, action, resourceId, write(details == null ? Map.of() : details),
                eventId, previous, hash, canonical, java.sql.Timestamp.from(occurredAt));
        jdbc.update("UPDATE agent_security_audit_head SET last_hash=?,updated_at=CURRENT_TIMESTAMP(6) WHERE tenant_id=?",
                hash, tenantId);
    }

    public List<Map<String,Object>> list(String tenantId, Instant from, Instant to, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return jdbc.query("""
                SELECT event_id,actor_user_id,action,resource_id,canonical_payload,
                       previous_hash,event_hash,created_at
                  FROM agent_security_audit
                 WHERE tenant_id=? AND created_at>=? AND created_at<?
                 ORDER BY audit_id DESC LIMIT ?
                """, (rs,n) -> Map.of(
                "eventId", rs.getString("event_id") == null ? "" : rs.getString("event_id"),
                "actorUserId", rs.getString("actor_user_id"),
                "action", rs.getString("action"),
                "resourceId", rs.getString("resource_id"),
                "canonicalPayload", rs.getString("canonical_payload") == null ? "" : rs.getString("canonical_payload"),
                "previousHash", rs.getString("previous_hash") == null ? "" : rs.getString("previous_hash"),
                "eventHash", rs.getString("event_hash") == null ? "" : rs.getString("event_hash"),
                "createdAt", rs.getTimestamp("created_at").toInstant().toString()),
                tenantId, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to), bounded);
    }

    public Map<String,Object> verify(String tenantId) {
        List<AuditRow> rows = jdbc.query("""
                SELECT event_id,previous_hash,event_hash,canonical_payload
                  FROM agent_security_audit WHERE tenant_id=? AND event_hash IS NOT NULL
                 ORDER BY audit_id
                """, (rs,n) -> new AuditRow(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)),
                tenantId);
        String previous = "0000000000000000000000000000000000000000000000000000000000000000";
        for (AuditRow row : rows) {
            if (!previous.equals(row.previousHash())
                    || !row.canonicalPayload().contains("\"eventId\":\"" + row.eventId() + "\"")
                    || !sha256(previous + "\n" + row.canonicalPayload()).equals(row.eventHash())) {
                return Map.of("valid", false, "verifiedEvents", rows.indexOf(row),
                        "failedEventId", row.eventId());
            }
            previous = row.eventHash();
        }
        String expectedHead = previous;
        List<String> heads = jdbc.query("SELECT last_hash FROM agent_security_audit_head WHERE tenant_id=?",
                (rs,n) -> rs.getString(1), tenantId);
        boolean headMatches = heads.isEmpty() ? rows.isEmpty()
                : expectedHead.equals(heads.getFirst());
        Integer legacy = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_security_audit WHERE tenant_id=? AND event_hash IS NULL",
                Integer.class, tenantId);
        return Map.of("valid", headMatches && legacy == 0, "chainValid", headMatches,
                "legacyUnchainedEvents", legacy == null ? 0 : legacy,
                "verifiedEvents", rows.size(), "headMatches", headMatches);
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JacksonException ex) { throw new IllegalStateException("Cannot serialize audit event", ex); }
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }
    private record AuditRow(String eventId,String previousHash,String eventHash,String canonicalPayload) {}
}
