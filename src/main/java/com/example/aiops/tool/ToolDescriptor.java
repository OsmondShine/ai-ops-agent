package com.example.aiops.tool;

import java.time.Duration;
import java.util.Set;

public record ToolDescriptor(
        String name,
        String description,
        ToolRiskLevel riskLevel,
        Set<String> requiredPermissions,
        Duration timeout) {
}
