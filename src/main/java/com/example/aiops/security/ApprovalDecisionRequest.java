package com.example.aiops.security;

import jakarta.validation.constraints.Size;

public record ApprovalDecisionRequest(@Size(max = 512) String reason) {
}
