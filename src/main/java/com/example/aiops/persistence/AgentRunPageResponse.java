package com.example.aiops.persistence;

import java.util.List;

public record AgentRunPageResponse(
        List<AgentRunSummaryResponse> items, int page, int size,
        long totalElements, int totalPages) {}
