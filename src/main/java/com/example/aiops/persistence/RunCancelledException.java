package com.example.aiops.persistence;

/** Signals cooperative cancellation at an Agent Runtime checkpoint. */
public final class RunCancelledException extends RuntimeException {
    public RunCancelledException(String runId) {
        super("Agent run was cancelled: " + runId);
    }
}
