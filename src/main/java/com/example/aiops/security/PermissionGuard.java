package com.example.aiops.security;

import com.example.aiops.context.ToolExecutionContext;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class PermissionGuard {
    private final SecurityAuditService audit;
    public PermissionGuard(SecurityAuditService audit) { this.audit=audit; }
    public void require(ToolExecutionContext caller,String permission) {
        if (caller==null || !caller.permissions().contains(permission)) {
            if (caller!=null) audit.append(caller.tenantId(),caller.userId(),"AUTHORIZATION_DENIED",
                    permission,Map.of("requiredPermission",permission));
            throw new SecurityException("Missing permission: " + permission);
        }
    }
}
