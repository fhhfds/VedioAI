package com.vedioai.server.analysis.domain;

import java.util.List;

public record AnalysisAnswer(String content, List<AnalysisEvidence> evidence) {
}