package com.example.aiops.agent;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record AgentRequest(
        @NotBlank String serviceName,
        @NotBlank String question,
        @Min(1) @Max(120) Integer lookbackMinutes) {
}
