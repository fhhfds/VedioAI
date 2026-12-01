package com.vedioai.server.media.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MediaDeleteRepository {

    private final JdbcTemplate jdbcTemplate;

    public MediaDeleteRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<LockedMedia> lock(String ownerId, String mediaId) {
        List<LockedMedia> rows = jdbcTemplate.query(
                """
                SELECT id, status, version, deleted_at, tombstone_retain_until, file_asset_id
                FROM media
                WHERE media_uid = ? AND owner_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedMedia(
                        rs.getLong("id"),
                        rs.getString("status"),
                        rs.getLong("version"),
                        instant(rs.getTimestamp("deleted_at")),
                        instant(rs.getTimestamp("tombstone_retain_until")),
                        rs.getObject("file_asset_id") == null
                                ? null : rs.getLong("file_asset_id")),
                mediaId,
                ownerId);
        return rows.stream().findFirst();
    }

    public Optional<String> activeJob(long mediaId) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT job_uid FROM job
                WHERE media_id = ? AND status IN ('QUEUED','RUNNING')
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getString("job_uid"),
                mediaId);
        return rows.stream().findFirst();
    }

    public int markDeleted(long mediaId, long expectedVersion) {
        return jdbcTemplate.update(
                """
                UPDATE media
                SET status = 'DELETED',
                    deleted_at = UTC_TIMESTAMP(3),
                    tombstone_retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND version = ? AND status IN ('READY','FAILED')
                """,
                mediaId,
                expectedVersion);
    }

    public void markAssetForCleanup(long assetId) {
        jdbcTemplate.update(
                "UPDATE file_asset SET status = 'DELETE_PENDING', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                assetId);
        jdbcTemplate.update(
                """
                INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                VALUES (?, 'MEDIA_DELETED', 'PENDING', UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE reason = reason
                """,
                assetId);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    public record LockedMedia(
            long id,
            String status,
            long version,
            Instant deletedAt,
            Instant tombstoneRetainUntil,
            Long fileAssetId) {
    }
}