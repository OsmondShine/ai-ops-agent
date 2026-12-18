package com.example.aiops.persistence;

/** Signals that an idempotent submission already owns an existing Run. */
public final class AgentRunAlreadySubmittedException extends RuntimeException {
    private final String runId;

    public AgentRunAlreadySubmittedException(String runId) {
        super("An equivalent request has already been submitted");
        this.runId = runId;
    }

    public String runId() {
        return runId;
    }
}
