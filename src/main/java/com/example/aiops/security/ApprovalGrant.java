package com.example.aiops.security;

/** Opaque in-process proof that an exact tool call has a consumed approval. */
public final class ApprovalGrant {
    private final String runId;
    private final String toolCallId;
    private final String toolName;
    private final String argumentDigest;
    private final String policyVersion;

    ApprovalGrant(String runId, String toolCallId, String toolName,
                  String argumentDigest, String policyVersion) {
        this.runId = runId;
        this.toolCallId = toolCallId;
        this.toolName = toolName;
        this.argumentDigest = argumentDigest;
        this.policyVersion = policyVersion;
    }

    public boolean matches(String runId, String toolCallId, String toolName) {
        return this.runId.equals(runId) && this.toolCallId.equals(toolCallId)
                && this.toolName.equals(toolName);
    }

    public String argumentDigest() { return argumentDigest; }
    public String policyVersion() { return policyVersion; }
}
