package com.example.aiops.tool;

import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

public final class ToolArguments {
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

    private ToolArguments() { }

    public static String requiredName(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Missing required argument: " + key);
        }
        String text = value.toString().trim();
        if (!SAFE_NAME.matcher(text).matches()) {
            throw new IllegalArgumentException("Invalid value for argument: " + key);
        }
        return text;
    }

    public static String optionalText(Map<String, Object> args, String key, String fallback) {
        Object value = args.get(key);
        return value == null ? fallback : value.toString().trim();
    }

    public static int boundedLookback(Map<String, Object> args, int maxMinutes) {
        Object value = args.get("lookbackMinutes");
        int minutes;
        try {
            minutes = value == null ? 30 : Integer.parseInt(value.toString());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("lookbackMinutes must be an integer", ex);
        }
        if (minutes < 1 || minutes > maxMinutes) {
            throw new IllegalArgumentException("lookbackMinutes must be between 1 and " + maxMinutes);
        }
        return minutes;
    }

    public static Instant[] timeRange(Map<String, Object> args, int maxMinutes) {
        int minutes = boundedLookback(args, maxMinutes);
        Instant end = Instant.now();
        return new Instant[]{end.minusSeconds(minutes * 60L), end};
    }
}
