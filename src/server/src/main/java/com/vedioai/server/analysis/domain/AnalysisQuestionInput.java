package com.vedioai.server.analysis.domain;

public record AnalysisQuestionInput(
        String displayName,
        long durationMs,
        String goal,
        String model,
        String transcript,
        String reportSummary,
        String question) {
}