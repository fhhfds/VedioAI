package com.vedioai.server.analysis.domain;

public record AnalysisInput(
        String displayName,
        long durationMs,
        Integer width,
        Integer height,
        String goal,
        String model,
        String transcript) {
}