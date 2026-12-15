package com.example.aiops.persistence;

import java.time.Instant;
import tools.jackson.databind.JsonNode;

public record AgentRunEventResponse(
        long eventId,
        String eventType,
        JsonNode payload,
        Instant createdAt) {
}
