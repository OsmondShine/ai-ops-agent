package com.example.aiops.persistence;

public class AgentRunNotFoundException extends RuntimeException {

    public AgentRunNotFoundException(String runId) {
        super("Agent run not found: " + runId);
    }
}
