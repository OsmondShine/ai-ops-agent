package com.example.aiops.persistence;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Durable lifecycle states. FAILED/TIMED_OUT may enter RETRY_WAIT; SUCCEEDED/CANCELLED are final. */
public enum AgentRunStatus {
    PENDING, QUEUED, RUNNING, WAITING_APPROVAL, RETRY_WAIT, CANCEL_REQUESTED,
    SUCCEEDED, FAILED, CANCELLED, TIMED_OUT;

    private static final Map<AgentRunStatus, Set<AgentRunStatus>> TRANSITIONS = Map.of(
            PENDING, EnumSet.of(QUEUED, RUNNING, CANCELLED),
            QUEUED, EnumSet.of(RUNNING, CANCEL_REQUESTED, CANCELLED, TIMED_OUT),
            RUNNING, EnumSet.of(WAITING_APPROVAL, RETRY_WAIT, CANCEL_REQUESTED,
                    SUCCEEDED, FAILED, TIMED_OUT),
            WAITING_APPROVAL, EnumSet.of(QUEUED, RUNNING, FAILED, CANCEL_REQUESTED, CANCELLED, TIMED_OUT),
            RETRY_WAIT, EnumSet.of(QUEUED, FAILED, CANCEL_REQUESTED, CANCELLED, TIMED_OUT),
            CANCEL_REQUESTED, EnumSet.of(CANCELLED, TIMED_OUT, FAILED),
            FAILED, EnumSet.of(RETRY_WAIT),
            TIMED_OUT, EnumSet.of(RETRY_WAIT)
    );

    public boolean terminal() {
        return this == SUCCEEDED || this == CANCELLED;
    }

    public boolean canTransitionTo(AgentRunStatus target) {
        return TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public void requireTransitionTo(AgentRunStatus target) {
        if (!canTransitionTo(target)) {
            throw new IllegalStateException("Illegal AgentRun transition: " + this + " -> " + target);
        }
    }
}
