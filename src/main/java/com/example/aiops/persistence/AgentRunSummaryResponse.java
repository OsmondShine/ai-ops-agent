package com.example.aiops.persistence;

import java.time.Instant;

public record AgentRunSummaryResponse(
        String runId, String agentCode, String taskDescription, String status,
        int currentStep, long totalTokens, int totalToolCalls, int attemptNo,
        String retryOfRunId, Instant createdAt, Instant startedAt, Instant completedAt,
        String errorCode) {}
