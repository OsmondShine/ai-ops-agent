package com.example.aiops.persistence;

/** A lifecycle command conflicts with the current durable Run state. */
public final class AgentRunConflictException extends RuntimeException {
    public AgentRunConflictException(String message) {
        super(message);
    }
}
