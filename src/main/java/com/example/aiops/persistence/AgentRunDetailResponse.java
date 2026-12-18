package com.example.aiops.persistence;

import java.time.Instant;
import java.util.List;
import tools.jackson.databind.JsonNode;

public record AgentRunDetailResponse(
        String runId,
        String agentCode,
        String taskDescription,
        JsonNode request,
        String status,
        int currentStep,
        int maxSteps,
        long totalTokens,
        int totalToolCalls,
        boolean cancelRequested,
        String retryOfRunId,
        int attemptNo,
        int recoveryCount,
        Instant deadlineAt,
        Instant retryAt,
        String finalAnswer,
        String errorCode,
        String errorMessage,
        long version,
        Instant createdAt,
        Instant startedAt,
        Instant completedAt,
        Instant updatedAt,
        List<AgentRunStepResponse> steps,
        boolean stepsTruncated,
        List<AgentRunMessageResponse> messages,
        boolean messagesTruncated,
        List<AgentRunEventResponse> events,
        boolean eventsTruncated) {
}
