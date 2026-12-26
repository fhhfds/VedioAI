package com.vedioai.server.media.service;

import java.time.Instant;
import java.util.List;

import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.MediaDeleteRepository;
import com.vedioai.server.media.repository.MediaDeleteRepository.LockedMedia;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.study.service.StudyIndexService;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MediaDeleteService {

    private final MediaDeleteRepository deleteRepository;
    private final MediaTranscriptRepository transcriptRepository;
    private final LogicalCache logicalCache;
    private final StudyIndexService studyIndexService;

    public MediaDeleteService(
            MediaDeleteRepository deleteRepository,
            MediaTranscriptRepository transcriptRepository,
            LogicalCache logicalCache,
            StudyIndexService studyIndexService) {

        this.deleteRepository = deleteRepository;
        this.transcriptRepository = transcriptRepository;
        this.logicalCache = logicalCache;
        this.studyIndexService = studyIndexService;
    }

    @Transactional
    public void delete(String ownerId, String mediaId, long expectedVersion) {
        LockedMedia media = deleteRepository.lock(ownerId, mediaId)
                .orElseThrow(this::notFound);

        if ("DELETED".equals(media.status())) {
            if (media.tombstoneRetainUntil() != null
                    && media.tombstoneRetainUntil().isAfter(Instant.now())) {
                return;
            }
            throw notFound();
        }
        if (!"READY".equals(media.status()) && !"FAILED".equals(media.status())) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "MEDIA_IN_USE",
                    "素材仍在处理中",
                    java.util.Map.of("blockers", List.of("PROCESSING")));
        }
        if (media.version() != expectedVersion) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "VERSION_CONFLICT", "素材版本已变化");
        }
        if (deleteRepository.activeJob(media.id()).isPresent()) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "MEDIA_IN_USE",
                    "素材仍有活动任务",
                    java.util.Map.of("blockers", List.of("JOB")));
        }

        if (deleteRepository.markDeleted(media.id(), expectedVersion) != 1) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "VERSION_CONFLICT", "素材版本已变化");
        }
        transcriptRepository.deleteForMedia(media.id());
        studyIndexService.onMediaDeleted(ownerId, media.id(), mediaId);
        logicalCache.evict(CacheKeys.mediaDetail(ownerId, mediaId));
        if (media.fileAssetId() != null) {
            deleteRepository.markAssetForCleanup(media.fileAssetId());
        }
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在");
    }
}