package com.example.aiops.controller;

import com.example.aiops.agent.AgentExecutor;
import com.example.aiops.agent.AgentRequest;
import com.example.aiops.agent.AgentResponse;
import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunDetailResponse;
import com.example.aiops.persistence.AgentRunQueryService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent")
public class OpsAgentController {

    private final AgentExecutor agentExecutor;
    private final AgentRunQueryService runQueryService;
    private final OpsCallerContextProvider contextProvider;

    public OpsAgentController(AgentExecutor agentExecutor,
                              AgentRunQueryService runQueryService,
                              OpsCallerContextProvider contextProvider) {
        this.agentExecutor = agentExecutor;
        this.runQueryService = runQueryService;
        this.contextProvider = contextProvider;
    }

    @PostMapping(value = "/diagnose", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentResponse diagnose(@Valid @RequestBody AgentRequest request) {
        return agentExecutor.execute(request);
    }

    /**
     * Ownership is derived from the authenticated caller, never from query parameters.
     * Cross-user and cross-tenant task IDs both return 404 to prevent ID enumeration.
     */
    @GetMapping(value = "/{taskId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentRunDetailResponse getTask(@PathVariable String taskId) {
        ToolExecutionContext caller = contextProvider.current();
        return runQueryService.getRunDetail(taskId, caller.tenantId(), caller.userId());
    }
}
