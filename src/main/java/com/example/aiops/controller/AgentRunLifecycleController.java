package com.example.aiops.controller;

import com.example.aiops.agent.AgentExecutor;
import com.example.aiops.agent.AgentRequest;
import com.example.aiops.agent.AgentResponse;
import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunLifecycleService;
import com.example.aiops.persistence.AgentRunQueryService;
import com.example.aiops.persistence.AgentRunDetailResponse;
import com.example.aiops.persistence.AgentRunConflictException;
import com.example.aiops.persistence.AgentRunAlreadySubmittedException;
import com.example.aiops.security.PermissionGuard;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import tools.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent")
public class AgentRunLifecycleController {
    private final AgentRunLifecycleService lifecycle;
    private final OpsCallerContextProvider callerContext;
    private final AgentExecutor agentExecutor;
    private final AgentRunQueryService queryService;
    private final PermissionGuard permissions;

    public AgentRunLifecycleController(AgentRunLifecycleService lifecycle,
                                       OpsCallerContextProvider callerContext,
                                       AgentExecutor agentExecutor,
                                       AgentRunQueryService queryService,
                                       PermissionGuard permissions) {
        this.lifecycle = lifecycle;
        this.callerContext = callerContext;
        this.agentExecutor = agentExecutor;
        this.queryService = queryService;
        this.permissions = permissions;
    }

    @PostMapping(value="/{taskId}/cancel", produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> cancel(@PathVariable String taskId) {
        ToolExecutionContext caller = callerContext.current();
        permissions.require(caller, "OPS_RUN_CANCEL");
        boolean accepted = lifecycle.requestCancel(taskId, caller.tenantId(), caller.userId());
        return Map.of("taskId", taskId, "accepted", accepted,
                "message", accepted ? "Cancellation requested; execution stops at a safe checkpoint."
                        : "Run is already in a terminal state.");
    }
    @PostMapping(value="/{taskId}/retry", produces=MediaType.APPLICATION_JSON_VALUE)
    public AgentResponse retry(@PathVariable String taskId,
                               @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        ToolExecutionContext caller = callerContext.current();
        permissions.require(caller, "OPS_RUN_RETRY");
        AgentRunDetailResponse original = queryService.getRunDetail(
                taskId, caller.tenantId(), caller.userId());
        if (!"FAILED".equals(original.status()) && !"TIMED_OUT".equals(original.status())) {
            throw new AgentRunConflictException("Only FAILED or TIMED_OUT runs can be retried");
        }
        JsonNode request = original.request();
        if (request == null || !request.hasNonNull("serviceName") || !request.hasNonNull("question")) {
            throw new AgentRunConflictException("Original Run does not contain a retryable request");
        }
        Integer lookback = request.hasNonNull("lookbackMinutes")
                ? request.get("lookbackMinutes").asInt() : null;
        AgentRequest retryRequest = new AgentRequest(
                request.get("serviceName").asText(), request.get("question").asText(), lookback);
        return agentExecutor.execute(retryRequest, taskId, idempotencyKey);
    }
}
