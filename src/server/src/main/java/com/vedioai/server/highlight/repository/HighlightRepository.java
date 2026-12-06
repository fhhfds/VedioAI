package com.vedioai.server.highlight.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.vedioai.server.highlight.domain.HighlightItem;
import com.vedioai.server.highlight.domain.HighlightMedia;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class HighlightRepository {

    private static final int LEASE_SECONDS = 600;

    private final JdbcTemplate jdbcTemplate;

    public HighlightRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<HighlightMedia> findMedia(String ownerId, String mediaId) {
        List<HighlightMedia> rows = jdbcTemplate.query(
                """
                SELECT m.id, m.media_uid, m.display_name, m.duration_ms, m.status,
                       fa.object_key
                FROM media m
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE m.media_uid = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> new HighlightMedia(
                        rs.getLong("id"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getString("status"),
                        rs.getString("object_key")),
                mediaId,
                ownerId);
        return rows.stream().findFirst();
    }

    public Optional<SetRow> findSet(String ownerId, long mediaId) {
        List<SetRow> rows = jdbcTemplate.query(
                """
                SELECT id, set_uid, revision
                FROM highlight_set
                WHERE owner_id = ? AND media_id = ?
                """,
                (rs, rowNum) -> new SetRow(
                        rs.getLong("id"),
                        rs.getString("set_uid"),
                        rs.getLong("revision")),
                ownerId,
                mediaId);
        return rows.stream().findFirst();
    }

    public SetRow ensureSet(String ownerId, long mediaId) {
        String setUid = "hls_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO highlight_set (set_uid, owner_id, media_id, revision)
                VALUES (?, ?, ?, 0)
                ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)
                """,
                setUid,
                ownerId,
                mediaId);
        return findSet(ownerId, mediaId).orElseThrow();
    }

    public long lockRevision(long setId) {
        Long revision = jdbcTemplate.queryForObject(
                "SELECT revision FROM highlight_set WHERE id = ? FOR UPDATE",
                Long.class,
                setId);
        return revision == null ? -1 : revision;
    }

    public List<HighlightItem> items(long setId) {
        return jdbcTemplate.query(
                """
                SELECT item_uid, start_ms, end_ms, title, status
                FROM highlight_item
                WHERE set_id = ?
                ORDER BY start_ms, id
                """,
                (rs, rowNum) -> new HighlightItem(
                        rs.getString("item_uid"),
                        rs.getLong("start_ms"),
                        rs.getLong("end_ms"),
                        rs.getString("title"),
                        rs.getString("status")),
                setId);
    }

    @Transactional
    public long replaceItems(long setId, long expectedRevision, List<HighlightItem> items) {
        int updated = jdbcTemplate.update(
                """
                UPDATE highlight_set
                SET revision = revision + 1
                WHERE id = ? AND revision = ?
                """,
                setId,
                expectedRevision);
        if (updated != 1) {
            return -1;
        }
        jdbcTemplate.update("DELETE FROM highlight_item WHERE set_id = ?", setId);
        if (!items.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    INSERT INTO highlight_item
                        (set_id, item_uid, start_ms, end_ms, title, status)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    items.stream()
                            .map(item -> new Object[] {
                                    setId,
                                    item.itemId(),
                                    item.startMs(),
                                    item.endMs(),
                                    item.title(),
                                    item.status()
                            })
                            .toList());
        }
        return expectedRevision + 1;
    }

    public String createExport(
            String ownerId,
            long mediaId,
            long setId,
            long revision,
            int itemCount,
            String snapshotJson,
            String fileName) {

        String exportUid = "hle_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO highlight_export
                        (export_uid, owner_id, media_id, set_id, set_revision,
                         item_count, snapshot_json, file_name, status, stage)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', 'QUEUED')
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, exportUid);
            statement.setString(2, ownerId);
            statement.setLong(3, mediaId);
            statement.setLong(4, setId);
            statement.setLong(5, revision);
            statement.setInt(6, itemCount);
            statement.setString(7, snapshotJson);
            statement.setString(8, fileName);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("highlight export id was not generated");
        }
        return exportUid;
    }

    public Optional<ExportRow> findExport(String ownerId, String exportUid) {
        List<ExportRow> rows = jdbcTemplate.query(
                """
                SELECT e.export_uid, m.media_uid, e.set_revision, e.status, e.stage,
                       e.item_count, e.file_name, e.size_bytes, e.failure_code,
                       e.failure_message, e.object_key, e.created_at, e.updated_at
                FROM highlight_export e
                JOIN media m ON m.id = e.media_id
                WHERE e.export_uid = ? AND e.owner_id = ?
                """,
                (rs, rowNum) -> new ExportRow(
                        rs.getString("export_uid"),
                        rs.getString("media_uid"),
                        rs.getLong("set_revision"),
                        rs.getString("status"),
                        rs.getString("stage"),
                        rs.getInt("item_count"),
                        rs.getString("file_name"),
                        nullableLong(rs, "size_bytes"),
                        rs.getString("failure_code"),
                        rs.getString("failure_message"),
                        rs.getString("object_key"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                exportUid,
                ownerId);
        return rows.stream().findFirst();
    }

    @Transactional
    public Optional<ExportJob> claimNext() {
        List<ExportJob> rows = jdbcTemplate.query(
                """
                SELECT e.id, e.export_uid, e.owner_id, e.media_id, e.set_id,
                       e.set_revision, e.item_count, e.snapshot_json,
                       e.attempt_no, e.max_attempts, e.fence_token,
                       m.media_uid, m.display_name, m.duration_ms,
                       m.status AS media_status, fa.object_key
                FROM highlight_export e
                JOIN media m ON m.id = e.media_id
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE (e.status = 'QUEUED'
                       AND (e.lease_until IS NULL OR e.lease_until < UTC_TIMESTAMP(3)))
                   OR (e.status = 'RUNNING' AND e.lease_until < UTC_TIMESTAMP(3))
                ORDER BY e.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new ExportJob(
                        rs.getLong("id"),
                        rs.getString("export_uid"),
                        rs.getString("owner_id"),
                        rs.getLong("media_id"),
                        rs.getLong("set_id"),
                        rs.getLong("set_revision"),
                        rs.getInt("item_count"),
                        rs.getString("snapshot_json"),
                        rs.getInt("attempt_no"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fence_token"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getString("media_status"),
                        rs.getString("object_key")));
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        ExportJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE highlight_export
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = 'MAX_ATTEMPTS',
                        failure_message = '导出重试次数已用尽',
                        finished_at = UTC_TIMESTAMP(3),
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
                UPDATE highlight_export
                SET status = 'RUNNING', stage = 'RENDERING',
                    attempt_no = ?, execution_id = ?, fence_token = ?,
                    lease_owner = 'highlight-worker',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "highlight_" + UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());

        return Optional.of(new ExportJob(
                job.id(),
                job.exportUid(),
                job.ownerId(),
                job.mediaId(),
                job.setId(),
                job.revision(),
                job.itemCount(),
                job.snapshotJson(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.mediaStatus(),
                job.objectKey()));
    }

    public void updateStage(ExportJob job, String stage) {
        jdbcTemplate.update(
                """
                UPDATE highlight_export
                SET stage = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                stage,
                job.id(),
                job.fenceToken());
    }

    @Transactional
    public boolean complete(
            ExportJob job,
            String objectKey,
            long sizeBytes,
            String fileName) {

        return jdbcTemplate.update(
                """
                UPDATE highlight_export
                SET status = 'SUCCEEDED', stage = 'DONE',
                    object_key = ?, size_bytes = ?, file_name = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                objectKey,
                sizeBytes,
                fileName,
                job.id(),
                job.fenceToken()) == 1;
    }

    @Transactional
    public void fail(ExportJob job, String code, String message) {
        jdbcTemplate.update(
                """
                UPDATE highlight_export
                SET status = 'FAILED', stage = 'FAILED',
                    failure_code = ?, failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                code,
                message,
                job.id(),
                job.fenceToken());
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    public record SetRow(long id, String setUid, long revision) {
    }

    public record ExportRow(
            String exportUid,
            String mediaUid,
            long revision,
            String status,
            String stage,
            int itemCount,
            String fileName,
            Long sizeBytes,
            String failureCode,
            String failureMessage,
            String objectKey,
            String createdAt,
            String updatedAt) {
    }

    public record ExportJob(
            long id,
            String exportUid,
            String ownerId,
            long mediaId,
            long setId,
            long revision,
            int itemCount,
            String snapshotJson,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String mediaUid,
            String displayName,
            long durationMs,
            String mediaStatus,
            String objectKey) {
    }
}