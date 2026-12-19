package com.example.aiops.security;

public final class ApprovalRequiredException extends RuntimeException {
    private final String approvalId;

    public ApprovalRequiredException(String approvalId) {
        super("Human approval is required: " + approvalId);
        this.approvalId = approvalId;
    }

    public String approvalId() { return approvalId; }
}
