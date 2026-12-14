package com.example.aiops.context;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public record ToolExecutionContext(
        String tenantId,
        String userId,
        String environment,
        Set<String> permissions,
        Set<String> allowedNamespaces,
        Set<String> allowedServices,
        int maxLookbackMinutes,
        String taskId) {

    public static ToolExecutionContext from(Map<String, Object> context) {
        return new ToolExecutionContext(
                string(context.get("tenantId"), "unknown-tenant"),
                string(context.get("userId"), "unknown-user"),
                string(context.get("environment"), "dev"),
                stringSet(context.get("permissions")),
                stringSet(context.get("allowedNamespaces")),
                stringSet(context.get("allowedServices")),
                integer(context.get("maxLookbackMinutes"), 30),
                string(context.get("taskId"), "")
        );
    }

    public Map<String, Object> toMap() {
        return Map.of(
                "tenantId", tenantId,
                "userId", userId,
                "environment", environment,
                "permissions", permissions,
                "allowedNamespaces", allowedNamespaces,
                "allowedServices", allowedServices,
                "maxLookbackMinutes", maxLookbackMinutes,
                "taskId", taskId
        );
    }

    public void requireService(String serviceName) {
        if (!allowedServices.contains(serviceName)) {
            throw new SecurityException("Service is outside the caller's allowed scope: " + serviceName);
        }
    }

    public ToolExecutionContext withMaxLookbackMinutes(int lookbackMinutes) {
        return new ToolExecutionContext(tenantId, userId, environment, permissions,
                allowedNamespaces, allowedServices, lookbackMinutes, taskId);
    }

    public ToolExecutionContext withTaskId(String newTaskId) {
        return new ToolExecutionContext(tenantId, userId, environment, permissions,
                allowedNamespaces, allowedServices, maxLookbackMinutes, newTaskId);
    }

    private static int integer(Object value, int fallback) {
        if (value == null) return fallback;
        try { return Integer.parseInt(value.toString()); }
        catch (NumberFormatException ex) { return fallback; }
    }

    private static String string(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    private static Set<String> stringSet(Object value) {
        if (value instanceof Collection<?> collection) {
            return collection.stream().map(Object::toString).collect(Collectors.toUnmodifiableSet());
        }
        if (value instanceof String text && !text.isBlank()) {
            return java.util.Arrays.stream(text.split(","))
                    .map(String::trim)
                    .filter(item -> !item.isBlank())
                    .collect(Collectors.toUnmodifiableSet());
        }
        return Set.of();
    }
}
