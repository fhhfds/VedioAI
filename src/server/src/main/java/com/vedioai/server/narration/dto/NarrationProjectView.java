package com.vedioai.server.narration.dto;

import java.util.List;

public record NarrationProjectView(
        String projectId,
        String mediaId,
        String status,
        long revision,
        String voice,
        double speed,
        int duckingDb,
        String scriptSource,
        String scriptNote,
        String scriptError,
        List<NarrationSegmentView> segments,
        String createdAt,
        String updatedAt) {
}