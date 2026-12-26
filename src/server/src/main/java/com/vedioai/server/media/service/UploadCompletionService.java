package com.vedioai.server.media.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.vedioai.server.common.mq.MqJobTypes;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.OutboxService;
import com.vedioai.server.media.domain.UploadPartAsset;
import com.vedioai.server.media.domain.UploadSession;
import com.vedioai.server.media.dto.UploadCompletionView;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.MediaIngestRepository;
import com.vedioai.server.media.repository.UploadRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UploadCompletionService {

    private final UploadRepository uploadRepository;
    private final MediaIngestRepository mediaIngestRepository;
    private final OutboxService outboxService;

    public UploadCompletionService(
            UploadRepository uploadRepository,
            MediaIngestRepository mediaIngestRepository,
            OutboxService outboxService) {

        this.uploadRepository = uploadRepository;
        this.mediaIngestRepository = mediaIngestRepository;
        this.outboxService = outboxService;
    }

    @Transactional
    public Completion complete(String ownerId, String uploadUid) {
        UploadSession session = uploadRepository.lockSession(ownerId, uploadUid)
                .orElseThrow(this::notFound);

        if ("COMPLETING".equals(session.status()) || "COMPLETED".equals(session.status())) {
            var existing = mediaIngestRepository.findCompletion(session.id())
                    .orElseThrow(() -> new IllegalStateException("completed upload has no media"));
            return new Completion(new UploadCompletionView(
                    uploadUid,
                    session.status(),
                    existing.mediaId(),
                    existing.jobId()), false);
        }
        if (session.expiresAt().isBefore(Instant.now()) || "EXPIRED".equals(session.status())) {
            throw new MediaApiException(HttpStatus.GONE, "UPLOAD_EXPIRED", "上传会话已过期");
        }
        if (!"CREATED".equals(session.status()) && !"UPLOADING".equals(session.status())) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "UPLOAD_STATE_CONFLICT", "当前上传会话不能完成");
        }

        List<UploadPartAsset> parts = uploadRepository.partAssets(session.id());
        List<Integer> missing = missingParts(session, parts);
        long bytes = parts.stream().mapToLong(UploadPartAsset::sizeBytes).sum();
        if (!missing.isEmpty() || parts.size() != session.totalParts()
                || bytes != session.expectedSizeBytes()) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "UPLOAD_INCOMPLETE",
                    "分片尚未全部上传完成",
                    java.util.Map.of(
                            "missingPartNos", missing,
                            "receivedBytes", bytes,
                            "expectedBytes", session.expectedSizeBytes()));
        }

        String mediaUid = "med_" + UUID.randomUUID().toString().replace("-", "");
        String jobUid = "job_" + UUID.randomUUID().toString().replace("-", "");
        long mediaId = mediaIngestRepository.insertMedia(
                mediaUid,
                ownerId,
                session.id(),
                session.originalName(),
                session.expectedSizeBytes());
        mediaIngestRepository.insertJob(jobUid, ownerId, mediaId, 1);
        mediaIngestRepository.markCompleting(session.id());
        outboxService.enqueue(MqRoutes.MEDIA_INGEST, MqJobTypes.MEDIA_INGEST, jobUid);

        return new Completion(new UploadCompletionView(
                uploadUid,
                "COMPLETING",
                mediaUid,
                jobUid), true);
    }

    private List<Integer> missingParts(UploadSession session, List<UploadPartAsset> parts) {
        Set<Integer> received = new HashSet<>();
        for (UploadPartAsset part : parts) {
            received.add(part.partNo());
        }
        List<Integer> missing = new ArrayList<>();
        for (int partNo = 0; partNo < session.totalParts(); partNo++) {
            if (!received.contains(partNo)) {
                missing.add(partNo);
            }
        }
        return missing;
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "上传会话不存在");
    }

    public record Completion(UploadCompletionView view, boolean accepted) {
    }
}