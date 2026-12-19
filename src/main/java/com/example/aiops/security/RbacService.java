package com.example.aiops.security;

import com.example.aiops.context.ToolExecutionContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RbacService {
    private final JdbcTemplate jdbc;
    private final SecurityAuditService audit;

    public RbacService(JdbcTemplate jdbc, SecurityAuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public ToolExecutionContext currentContext(String tenantId, String subject) {
        require(tenantId, "tenant_id");
        require(subject, "sub");
        List<UserRow> users = jdbc.query("""
                SELECT active,max_lookback_minutes FROM agent_iam_user
                 WHERE tenant_id=? AND user_id=?
                """, (rs,n) -> new UserRow(rs.getBoolean(1),rs.getInt(2)), tenantId, subject);
        if (users.isEmpty() || !users.getFirst().active()) {
            audit.append(tenantId, subject, "AUTHENTICATION_DENIED", subject,
                    Map.of("reason", "USER_NOT_PROVISIONED_OR_DISABLED"));
            throw new SecurityException("Authenticated identity is not provisioned or is disabled");
        }
        Set<String> permissions = new LinkedHashSet<>(jdbc.query("""
                SELECT DISTINCT rp.permission_key
                  FROM agent_iam_user_role ur
                  JOIN agent_iam_role r ON r.role_id=ur.role_id AND r.tenant_id=ur.tenant_id
                  JOIN agent_iam_role_permission rp ON rp.role_id=r.role_id AND rp.tenant_id=r.tenant_id
                 WHERE ur.tenant_id=? AND ur.user_id=? AND r.active=1
                   AND (ur.expires_at IS NULL OR ur.expires_at>CURRENT_TIMESTAMP(6))
                """, (rs,n) -> rs.getString(1), tenantId, subject));
        List<ScopeRow> scopes = jdbc.query("""
                SELECT scope_type,scope_value FROM agent_iam_user_scope
                 WHERE tenant_id=? AND user_id=? AND (expires_at IS NULL OR expires_at>CURRENT_TIMESTAMP(6))
                """, (rs,n) -> new ScopeRow(rs.getString(1),rs.getString(2)), tenantId, subject);
        Set<String> namespaces = new LinkedHashSet<>();
        Set<String> services = new LinkedHashSet<>();
        Set<String> environments = new LinkedHashSet<>();
        for (ScopeRow scope : scopes) {
            switch (scope.type()) {
                case "NAMESPACE" -> namespaces.add(scope.value());
                case "SERVICE" -> services.add(scope.value());
                case "ENVIRONMENT" -> environments.add(scope.value());
                default -> throw new SecurityException("Unknown IAM resource scope");
            }
        }
        if (environments.size() > 1) throw new SecurityException("User has ambiguous environment scope");
        if (environments.isEmpty()) throw new SecurityException("User has no environment scope");
        String environment = environments.iterator().next();
        return new ToolExecutionContext(tenantId, subject, environment, Set.copyOf(permissions),
                Set.copyOf(namespaces), Set.copyOf(services),
                Math.max(1, Math.min(users.getFirst().maxLookback(), 10080)), "");
    }

    public List<Map<String,Object>> permissions(ToolExecutionContext caller) {
        requirePermission(caller, "OPS_IAM_ADMIN");
        return jdbc.query("""
                SELECT permission_key,description,category,privileged
                  FROM agent_iam_permission ORDER BY category,permission_key
                """, (rs,n) -> Map.of("permissionKey",rs.getString(1),"description",rs.getString(2),
                "category",rs.getString(3),"privileged",rs.getBoolean(4)));
    }

    public List<Map<String,Object>> roles(ToolExecutionContext caller) {
        requirePermission(caller, "OPS_IAM_ADMIN");
        return jdbc.query("""
                SELECT r.role_key,r.display_name,r.description,r.active,
                       COUNT(rp.permission_key) permission_count
                  FROM agent_iam_role r LEFT JOIN agent_iam_role_permission rp
                    ON rp.role_id=r.role_id AND rp.tenant_id=r.tenant_id
                 WHERE r.tenant_id=? GROUP BY r.role_id ORDER BY r.role_key
                """, (rs,n) -> Map.of("roleKey",rs.getString(1),"displayName",rs.getString(2),
                "description",rs.getString(3),"active",rs.getBoolean(4),"permissionCount",rs.getInt(5)),
                caller.tenantId());
    }

    @Transactional
    public void createRole(ToolExecutionContext caller, String key, String displayName, String description) {
        requirePermission(caller, "OPS_IAM_ADMIN");
        validateKey(key);
        jdbc.update("""
                INSERT INTO agent_iam_role(tenant_id,role_key,display_name,description,created_by)
                VALUES(?,?,?,?,?)
                """, caller.tenantId(),key,displayName,description == null ? "" : description,caller.userId());
        audit.append(caller.tenantId(),caller.userId(),"IAM_ROLE_CREATED",key,Map.of("displayName",displayName));
    }

    @Transactional
    public void replacePermissions(ToolExecutionContext caller, String roleKey, Set<String> requested) {
        requirePermission(caller, "OPS_IAM_ADMIN");
        if (requested == null || requested.size() > 100) throw new IllegalArgumentException("Invalid permission set");
        List<Long> ids = jdbc.query("""
                SELECT role_id FROM agent_iam_role WHERE tenant_id=? AND role_key=? FOR UPDATE
                """,(rs,n)->rs.getLong(1),caller.tenantId(),roleKey);
        if (ids.isEmpty()) throw new IllegalArgumentException("Role not found");
        List<String> privileged = jdbc.query("""
                SELECT permission_key FROM agent_iam_permission
                 WHERE privileged=1 AND permission_key IN (%s)
                """.formatted(placeholders(requested.size())),(rs,n)->rs.getString(1),requested.toArray());
        if (!privileged.isEmpty() && !caller.permissions().contains("OPS_IAM_SUPER_ADMIN")) {
            audit.append(caller.tenantId(),caller.userId(),"IAM_PRIVILEGED_PERMISSION_ASSIGNMENT_DENIED",
                    roleKey,Map.of("requestedPermissions",privileged));
            throw new SecurityException("Granting privileged IAM permissions requires OPS_IAM_SUPER_ADMIN");
        }
        for (String permission : requested) {
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_iam_permission WHERE permission_key=?",
                    Integer.class,permission);
            if (count == null || count == 0) throw new IllegalArgumentException("Unknown permission: " + permission);
        }
        jdbc.update("DELETE FROM agent_iam_role_permission WHERE tenant_id=? AND role_id=?",
                caller.tenantId(),ids.getFirst());
        for (String permission : requested) jdbc.update("""
                INSERT INTO agent_iam_role_permission(tenant_id,role_id,permission_key,granted_by)
                VALUES(?,?,?,?)
                """,caller.tenantId(),ids.getFirst(),permission,caller.userId());
        audit.append(caller.tenantId(),caller.userId(),"IAM_ROLE_PERMISSIONS_REPLACED",roleKey,
                Map.of("permissions",requested.stream().sorted().toList()));
    }

    @Transactional
    public void grantRole(ToolExecutionContext caller, String targetUser, String roleKey, Instant expiresAt) {
        requirePermission(caller,"OPS_IAM_ADMIN");
        require(targetUser,"targetUser");
        if (caller.userId().equals(targetUser)) throw new SecurityException("Self role assignment is forbidden");
        List<RoleRow> roles = jdbc.query("""
                SELECT r.role_id,MAX(p.privileged) privileged
                  FROM agent_iam_role r LEFT JOIN agent_iam_role_permission rp
                    ON rp.role_id=r.role_id AND rp.tenant_id=r.tenant_id
                  LEFT JOIN agent_iam_permission p ON p.permission_key=rp.permission_key
                 WHERE r.tenant_id=? AND r.role_key=? AND r.active=1
                 GROUP BY r.role_id
                """,(rs,n)->new RoleRow(rs.getLong(1),rs.getBoolean(2)),caller.tenantId(),roleKey);
        if (roles.isEmpty()) throw new IllegalArgumentException("Active role not found");
        if (roles.getFirst().privileged() && !caller.permissions().contains("OPS_IAM_SUPER_ADMIN")) {
            audit.append(caller.tenantId(),caller.userId(),"IAM_PRIVILEGED_ROLE_ASSIGNMENT_DENIED",
                    targetUser,Map.of("roleKey",roleKey));
            throw new SecurityException("Assigning privileged roles requires OPS_IAM_SUPER_ADMIN");
        }
        jdbc.update("""
                INSERT INTO agent_iam_user(tenant_id,user_id,active,max_lookback_minutes)
                VALUES(?,?,1,120) ON DUPLICATE KEY UPDATE user_id=VALUES(user_id)
                """,caller.tenantId(),targetUser);
        jdbc.update("""
                INSERT INTO agent_iam_user_role(tenant_id,user_id,role_id,granted_by,expires_at)
                VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE granted_by=VALUES(granted_by),expires_at=VALUES(expires_at)
                """,caller.tenantId(),targetUser,roles.getFirst().id(),caller.userId(),
                expiresAt == null ? null : Timestamp.from(expiresAt));
        audit.append(caller.tenantId(),caller.userId(),"IAM_ROLE_GRANTED",targetUser,
                Map.of("roleKey",roleKey,"expiresAt",expiresAt == null ? "" : expiresAt.toString()));
    }

    @Transactional
    public void revokeRole(ToolExecutionContext caller, String targetUser, String roleKey) {
        requirePermission(caller,"OPS_IAM_ADMIN");
        if (caller.userId().equals(targetUser)) throw new SecurityException("Self role revocation is forbidden");
        int changed = jdbc.update("""
                DELETE ur FROM agent_iam_user_role ur
                JOIN agent_iam_role r ON r.role_id=ur.role_id AND r.tenant_id=ur.tenant_id
                 WHERE ur.tenant_id=? AND ur.user_id=? AND r.role_key=?
                """,caller.tenantId(),targetUser,roleKey);
        if (changed == 0) throw new IllegalArgumentException("Role assignment not found");
        audit.append(caller.tenantId(),caller.userId(),"IAM_ROLE_REVOKED",targetUser,Map.of("roleKey",roleKey));
    }

    @Transactional
    public void replaceScopes(ToolExecutionContext caller, String targetUser, List<ScopeGrant> scopes) {
        requirePermission(caller,"OPS_IAM_ADMIN");
        if (scopes == null || scopes.size() > 100) throw new IllegalArgumentException("Invalid scope set");
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM agent_iam_user WHERE tenant_id=? AND user_id=?",
                Integer.class,caller.tenantId(),targetUser);
        if (exists == null || exists == 0) throw new IllegalArgumentException("Tenant user not found");
        Set<String> unique = new java.util.HashSet<>();
        for (ScopeGrant scope : scopes) {
            String type = scope.scopeType() == null ? "" : scope.scopeType().toUpperCase(Locale.ROOT);
            if (!Set.of("SERVICE","NAMESPACE","ENVIRONMENT").contains(type)
                    || scope.scopeValue() == null || scope.scopeValue().isBlank()
                    || scope.scopeValue().length() > 128
                    || !unique.add(type + ":" + scope.scopeValue())) {
                throw new IllegalArgumentException("Invalid or duplicate resource scope");
            }
        }
        jdbc.update("DELETE FROM agent_iam_user_scope WHERE tenant_id=? AND user_id=?",
                caller.tenantId(),targetUser);
        for (ScopeGrant scope : scopes) jdbc.update("""
                INSERT INTO agent_iam_user_scope(tenant_id,user_id,scope_type,scope_value,granted_by)
                VALUES(?,?,?,?,?)
                """,caller.tenantId(),targetUser,scope.scopeType().toUpperCase(),scope.scopeValue(),caller.userId());
        audit.append(caller.tenantId(),caller.userId(),"IAM_USER_SCOPES_REPLACED",targetUser,
                Map.of("scopes",scopes.stream().map(s->s.scopeType()+":"+s.scopeValue()).sorted().toList()));
    }

    public List<Map<String,Object>> userRoles(ToolExecutionContext caller, String targetUser) {
        requirePermission(caller,"OPS_IAM_ADMIN");
        return jdbc.query("""
                SELECT r.role_key,ur.granted_by,ur.expires_at
                  FROM agent_iam_user_role ur JOIN agent_iam_role r
                    ON r.role_id=ur.role_id AND r.tenant_id=ur.tenant_id
                 WHERE ur.tenant_id=? AND ur.user_id=? ORDER BY r.role_key
                """,(rs,n)->Map.of("roleKey",rs.getString(1),"grantedBy",rs.getString(2),
                "expiresAt",rs.getTimestamp(3)==null?"":rs.getTimestamp(3).toInstant().toString()),
                caller.tenantId(),targetUser);
    }

    private void requirePermission(ToolExecutionContext caller,String permission) {
        if (caller == null || !caller.permissions().contains(permission)) {
            if (caller != null) audit.append(caller.tenantId(),caller.userId(),"AUTHORIZATION_DENIED",
                    permission,Map.of("requiredPermission",permission));
            throw new SecurityException("Missing permission: " + permission);
        }
    }
    private void require(String value,String name) {
        if (value==null || value.isBlank() || value.length()>128) throw new SecurityException("Invalid " + name);
    }
    private void validateKey(String key) {
        if (key==null || !key.matches("[A-Z][A-Z0-9_]{2,63}")) throw new IllegalArgumentException("Invalid role key");
    }
    private String placeholders(int size) {
        if (size==0) return "NULL";
        return String.join(",",java.util.Collections.nCopies(size,"?"));
    }
    public record ScopeGrant(String scopeType,String scopeValue) {}
    private record UserRow(boolean active,int maxLookback) {}
    private record ScopeRow(String type,String value) {}
    private record RoleRow(long id,boolean privileged) {}
}
