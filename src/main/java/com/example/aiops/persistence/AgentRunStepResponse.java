package com.example.aiops.persistence;

import java.time.Instant;
import tools.jackson.databind.JsonNode;

public record AgentRunStepResponse(
        String stepId,
        int stepNo,
        String stepType,
        String name,
        String status,
        JsonNode input,
        JsonNode output,
        String errorCode,
        String errorMessage,
        Instant startedAt,
        Instant completedAt,
        Long durationMs) {
}
