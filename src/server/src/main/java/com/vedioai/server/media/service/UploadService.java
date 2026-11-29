package com.vedioai.server.media.service;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.domain.UploadPartInfo;
import com.vedioai.server.media.domain.UploadSession;
import com.vedioai.server.media.dto.ReceivedPartView;
import com.vedioai.server.media.dto.UploadView;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.UploadRepository;
import com.vedioai.server.media.util.MediaHashes;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UploadService {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[\\x20-\\x7E]{16,128}");

    private final UploadRepository uploadRepository;
    private final MediaProperties properties;

    public UploadService(UploadRepository uploadRepository, MediaProperties properties) {
        this.uploadRepository = uploadRepository;
        this.properties = properties;
    }

    @Transactional
    public Creation create(
            String ownerId,
            String idempotencyKey,
            String filename,
            long sizeBytes,
            String contentType) {

        validateCreate(idempotencyKey, filename, sizeBytes, contentType);
        byte[] requestSha = MediaHashes.sha256(
                filename + "\n" + sizeBytes + "\n" + contentType);

        uploadRepository.ensureGuard(ownerId);
        uploadRepository.lockGuard(ownerId);

        var existing = uploadRepository.findIdempotency(ownerId, idempotencyKey);
        if (existing.isPresent()) {
            if (!MessageDigest.isEqual(existing.get().requestSha(), requestSha)) {
                throw new MediaApiException(
                        HttpStatus.CONFLICT,
                        "IDEMPOTENCY_CONFLICT",
                        "同一 Idempotency-Key 已被不同请求使用");
            }
            UploadSession session = uploadRepository
                    .findSessionById(existing.get().uploadSessionId())
                    .filter(value -> value.ownerId().equals(ownerId))
                    .orElseThrow(() -> new MediaApiException(
                            HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "上传会话不存在"));
            if (isExpired(session)) {
                throw new MediaApiException(
                        HttpStatus.GONE, "UPLOAD_EXPIRED", "上传会话已过期");
            }
            return new Creation(view(session), false);
        }

        if (uploadRepository.countActiveUploads(ownerId) >= properties.getMaxActiveUploads()) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "UPLOAD_LIMIT",
                    "活动上传会话数量已达上限");
        }

        int totalParts = totalParts(sizeBytes, properties.getChunkSizeBytes());
        String uploadUid = "upl_" + UUID.randomUUID().toString().replace("-", "");
        long sessionId = uploadRepository.insertSession(
                uploadUid,
                ownerId,
                filename,
                contentType,
                sizeBytes,
                properties.getChunkSizeBytes(),
                totalParts,
                properties.getPolicyVersion(),
                policySnapshot(),
                properties.getSessionTtl().toSeconds());
        uploadRepository.insertIdempotency(
                ownerId,
                idempotencyKey,
                requestSha,
                sessionId,
                properties.getSessionTtl().toSeconds());

        UploadSession session = uploadRepository.findSessionById(sessionId)
                .orElseThrow(() -> new IllegalStateException("created upload session missing"));
        return new Creation(view(session), true);
    }

    public UploadView get(String ownerId, String uploadUid) {
        UploadSession session = uploadRepository.findSession(ownerId, uploadUid)
                .orElseThrow(() -> notFound());
        if (isExpired(session)) {
            throw new MediaApiException(HttpStatus.GONE, "UPLOAD_EXPIRED", "上传会话已过期");
        }
        return view(session);
    }

    @Transactional
    public void cancel(String ownerId, String uploadUid) {
        UploadSession session = uploadRepository.lockSession(ownerId, uploadUid)
                .orElseThrow(this::notFound);

        if ("CANCELLED".equals(session.status())) {
            return;
        }
        if ("COMPLETING".equals(session.status()) || "COMPLETED".equals(session.status())) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "UPLOAD_STATE_CONFLICT",
                    "已开始完成处理的上传不能取消");
        }
        if (isExpired(session) || "EXPIRED".equals(session.status())) {
            throw new MediaApiException(HttpStatus.GONE, "UPLOAD_EXPIRED", "上传会话已过期");
        }
        if (!"CREATED".equals(session.status()) && !"UPLOADING".equals(session.status())) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT, "UPLOAD_STATE_CONFLICT", "当前上传会话不能取消");
        }

        uploadRepository.markCancelled(session.id());
        uploadRepository.markCancelledFiles(session.id());
    }

    private UploadView view(UploadSession session) {
        List<ReceivedPartView> parts = uploadRepository.parts(session.id()).stream()
                .map(this::partView)
                .toList();
        return new UploadView(
                session.uploadUid(),
                session.status(),
                session.expectedSizeBytes(),
                session.chunkSizeBytes(),
                session.totalParts(),
                properties.getMaxConcurrentParts(),
                session.expiresAt().toString(),
                parts,
                null);
    }

    private ReceivedPartView partView(UploadPartInfo part) {
        return new ReceivedPartView(part.partNo(), part.sizeBytes(), part.sha256());
    }

    private void validateCreate(
            String idempotencyKey,
            String filename,
            long sizeBytes,
            String contentType) {

        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_ARGUMENT",
                    "Idempotency-Key 必须为 16–128 个可打印 ASCII 字符");
        }
        if (filename == null || filename.isBlank() || filename.length() > 255
                || filename.contains("/") || filename.contains("\\")
                || filename.chars().anyMatch(value -> value < 0x20 || value == 0x7F)) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "文件名不合法");
        }
        if (sizeBytes < 1) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "sizeBytes 必须大于 0");
        }
        if (sizeBytes > properties.getMaxFileBytes()) {
            throw new MediaApiException(
                    HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE", "文件超过允许大小");
        }
        if (contentType == null || contentType.isBlank() || contentType.length() > 100) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "contentType 不合法");
        }

        int dot = filename.lastIndexOf('.');
        String extension = dot < 0 ? "" : filename.substring(dot + 1).toLowerCase();
        if (!properties.getAllowedExtensions().contains(extension)) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_ARGUMENT",
                    "仅支持 " + String.join(", ", properties.getAllowedExtensions()) + " 文件");
        }
    }

    private boolean isExpired(UploadSession session) {
        return session.expiresAt().isBefore(Instant.now());
    }

    private int totalParts(long sizeBytes, int chunkSizeBytes) {
        long total = (sizeBytes + chunkSizeBytes - 1) / chunkSizeBytes;
        if (total > Integer.MAX_VALUE) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "分片数量过大");
        }
        return (int) total;
    }

    private String policySnapshot() {
        return "{\"policyVersion\":\"" + escape(properties.getPolicyVersion())
                + "\",\"maxFileBytes\":" + properties.getMaxFileBytes()
                + ",\"maxVideoDurationMs\":" + properties.getMaxVideoDurationMs()
                + ",\"chunkSizeBytes\":" + properties.getChunkSizeBytes() + "}";
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "上传会话不存在");
    }

    public record Creation(UploadView view, boolean created) {
    }
}