package com.example.aiops.persistence;

import java.time.Instant;

public record AgentRunMessageResponse(
        String messageId,
        int messageNo,
        String stepId,
        String role,
        String content,
        Integer tokenCount,
        Instant createdAt) {
}
