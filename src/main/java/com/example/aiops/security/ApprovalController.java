package com.example.aiops.security;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.security.PermissionGuard;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent/approvals")
public class ApprovalController {
    private final ApprovalService approvals;
    private final OpsCallerContextProvider callers;
    private final PermissionGuard permissions;

    public ApprovalController(ApprovalService approvals, OpsCallerContextProvider callers,PermissionGuard permissions) {
        this.approvals = approvals; this.callers = callers; this.permissions=permissions;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public List<ApprovalSummary> list(@RequestParam(defaultValue = "PENDING") String status,
                                      @RequestParam(defaultValue = "50") int limit) {
        ToolExecutionContext caller=callers.current();
        permissions.require(caller, "OPS_APPROVAL_REVIEW");
        return approvals.list(caller, status, limit);
    }

    @PostMapping(value = "/{approvalId}/approve", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> approve(@PathVariable String approvalId,
                                       @Valid @RequestBody(required = false) ApprovalDecisionRequest request) {
        ToolExecutionContext caller=callers.current();
        permissions.require(caller, "OPS_APPROVAL_APPROVE");
        return Map.of("approvalId", approvalId,
                "status", approvals.decide(approvalId, caller, true,
                        request == null ? null : request.reason()));
    }

    @PostMapping(value = "/{approvalId}/reject", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> reject(@PathVariable String approvalId,
                                      @Valid @RequestBody(required = false) ApprovalDecisionRequest request) {
        ToolExecutionContext caller=callers.current();
        permissions.require(caller, "OPS_APPROVAL_REJECT");
        return Map.of("approvalId", approvalId,
                "status", approvals.decide(approvalId, caller, false,
                        request == null ? null : request.reason()));
    }
}
