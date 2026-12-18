package com.example.aiops.agent.runtime;

/** Marks failures originating from one LLM provider invocation, not Runtime persistence or policy code. */
public final class LlmInvocationException extends RuntimeException {
    public LlmInvocationException(String message, Throwable cause) {
        super(message, cause);
    }
}
