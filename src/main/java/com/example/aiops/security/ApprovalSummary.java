package com.example.aiops.security;

import java.time.Instant;

public record ApprovalSummary(
        String approvalId,
        String runId,
        String requesterUserId,
        String toolName,
        String riskLevel,
        String environment,
        String targetResource,
        String argumentDigest,
        String sanitizedArguments,
        int requiredApprovals,
        int approvalCount,
        String status,
        Instant requestedAt,
        Instant expiresAt) {
}
