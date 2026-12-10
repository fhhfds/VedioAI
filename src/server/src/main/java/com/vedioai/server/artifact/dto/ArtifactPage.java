package com.vedioai.server.artifact.dto;

import java.util.List;

public record ArtifactPage(
        List<ArtifactView> items,
        int page,
        int pageSize,
        long total) {
}