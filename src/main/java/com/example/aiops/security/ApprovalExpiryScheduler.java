package com.example.aiops.security;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ApprovalExpiryScheduler {
    private final ApprovalService approvals;

    public ApprovalExpiryScheduler(ApprovalService approvals) {
        this.approvals = approvals;
    }

    @Scheduled(fixedDelayString = "${ops.agent.security.expiry-poll-millis:30000}")
    public void expirePendingApprovals() {
        approvals.expirePending();
    }
}
