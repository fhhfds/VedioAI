package com.vedioai.server.artifact.service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.vedioai.server.artifact.config.ArtifactProperties;
import com.vedioai.server.artifact.dto.ArtifactPage;
import com.vedioai.server.artifact.dto.ArtifactView;
import com.vedioai.server.artifact.exception.ArtifactApiException;
import com.vedioai.server.artifact.repository.ArtifactRepository;
import com.vedioai.server.artifact.repository.ArtifactRepository.ArtifactRow;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class ArtifactService {

    private static final Set<String> KINDS = Set.of(
            "HIGHLIGHT_ZIP", "NARRATION_MP4", "SUBTITLE", "EDL", "AUDIO_MP3", "STUDY_NOTE_MD");

    private final ArtifactRepository repository;
    private final ArtifactProperties properties;

    public ArtifactService(ArtifactRepository repository, ArtifactProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    public void register(
            String ownerId,
            long mediaId,
            String kind,
            String sourceType,
            String sourceUid,
            String objectKey,
            String contentType,
            String fileName,
            long sizeBytes) {

        repository.register(
                ownerId,
                mediaId,
                kind,
                sourceType,
                sourceUid,
                objectKey,
                contentType,
                fileName,
                sizeBytes,
                retentionDeadline());
    }

    public String registerCourseAudio(String ownerId, long workspaceId, String sourceUid, String objectKey,
            String fileName, long sizeBytes) {
        return repository.registerCourseAudio(ownerId, workspaceId, sourceUid, objectKey, fileName, sizeBytes, retentionDeadline());
    }

    public String registerCourseNote(String ownerId, long workspaceId, String sourceUid, String objectKey,
            String fileName, long sizeBytes) {
        return repository.registerCourseNote(ownerId, workspaceId, sourceUid, objectKey, fileName, sizeBytes, retentionDeadline());
    }

    private Timestamp retentionDeadline() {
        return properties.getRetentionDays() <= 0 ? null : Timestamp.from(
                Instant.now().plus(Duration.ofDays(properties.getRetentionDays())));
    }

    public ArtifactPage list(
            String ownerId,
            String kind,
            String mediaId,
            String workspaceId,
            int page,
            int pageSize) {

        String normalizedKind = normalizeKind(kind);
        int safePage = Math.max(1, page);
        int safePageSize = Math.max(1, Math.min(50, pageSize));
        List<ArtifactView> items = repository.list(
                        ownerId, normalizedKind, mediaId, workspaceId, safePage, safePageSize)
                .stream()
                .map(this::view)
                .toList();
        return new ArtifactPage(
                items,
                safePage,
                safePageSize,
                repository.count(ownerId, normalizedKind, mediaId, workspaceId));
    }

    public ArtifactView get(String ownerId, String artifactId) {
        return view(find(ownerId, artifactId));
    }

    public void delete(String ownerId, String artifactId, long expectedVersion) {
        ArtifactRow artifact = find(ownerId, artifactId);
        if (!"READY".equals(artifact.status())) {
            throw new ArtifactApiException(
                    HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "成果不存在");
        }
        if (artifact.version() != expectedVersion) {
            throw conflict();
        }
        if (repository.markDeleted(ownerId, artifactId, expectedVersion) != 1) {
            throw conflict();
        }
    }

    public Download download(String ownerId, String artifactId) {
        ArtifactRow artifact = find(ownerId, artifactId);
        if (!"READY".equals(artifact.status())) {
            throw new ArtifactApiException(
                    HttpStatus.CONFLICT, "ARTIFACT_DELETED", "成果已删除");
        }
        return new Download(
                artifact.objectKey(),
                artifact.sizeBytes(),
                artifact.contentType(),
                artifact.fileName());
    }

    private ArtifactRow find(String ownerId, String artifactId) {
        return repository.find(ownerId, artifactId)
                .orElseThrow(() -> new ArtifactApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "成果不存在"));
    }

    private ArtifactView view(ArtifactRow row) {
        return new ArtifactView(
                row.artifactUid(),
                row.mediaUid(),
                row.mediaName(),
                row.workspaceUid(),
                row.workspaceName(),
                row.kind(),
                row.sourceType(),
                row.sourceUid(),
                row.fileName(),
                row.sizeBytes(),
                row.contentType(),
                row.status(),
                row.version(),
                "READY".equals(row.status()),
                row.createdAt());
    }

    private static String normalizeKind(String kind) {
        if (kind == null || kind.isBlank()) {
            return null;
        }
        String normalized = kind.trim().toUpperCase();
        if (!KINDS.contains(normalized)) {
            throw new ArtifactApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "成果类型无效");
        }
        return normalized;
    }

    private static ArtifactApiException conflict() {
        return new ArtifactApiException(
                HttpStatus.CONFLICT, "REVISION_CONFLICT", "成果已被其他页面修改，请刷新后重试");
    }

    public record Download(
            String objectKey,
            long sizeBytes,
            String contentType,
            String fileName) {
    }
}
