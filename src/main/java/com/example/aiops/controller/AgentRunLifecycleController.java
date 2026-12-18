package com.example.aiops.controller;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunLifecycleService;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent")
public class AgentRunLifecycleController {
    private final AgentRunLifecycleService lifecycle;
    private final OpsCallerContextProvider callerContext;

    public AgentRunLifecycleController(AgentRunLifecycleService lifecycle,
                                       OpsCallerContextProvider callerContext) {
        this.lifecycle = lifecycle;
        this.callerContext = callerContext;
    }

    @PostMapping(value="/{taskId}/cancel", produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> cancel(@PathVariable String taskId) {
        ToolExecutionContext caller = callerContext.current();
        boolean accepted = lifecycle.requestCancel(taskId, caller.tenantId(), caller.userId());
        return Map.of("taskId", taskId, "accepted", accepted,
                "message", accepted ? "Cancellation requested; execution stops at a safe checkpoint."
                        : "Run is already in a terminal state.");
    }
}
