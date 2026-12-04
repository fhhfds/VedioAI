package com.vedioai.server.analysis.dto;

public record AnalysisSummaryView(
        String analysisId,
        String mediaId,
        String goal,
        String model,
        String status,
        String stage,
        int messageCount,
        String createdAt,
        String updatedAt) {
}