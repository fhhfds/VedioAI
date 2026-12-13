package com.vedioai.server.highlight.domain;

import java.util.List;

public record HighlightCandidate(
        String candidateId,
        long startMs,
        long endMs,
        String title,
        String reason,
        List<String> keywords) {
}