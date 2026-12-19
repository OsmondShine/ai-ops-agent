package com.example.aiops.context;

import com.example.aiops.security.RbacService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="ops.agent.security.auth-mode",havingValue="jwt")
public class JwtOpsCallerContextProvider implements OpsCallerContextProvider {
    private final RbacService rbac;
    public JwtOpsCallerContextProvider(RbacService rbac) { this.rbac=rbac; }

    @Override
    public ToolExecutionContext current() {
        Authentication authentication=SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token) || !authentication.isAuthenticated()) {
            throw new SecurityException("A verified OIDC access token is required");
        }
        Object tenantClaim=token.getToken().getClaims().get("tenant_id");
        if (!(tenantClaim instanceof String tenantId) || tenantId.isBlank()) {
            throw new SecurityException("JWT tenant_id claim is required");
        }
        String subject=token.getToken().getSubject();
        if (subject==null || subject.isBlank()) throw new SecurityException("JWT sub claim is required");
        // Roles and permissions in arbitrary token claims are deliberately ignored.
        return rbac.currentContext(tenantId,subject);
    }
}
