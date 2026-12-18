package com.example.aiops.persistence;

/** Signals that the durable Run deadline has elapsed. */
public final class RunTimedOutException extends RuntimeException {
    public RunTimedOutException(String runId) {
        super("Agent run deadline exceeded: " + runId);
    }
}
