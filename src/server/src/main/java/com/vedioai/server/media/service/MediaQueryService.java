package com.vedioai.server.media.service;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.common.error.InvalidRequestException;
import com.vedioai.server.common.error.ResourceNotFoundException;
import com.vedioai.server.media.dto.MediaDetailView;
import com.vedioai.server.media.dto.MediaPageView;
import com.vedioai.server.media.repository.MediaFolderRepository;
import com.vedioai.server.media.repository.MediaQueryRepository;

import org.springframework.stereotype.Service;

@Service
public class MediaQueryService {

    private static final Set<String> FILTERABLE_STATUSES = Set.of(
            "PROBE_PENDING", "READY", "FAILED");
    private static final Set<String> SORTS = Set.of("CREATED_DESC", "NAME_ASC");
    private static final String UNFILED_FILTER = "UNFILED";

    private final MediaQueryRepository mediaQueryRepository;
    private final MediaFolderRepository folderRepository;
    private final LogicalCache logicalCache;

    public MediaQueryService(
            MediaQueryRepository mediaQueryRepository,
            MediaFolderRepository folderRepository,
            LogicalCache logicalCache) {

        this.mediaQueryRepository = mediaQueryRepository;
        this.folderRepository = folderRepository;
        this.logicalCache = logicalCache;
    }

    public MediaPageView list(
            String ownerId,
            String query,
            String status,
            String folderId,
            int page,
            int pageSize,
            String sort) {

        String normalizedQuery = normalizeQuery(query);
        String normalizedStatus = normalizeStatus(status);
        String normalizedSort = normalizeSort(sort);
        String normalizedFolder = normalizeFolderId(folderId);

        Long folderDbId = null;
        boolean unfiledOnly = false;
        if (normalizedFolder != null) {
            if (UNFILED_FILTER.equals(normalizedFolder)) {
                unfiledOnly = true;
            } else {
                Optional<Long> resolved = folderRepository.findFolderId(
                        ownerId, normalizedFolder);
                if (resolved.isEmpty()) {
                    return new MediaPageView(List.of(), page, pageSize, 0);
                }
                folderDbId = resolved.get();
            }
        }

        MediaQueryRepository.Page result = mediaQueryRepository.list(
                ownerId,
                normalizedQuery,
                normalizedStatus,
                folderDbId,
                unfiledOnly,
                page,
                pageSize,
                normalizedSort);

        return new MediaPageView(result.items(), page, pageSize, result.total());
    }

    public MediaDetailView detail(String ownerId, String mediaId) {
        return logicalCache.get(
                        CacheKeys.mediaDetail(ownerId, mediaId),
                        MediaDetailView.class,
                        () -> mediaQueryRepository.find(ownerId, mediaId))
                .orElseThrow(ResourceNotFoundException::new);
    }

    private String normalizeQuery(String query) {
        if (query == null) {
            return null;
        }
        String normalized = query.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.codePointCount(0, normalized.length()) > 100) {
            throw new InvalidRequestException("q 最长 100 个字符");
        }
        return normalized;
    }

    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase();
        if (!FILTERABLE_STATUSES.contains(normalized)) {
            throw new InvalidRequestException("status 必须为 PROBE_PENDING、READY 或 FAILED");
        }
        return normalized;
    }

    private String normalizeFolderId(String folderId) {
        if (folderId == null) {
            return null;
        }
        String normalized = folderId.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.codePointCount(0, normalized.length()) > 128) {
            throw new InvalidRequestException("folderId 最长 128 个字符");
        }
        if (UNFILED_FILTER.equalsIgnoreCase(normalized)) {
            return UNFILED_FILTER;
        }
        return normalized;
    }

    private String normalizeSort(String sort) {
        if (sort == null || sort.isBlank()) {
            return "CREATED_DESC";
        }
        String normalized = sort.trim().toUpperCase();
        if (!SORTS.contains(normalized)) {
            throw new InvalidRequestException("sort 必须为 CREATED_DESC 或 NAME_ASC");
        }
        return normalized;
    }
}