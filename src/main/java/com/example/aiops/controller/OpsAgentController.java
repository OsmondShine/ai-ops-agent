package com.example.aiops.controller;

import com.example.aiops.agent.AgentExecutor;
import com.example.aiops.agent.AgentRequest;
import com.example.aiops.agent.AgentResponse;
import jakarta.validation.Valid;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/agent")
public class OpsAgentController {

    private final AgentExecutor agentExecutor;

    public OpsAgentController(AgentExecutor agentExecutor) {
        this.agentExecutor = agentExecutor;
    }

    @PostMapping(value = "/diagnose", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public AgentResponse diagnose(@Valid @RequestBody AgentRequest request) {
        return agentExecutor.execute(request);
    }
}
