package com.vedioai.server.media.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.domain.UploadPartInfo;
import com.vedioai.server.media.domain.UploadSession;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class UploadRepository {

    private final JdbcTemplate jdbcTemplate;

    public UploadRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void ensureGuard(String ownerId) {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) "
                        + "ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);
    }

    public void lockGuard(String ownerId) {
        jdbcTemplate.queryForObject(
                "SELECT owner_id FROM owner_media_guard WHERE owner_id = ? FOR UPDATE",
                String.class,
                ownerId);
    }

    public int countActiveUploads(String ownerId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM upload_session
                WHERE owner_id = ?
                  AND status IN ('CREATED','UPLOADING','COMPLETING')
                  AND expires_at > UTC_TIMESTAMP(3)
                """,
                Integer.class,
                ownerId);
        return count == null ? 0 : count;
    }

    public Optional<IdempotencyRecord> findIdempotency(String ownerId, String key) {
        List<IdempotencyRecord> rows = jdbcTemplate.query(
                """
                SELECT upload_session_id, request_sha256
                FROM idempotency_record
                WHERE owner_id = ? AND operation = 'UPLOAD_INIT' AND idempotency_key = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getLong("upload_session_id"),
                        rs.getBytes("request_sha256")),
                ownerId,
                key);
        return rows.stream().findFirst();
    }

    public Optional<UploadSession> findSessionById(long id) {
        List<UploadSession> rows = jdbcTemplate.query(
                "SELECT * FROM upload_session WHERE id = ?",
                (rs, rowNum) -> session(rs),
                id);
        return rows.stream().findFirst();
    }

    public Optional<UploadSession> findSession(String ownerId, String uploadUid) {
        List<UploadSession> rows = jdbcTemplate.query(
                "SELECT * FROM upload_session WHERE owner_id = ? AND upload_uid = ?",
                (rs, rowNum) -> session(rs),
                ownerId,
                uploadUid);
        return rows.stream().findFirst();
    }

    public Optional<UploadSession> lockSession(String ownerId, String uploadUid) {
        List<UploadSession> rows = jdbcTemplate.query(
                "SELECT * FROM upload_session WHERE owner_id = ? AND upload_uid = ? FOR UPDATE",
                (rs, rowNum) -> session(rs),
                ownerId,
                uploadUid);
        return rows.stream().findFirst();
    }

    public List<UploadPartInfo> parts(long sessionId) {
        return jdbcTemplate.query(
                """
                SELECT up.part_no, fa.actual_size_bytes, fa.sha256
                FROM upload_part up
                JOIN file_asset fa ON fa.id = up.file_asset_id
                WHERE up.upload_session_id = ?
                ORDER BY up.part_no
                """,
                (rs, rowNum) -> new UploadPartInfo(
                        rs.getInt("part_no"),
                        rs.getLong("actual_size_bytes"),
                        com.vedioai.server.media.util.MediaHashes.hex(rs.getBytes("sha256"))),
                sessionId);
    }

    public List<com.vedioai.server.media.domain.UploadPartAsset> partAssets(long sessionId) {
        return jdbcTemplate.query(
                """
                SELECT up.part_no, fa.actual_size_bytes, fa.sha256, fa.object_key
                FROM upload_part up
                JOIN file_asset fa ON fa.id = up.file_asset_id
                WHERE up.upload_session_id = ?
                ORDER BY up.part_no
                """,
                (rs, rowNum) -> new com.vedioai.server.media.domain.UploadPartAsset(
                        rs.getInt("part_no"),
                        rs.getLong("actual_size_bytes"),
                        com.vedioai.server.media.util.MediaHashes.hex(rs.getBytes("sha256")),
                        rs.getString("object_key")),
                sessionId);
    }

    public Optional<UploadPartInfo> findPart(long sessionId, int partNo) {
        List<UploadPartInfo> rows = jdbcTemplate.query(
                """
                SELECT up.part_no, fa.actual_size_bytes, fa.sha256
                FROM upload_part up
                JOIN file_asset fa ON fa.id = up.file_asset_id
                WHERE up.upload_session_id = ? AND up.part_no = ?
                """,
                (rs, rowNum) -> new UploadPartInfo(
                        rs.getInt("part_no"),
                        rs.getLong("actual_size_bytes"),
                        com.vedioai.server.media.util.MediaHashes.hex(rs.getBytes("sha256"))),
                sessionId,
                partNo);
        return rows.stream().findFirst();
    }

    public long insertSession(
            String uploadUid,
            String ownerId,
            String originalName,
            String contentType,
            long sizeBytes,
            int chunkSizeBytes,
            int totalParts,
            String policyVersion,
            String policySnapshot,
            long ttlSeconds) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES
                        (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED',
                         DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            statement.setString(3, originalName);
            statement.setString(4, contentType);
            statement.setLong(5, sizeBytes);
            statement.setInt(6, chunkSizeBytes);
            statement.setInt(7, totalParts);
            statement.setString(8, policyVersion);
            statement.setString(9, policySnapshot);
            statement.setLong(10, ttlSeconds);
            return statement;
        }, keyHolder);

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("upload session id was not generated");
        }
        return key.longValue();
    }

    public void insertIdempotency(
            String ownerId,
            String key,
            byte[] requestSha,
            long sessionId,
            long ttlSeconds) {

        jdbcTemplate.update(
                """
                INSERT INTO idempotency_record
                    (owner_id, operation, idempotency_key, request_sha256,
                     upload_session_id, expires_at)
                VALUES (?, 'UPLOAD_INIT', ?, ?, ?,
                        DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND))
                """,
                ownerId,
                key,
                requestSha,
                sessionId,
                ttlSeconds);
    }

    public long insertPartAsset(
            String ownerId,
            long sessionId,
            String storageProfile,
            String objectKey,
            long sizeBytes,
            byte[] sha256,
            String writeToken) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO file_asset
                        (owner_id, upload_session_id, asset_kind, storage_profile,
                         object_key, expected_size_bytes, actual_size_bytes, sha256,
                         status, write_token, version, stored_at)
                    VALUES
                        (?, ?, 'PART', ?, ?, ?, ?, ?, 'STORED', ?, 1, UTC_TIMESTAMP(3))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, ownerId);
            statement.setLong(2, sessionId);
            statement.setString(3, storageProfile);
            statement.setString(4, objectKey);
            statement.setLong(5, sizeBytes);
            statement.setLong(6, sizeBytes);
            statement.setBytes(7, sha256);
            statement.setString(8, writeToken);
            return statement;
        }, keyHolder);

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("file asset id was not generated");
        }
        return key.longValue();
    }

    public void insertPart(long sessionId, int partNo, long assetId) {
        jdbcTemplate.update(
                """
                INSERT INTO upload_part (upload_session_id, part_no, file_asset_id)
                VALUES (?, ?, ?)
                """,
                sessionId,
                partNo,
                assetId);
    }

    public void markUploading(long sessionId, long addedBytes) {
        int updated = jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'UPLOADING',
                    received_part_count = received_part_count + 1,
                    received_bytes = received_bytes + ?,
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status IN ('CREATED','UPLOADING')
                """,
                addedBytes,
                sessionId);
        if (updated != 1) {
            throw new IllegalStateException("upload session state changed during part commit");
        }
    }

    public void markCancelled(long sessionId) {
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'CANCELLED',
                    terminal_at = UTC_TIMESTAMP(3),
                    receipt_retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status IN ('CREATED','UPLOADING')
                """,
                sessionId);
    }

    public void markExpired(long sessionId) {
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'EXPIRED',
                    terminal_at = UTC_TIMESTAMP(3),
                    receipt_retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status IN ('CREATED','UPLOADING')
                """,
                sessionId);
    }

    @Transactional
    public PartCommitResult commitPart(
            String ownerId,
            String uploadUid,
            int partNo,
            long expectedBytes,
            String storageProfile,
            String objectKey,
            byte[] sha256,
            String writeToken) {

        UploadSession session = lockSession(ownerId, uploadUid)
                .orElseThrow(() -> new com.vedioai.server.media.exception.MediaApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "RESOURCE_NOT_FOUND",
                        "上传会话不存在"));

        if (session.expiresAt().isBefore(Instant.now())) {
            throw new com.vedioai.server.media.exception.MediaApiException(
                    org.springframework.http.HttpStatus.GONE,
                    "UPLOAD_EXPIRED",
                    "上传会话已过期");
        }
        if (!"CREATED".equals(session.status()) && !"UPLOADING".equals(session.status())) {
            throw new com.vedioai.server.media.exception.MediaApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "UPLOAD_STATE_CONFLICT",
                    "当前上传会话状态不接受分片");
        }
        if (partNo < 0 || partNo >= session.totalParts()) {
            throw new com.vedioai.server.media.exception.MediaApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_ARGUMENT",
                    "partNo 超出会话范围");
        }

        String shaHex = com.vedioai.server.media.util.MediaHashes.hex(sha256);
        Optional<UploadPartInfo> existing = findPart(session.id(), partNo);
        if (existing.isPresent()) {
            UploadPartInfo part = existing.get();
            if (part.sizeBytes() == expectedBytes && part.sha256().equals(shaHex)) {
                return new PartCommitResult(part, false);
            }
            throw new com.vedioai.server.media.exception.MediaApiException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "UPLOAD_PART_CONFLICT",
                    "该分片已接收，但本次内容与原记录不一致");
        }

        long assetId = insertPartAsset(
                ownerId,
                session.id(),
                storageProfile,
                objectKey,
                expectedBytes,
                sha256,
                writeToken);
        insertPart(session.id(), partNo, assetId);
        markUploading(session.id(), expectedBytes);
        return new PartCommitResult(new UploadPartInfo(partNo, expectedBytes, shaHex), true);
    }

    public void markCancelledFiles(long sessionId) {
        // shortcut: physical deletion is deferred to the stage 5 cleanup worker.
        jdbcTemplate.update(
                """
                INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                SELECT fa.id, 'CANCELLED', 'PENDING', UTC_TIMESTAMP(3)
                FROM file_asset fa
                JOIN upload_part up ON up.file_asset_id = fa.id
                WHERE up.upload_session_id = ?
                ON DUPLICATE KEY UPDATE reason = reason
                """,
                sessionId);
        jdbcTemplate.update(
                """
                UPDATE file_asset fa
                JOIN upload_part up ON up.file_asset_id = fa.id
                SET fa.status = 'DELETE_PENDING', fa.updated_at = UTC_TIMESTAMP(3)
                WHERE up.upload_session_id = ? AND fa.status = 'STORED'
                """,
                sessionId);
    }

    private UploadSession session(ResultSet rs) throws SQLException {
        Timestamp expiresAt = rs.getTimestamp("expires_at");
        return new UploadSession(
                rs.getLong("id"),
                rs.getString("upload_uid"),
                rs.getString("owner_id"),
                rs.getString("original_name"),
                rs.getLong("expected_size_bytes"),
                rs.getInt("chunk_size_bytes"),
                rs.getInt("total_parts"),
                rs.getInt("received_part_count"),
                rs.getLong("received_bytes"),
                rs.getString("status"),
                rs.getLong("version"),
                expiresAt == null ? Instant.EPOCH : expiresAt.toInstant());
    }

    public record IdempotencyRecord(long uploadSessionId, byte[] requestSha) {
    }

    public record PartCommitResult(UploadPartInfo part, boolean created) {
    }
}