package com.example.aiops.persistence;
import java.time.Instant;
import tools.jackson.databind.JsonNode;
public record AgentRunMessageResponse(
        String messageId, int messageNo, String stepId, String role, String content,
        Integer tokenCount, Instant createdAt, String toolCallId, String toolName,
        JsonNode toolCalls, JsonNode metadata, String provider, String model,
        String finishReason, Integer promptTokens, Integer completionTokens) {
}
