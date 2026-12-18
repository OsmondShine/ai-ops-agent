package com.example.aiops.agent.runtime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ToolResultSanitizer {
    private static final Pattern SECRET_TEXT = Pattern.compile(
            "(?i)(password|passwd|secret|token|api[_-]?key|authorization|cookie)(\\s*[:=]\\s*)[^\\s,;]+");
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i).*(password|passwd|secret|token|api[_-]?key|authorization|cookie).*");
    private final JsonMapper mapper;

    public ToolResultSanitizer(JsonMapper mapper) { this.mapper = mapper; }

    public String sanitize(Object value, int maxBytes) {
        Object safe = sanitizeValue(value, 0);
        try {
            String json = mapper.writeValueAsString(safe);
            if (json.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return json;
            String preview = json.substring(0, Math.min(json.length(), Math.max(128, maxBytes / 3)));
            return mapper.writeValueAsString(Map.of("truncated", true, "preview", preview));
        } catch (JacksonException ex) {
            return "{\"error\":\"tool result serialization failed\"}";
        }
    }

    public String sanitizeJson(String json, int maxBytes) {
        try { return sanitize(mapper.readValue(json, Object.class), maxBytes); }
        catch (JacksonException ex) { throw new IllegalArgumentException("Invalid JSON", ex); }
    }

    private Object sanitizeValue(Object value, int depth) {
        if (value == null || value instanceof Number || value instanceof Boolean) return value;
        if (depth > 8) return "[MAX_DEPTH]";
        if (value instanceof String text) return SECRET_TEXT.matcher(text).replaceAll("$1$2[REDACTED]");
        if (value instanceof Map<?, ?> map) {
            Map<String,Object> safe = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?,?> entry : map.entrySet()) {
                if (count++ >= 100) { safe.put("_truncatedEntries", true); break; }
                String key = String.valueOf(entry.getKey());
                safe.put(key, SECRET_KEY.matcher(key).matches()
                        ? "[REDACTED]" : sanitizeValue(entry.getValue(), depth + 1));
            }
            return safe;
        }
        if (value instanceof Iterable<?> values) {
            List<Object> safe = new ArrayList<>();
            for (Object item : values) {
                if (safe.size() >= 100) { safe.add("[TRUNCATED]"); break; }
                safe.add(sanitizeValue(item, depth + 1));
            }
            return safe;
        }
        return sanitizeValue(String.valueOf(value), depth + 1);
    }
}
