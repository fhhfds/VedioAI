package com.vedioai.server.narration.dto;

import java.util.List;

public record NarrationRevisionView(
        String revisionId,
        int revisionNo,
        String approvalStatus,
        String approvedAt,
        String voice,
        double speed,
        int duckingDb,
        int segmentCount,
        List<NarrationSegmentView> segments,
        String createdAt) {
}