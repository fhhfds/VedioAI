package com.vedioai.server.highlight.domain;

public record HighlightCandidateInput(
        String displayName,
        long durationMs,
        String transcript,
        String summary,
        int requestedCount) {
}