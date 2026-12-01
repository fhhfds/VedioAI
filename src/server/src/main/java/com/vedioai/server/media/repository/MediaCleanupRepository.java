package com.vedioai.server.media.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class MediaCleanupRepository {

    private static final int LEASE_SECONDS = 120;
    private static final int MAX_BACKOFF_SECONDS = 300;

    private final JdbcTemplate jdbcTemplate;

    public MediaCleanupRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public Optional<CleanupJob> claimNext() {
        List<CleanupJob> rows = jdbcTemplate.query(
                """
                SELECT c.id, c.file_asset_id, c.attempt_no, c.max_attempts,
                       c.fence_token, fa.object_key, fa.status AS asset_status
                FROM cleanup_record c
                JOIN file_asset fa ON fa.id = c.file_asset_id
                WHERE (c.status = 'PENDING'
                       AND (c.next_run_at IS NULL OR c.next_run_at <= UTC_TIMESTAMP(3)))
                   OR (c.status = 'RUNNING' AND c.lease_until < UTC_TIMESTAMP(3))
                ORDER BY c.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> job(rs));
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        CleanupJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE cleanup_record
                    SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3),
                        lease_owner = NULL, lease_until = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    job.id());
            return Optional.empty();
        }
        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE cleanup_record
                SET status = 'RUNNING',
                    attempt_no = ?,
                    execution_id = ?,
                    fence_token = ?,
                    lease_owner = 'media-cleanup',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "clean_" + java.util.UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());
        return Optional.of(new CleanupJob(
                job.id(),
                job.fileAssetId(),
                job.objectKey(),
                job.assetStatus(),
                nextAttempt,
                job.maxAttempts(),
                nextFence));
    }

    public boolean isReferenced(long assetId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media WHERE file_asset_id = ? AND status <> 'DELETED'",
                Integer.class,
                assetId);
        return count != null && count > 0;
    }

    @Transactional
    public void complete(CleanupJob job) {
        jdbcTemplate.update(
                """
                UPDATE file_asset
                SET status = 'DELETED', deleted_at = UTC_TIMESTAMP(3),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                job.fileAssetId());
        jdbcTemplate.update(
                """
                UPDATE cleanup_record
                SET status = 'SUCCEEDED', finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    last_error_code = NULL, last_error_message = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                job.id(),
                job.fenceToken());
    }

    @Transactional
    public void release(CleanupJob job, String errorCode) {
        int backoff = Math.min(MAX_BACKOFF_SECONDS, 10 * Math.max(1, job.attemptNo()));
        String status = job.attemptNo() >= job.maxAttempts() ? "FAILED" : "PENDING";
        jdbcTemplate.update(
                """
                UPDATE cleanup_record
                SET status = ?,
                    next_run_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    lease_owner = NULL, lease_until = NULL,
                    last_error_code = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                status,
                backoff,
                errorCode,
                job.id(),
                job.fenceToken());
    }

    public void markAssetForCleanup(long assetId, String reason) {
        jdbcTemplate.update(
                "UPDATE file_asset SET status = 'DELETE_PENDING', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                assetId);
        jdbcTemplate.update(
                """
                INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                VALUES (?, ?, 'PENDING', UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE reason = reason
                """,
                assetId,
                reason);
    }

    private CleanupJob job(ResultSet rs) throws SQLException {
        return new CleanupJob(
                rs.getLong("id"),
                rs.getLong("file_asset_id"),
                rs.getString("object_key"),
                rs.getString("asset_status"),
                rs.getInt("attempt_no"),
                rs.getInt("max_attempts"),
                rs.getLong("fence_token"));
    }

    public record CleanupJob(
            long id,
            long fileAssetId,
            String objectKey,
            String assetStatus,
            int attemptNo,
            int maxAttempts,
            long fenceToken) {
    }
}