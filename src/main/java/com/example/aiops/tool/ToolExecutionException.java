package com.example.aiops.tool;

public class ToolExecutionException extends RuntimeException {
    public ToolExecutionException(String toolName, String message, Throwable cause) {
        super("Tool '" + toolName + "': " + message, cause);
    }
}
