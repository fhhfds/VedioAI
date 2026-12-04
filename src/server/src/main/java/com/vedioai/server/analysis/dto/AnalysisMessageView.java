package com.vedioai.server.analysis.dto;

import java.util.List;

import com.vedioai.server.analysis.domain.AnalysisEvidence;

public record AnalysisMessageView(
        String role,
        String content,
        List<AnalysisEvidence> evidence,
        String createdAt) {
}