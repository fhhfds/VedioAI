package com.vedioai.server.analysis.dto;

import java.util.List;

import com.vedioai.server.analysis.domain.AnalysisReport;

public record AnalysisRunView(
        String analysisId,
        String mediaId,
        String goal,
        String model,
        String status,
        String stage,
        AnalysisReport report,
        List<AnalysisMessageView> messages,
        String failureCode,
        String failureMessage,
        String createdAt,
        String updatedAt) {
}