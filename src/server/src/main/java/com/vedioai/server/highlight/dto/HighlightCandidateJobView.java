package com.vedioai.server.highlight.dto;

import java.util.List;

import com.vedioai.server.highlight.domain.HighlightCandidate;

public record HighlightCandidateJobView(
        String jobId,
        String mediaId,
        String status,
        String stage,
        int requestedCount,
        int actualCount,
        String source,
        List<HighlightCandidate> candidates,
        String failureCode,
        String failureMessage,
        String createdAt,
        String updatedAt) {
}