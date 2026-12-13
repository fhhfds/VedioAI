package com.vedioai.server.highlight.dto;

public record HighlightCandidateApplyView(
        HighlightSetView set,
        int added,
        int skipped) {
}