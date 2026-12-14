package com.example.aiops.agent;

import java.time.Instant;

public record AgentResponse(
        String taskId,
        String serviceName,
        String environment,
        int lookbackMinutes,
        String answer,
        Instant createdAt) {
}
