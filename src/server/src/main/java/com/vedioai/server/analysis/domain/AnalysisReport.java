package com.vedioai.server.analysis.domain;

import java.util.List;

public record AnalysisReport(
        String summary,
        List<String> keyPoints,
        List<AnalysisEvidence> evidence,
        List<String> gaps) {
}