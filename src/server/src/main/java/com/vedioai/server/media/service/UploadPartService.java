package com.vedioai.server.media.service;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

import com.vedioai.server.media.domain.UploadPartInfo;
import com.vedioai.server.media.domain.UploadSession;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.repository.UploadRepository;
import com.vedioai.server.media.storage.FileStore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class UploadPartService {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final UploadRepository uploadRepository;
    private final FileStore fileStore;

    public UploadPartService(UploadRepository uploadRepository, FileStore fileStore) {
        this.uploadRepository = uploadRepository;
        this.fileStore = fileStore;
    }

    public PartResult store(
            String ownerId,
            String uploadUid,
            int partNo,
            String expectedSha256,
            long contentLength,
            InputStream input) {

        if (expectedSha256 == null || !SHA256.matcher(expectedSha256).matches()) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_ARGUMENT",
                    "X-Part-SHA256 必须为 64 位小写十六进制");
        }

        UploadSession session = uploadRepository.findSession(ownerId, uploadUid)
                .orElseThrow(this::notFound);
        if (session.expiresAt().isBefore(Instant.now())) {
            throw new MediaApiException(HttpStatus.GONE, "UPLOAD_EXPIRED", "上传会话已过期");
        }
        if (!"CREATED".equals(session.status()) && !"UPLOADING".equals(session.status())) {
            throw new MediaApiException(
                    HttpStatus.CONFLICT,
                    "UPLOAD_STATE_CONFLICT",
                    "当前上传会话状态不接受分片");
        }
        if (partNo < 0 || partNo >= session.totalParts()) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "partNo 超出会话范围");
        }

        long expectedBytes = expectedPartBytes(session, partNo);
        if (contentLength >= 0 && contentLength != expectedBytes) {
            throw new MediaApiException(
                    HttpStatus.BAD_REQUEST,
                    "PART_SIZE_INVALID",
                    "分片 Content-Length 与预期长度不一致",
                    java.util.Map.of("expected", expectedBytes, "actual", contentLength));
        }

        UploadPartInfo existing = uploadRepository.findPart(session.id(), partNo).orElse(null);
        if (existing != null) {
            if (existing.sizeBytes() == expectedBytes && existing.sha256().equals(expectedSha256)) {
                return new PartResult(existing, false);
            }
            throw partConflict();
        }

        FileStore.StoredObject stored;
        try {
            stored = fileStore.storePart(
                    uploadUid,
                    partNo,
                    input,
                    expectedBytes,
                    expectedSha256);
        } catch (IOException exception) {
            throw new MediaApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "STORAGE_UNAVAILABLE",
                    "文件存储暂时不可用");
        }

        try {
            UploadRepository.PartCommitResult commit = uploadRepository.commitPart(
                    ownerId,
                    uploadUid,
                    partNo,
                    expectedBytes,
                    fileStore.storageProfile(),
                    stored.objectKey(),
                    HexFormat.of().parseHex(stored.sha256()),
                    UUID.randomUUID().toString());
            if (!commit.created()) {
                fileStore.delete(stored.objectKey());
            }
            return new PartResult(commit.part(), commit.created());
        } catch (RuntimeException exception) {
            fileStore.delete(stored.objectKey());
            throw exception;
        }
    }

    private long expectedPartBytes(UploadSession session, int partNo) {
        long offset = (long) partNo * session.chunkSizeBytes();
        return Math.min(session.chunkSizeBytes(), session.expectedSizeBytes() - offset);
    }

    private MediaApiException notFound() {
        return new MediaApiException(
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "上传会话不存在");
    }

    private MediaApiException partConflict() {
        return new MediaApiException(
                HttpStatus.CONFLICT,
                "UPLOAD_PART_CONFLICT",
                "该分片已接收，但本次内容与原记录不一致");
    }

    public record PartResult(UploadPartInfo part, boolean created) {
    }
}