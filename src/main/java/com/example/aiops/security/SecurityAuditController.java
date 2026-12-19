package com.example.aiops.security;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.security.PermissionGuard;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ops/security/audit")
public class SecurityAuditController {
    private final SecurityAuditService audit;
    private final OpsCallerContextProvider callers;
    private final PermissionGuard permissions;
    public SecurityAuditController(SecurityAuditService audit,OpsCallerContextProvider callers,PermissionGuard permissions) {
        this.audit=audit; this.callers=callers; this.permissions=permissions;
    }
    @GetMapping
    public List<Map<String,Object>> list(@RequestParam(defaultValue="2000-01-01T00:00:00Z") Instant from,
            @RequestParam(defaultValue="2100-01-01T00:00:00Z") Instant to,
            @RequestParam(defaultValue="100") int limit) {
        var caller=callers.current();
        permissions.require(caller,"OPS_AUDIT_READ");
        if (!from.isBefore(to)) throw new IllegalArgumentException("from must be before to");
        return audit.list(caller.tenantId(),from,to,limit);
    }
    @GetMapping("/verify")
    public Map<String,Object> verify() {
        var caller=callers.current();
        if (!caller.permissions().contains("OPS_AUDIT_READ")) throw new SecurityException("Missing permission: OPS_AUDIT_READ");
        return audit.verify(caller.tenantId());
    }
}
