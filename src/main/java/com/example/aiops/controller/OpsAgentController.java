package com.example.aiops.controller;

import com.example.aiops.agent.AgentExecutor;
import com.example.aiops.agent.AgentRequest;
import com.example.aiops.agent.AgentResponse;
import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.security.PermissionGuard;
import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.distributed.AgentRunSubmitService;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.annotation.Value;
import com.example.aiops.persistence.AgentRunDetailResponse;
import com.example.aiops.persistence.AgentRunQueryService;
import com.example.aiops.persistence.AgentRunPageResponse;
import com.example.aiops.persistence.AgentRunAlreadySubmittedException;
import com.example.aiops.persistence.AgentRunConflictException;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent")
public class OpsAgentController {

    private final AgentExecutor agentExecutor;
    private final AgentRunQueryService runQueryService;
    private final OpsCallerContextProvider contextProvider;
    private final AgentRunSubmitService submitService;
    private final AgentProperties properties;
    private final boolean distributedEnabled;
    private final PermissionGuard permissions;

    public OpsAgentController(AgentExecutor agentExecutor,
                              AgentRunQueryService runQueryService,
                              OpsCallerContextProvider contextProvider,
                              AgentRunSubmitService submitService, AgentProperties properties,
                              @Value("${ops.agent.distributed.enabled:false}") boolean distributedEnabled,
                              PermissionGuard permissions) {
        this.agentExecutor = agentExecutor;
        this.runQueryService = runQueryService;
        this.contextProvider = contextProvider;
        this.submitService = submitService;
        this.properties = properties;
        this.distributedEnabled = distributedEnabled;
        this.permissions = permissions;
    }

    @PostMapping(value = "/diagnose", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentResponse diagnose(@Valid @RequestBody AgentRequest request,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        ToolExecutionContext authenticatedCaller = contextProvider.current();
        permissions.require(authenticatedCaller, "OPS_AGENT_EXECUTE");
        try {
            return agentExecutor.execute(request, null, idempotencyKey);
        } catch (AgentRunAlreadySubmittedException duplicate) {
            ToolExecutionContext caller = contextProvider.current();
            AgentRunDetailResponse existing = runQueryService.getRunDetail(
                    duplicate.runId(), caller.tenantId(), caller.userId());
            if ("SUCCEEDED".equals(existing.status()) && existing.request() != null) {
                return new AgentResponse(existing.runId(),
                        existing.request().path("serviceName").asText(),
                        existing.request().path("environment").asText(),
                        existing.request().path("lookbackMinutes").asInt(),
                        existing.finalAnswer(), existing.createdAt());
            }
            throw new AgentRunConflictException("Idempotent request already exists; runId=" + duplicate.runId());
        }
    }


    /** Asynchronous distributed submission; the Run and Outbox row commit atomically. */
    @PostMapping(value = "/diagnose/async", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> diagnoseAsync(@Valid @RequestBody AgentRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        if (!distributedEnabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Distributed execution is disabled; set AGENT_DISTRIBUTED_ENABLED=true");
        ToolExecutionContext caller = contextProvider.current();
        permissions.require(caller, "OPS_AGENT_EXECUTE");
        caller.requireService(request.serviceName());
        int lookback = request.lookbackMinutes() == null
                ? properties.getDefaultLookbackMinutes() : request.lookbackMinutes();
        if (lookback < 1 || lookback > properties.getMaxLookbackMinutes()) {
            throw new IllegalArgumentException("lookbackMinutes out of allowed range");
        }
        ToolExecutionContext executionContext = caller.withMaxLookbackMinutes(lookback);
        AgentRunSubmitService.Submission submission = submitService.submit(executionContext, request.serviceName(),
                request.question(), lookback, Instant.now().plusSeconds(properties.getMaxExecutionSeconds()), idempotencyKey);
        String runId = submission.runId();
        AgentRunDetailResponse existing = runQueryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "taskId", runId, "status", existing.status(), "idempotentReplay", submission.replay(),
                "statusUrl", "/api/ops/agent/" + runId,
                "message", "Run accepted and queued for distributed execution"));
    }

    @GetMapping(value = "/runs", produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentRunPageResponse listRuns(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status) {
        ToolExecutionContext caller = contextProvider.current();
        permissions.require(caller, "OPS_RUN_READ");
        return runQueryService.listRuns(caller.tenantId(), caller.userId(), status, page, size);
    }

    /**
     * Ownership is derived from the authenticated caller, never from query parameters.
     * Cross-user and cross-tenant task IDs both return 404 to prevent ID enumeration.
     */
    @GetMapping(value = "/{taskId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentRunDetailResponse getTask(@PathVariable String taskId) {
        ToolExecutionContext caller = contextProvider.current();
        permissions.require(caller, "OPS_RUN_READ");
        return runQueryService.getRunDetail(taskId, caller.tenantId(), caller.userId());
    }
}
