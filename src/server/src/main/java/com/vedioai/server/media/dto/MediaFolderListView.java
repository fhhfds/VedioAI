package com.vedioai.server.media.dto;

import java.util.List;

public record MediaFolderListView(
        List<MediaFolderView> items,
        long unfiledCount,
        long totalCount) {
}