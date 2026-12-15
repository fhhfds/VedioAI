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

    @Transactional
    public String createRevision(long setId) {
        Integer max = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(revision_no), 0) FROM highlight_revision WHERE set_id = ?",
                Integer.class,
                setId);
        int revisionNo = (max == null ? 0 : max) + 1;
        String revisionUid = "hrev_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO highlight_revision (revision_uid, set_id, revision_no)
                    VALUES (?, ?, ?)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, revisionUid);
            statement.setLong(2, setId);
            statement.setInt(3, revisionNo);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("highlight revision id was not generated");
        }
        jdbcTemplate.update(
                """
                INSERT INTO highlight_revision_item
                    (revision_id, item_uid, start_ms, end_ms, title, status)
                SELECT ?, item_uid, start_ms, end_ms, title, status
                FROM highlight_item
                WHERE set_id = ?
                """,
                key.longValue(),
                setId);
        return revisionUid;
    }

    public List<RevisionRow> listRevisions(long setId) {
        return jdbcTemplate.query(
                """
                SELECT r.revision_uid, r.revision_no, r.created_at,
                       (SELECT COUNT(*) FROM highlight_revision_item i
                        WHERE i.revision_id = r.id) AS item_count
                FROM highlight_revision r
                WHERE r.set_id = ?
                ORDER BY r.revision_no DESC
                """,
                (rs, rowNum) -> new RevisionRow(
                        rs.getString("revision_uid"),
                        rs.getInt("revision_no"),
                        rs.getInt("item_count"),
                        instant(rs.getTimestamp("created_at"))),
                setId);
    }

    public Optional<RevisionDetail> findRevision(String ownerId, String revisionUid) {
        List<RevisionDetail> rows = jdbcTemplate.query(
                """
                SELECT r.id, r.set_id, m.id AS media_id, m.media_uid,
                       r.revision_uid, r.revision_no, r.created_at
                FROM highlight_revision r
                JOIN highlight_set s ON s.id = r.set_id
                JOIN media m ON m.id = s.media_id
                WHERE s.owner_id = ? AND r.revision_uid = ?
                """,
                (rs, rowNum) -> new RevisionDetail(
                        rs.getLong("id"),
                        rs.getLong("set_id"),
                        rs.getLong("media_id"),
                        rs.getString("media_uid"),
                        rs.getString("revision_uid"),
                        rs.getInt("revision_no"),
                        instant(rs.getTimestamp("created_at"))),
                ownerId,
                revisionUid);
        return rows.stream().findFirst();
    }

    public List<HighlightItem> revisionItems(long revisionId) {
        return jdbcTemplate.query(
                """
                SELECT item_uid, start_ms, end_ms, title, status
                FROM highlight_revision_item
                WHERE revision_id = ?
                ORDER BY start_ms, id
                """,
                (rs, rowNum) -> new HighlightItem(
                        rs.getString("item_uid"),
                        rs.getLong("start_ms"),
                        rs.getLong("end_ms"),
                        rs.getString("title"),
                        rs.getString("status")),
                revisionId);
    }

    public String createCandidateJob(String ownerId, long mediaId, int requestedCount) {
        String jobUid = "hlcjob_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO highlight_candidate_job
                    (job_uid, owner_id, media_id, requested_count, status, stage)
                VALUES (?, ?, ?, ?, 'QUEUED', 'QUEUED')
                """,
                jobUid,
                ownerId,
                mediaId,
                requestedCount);
        return jobUid;
    }

    public Optional<CandidateJobRow> findCandidateJob(String ownerId, String jobUid) {
        List<CandidateJobRow> rows = jdbcTemplate.query(
                """
                SELECT j.job_uid, m.media_uid, j.status, j.stage,
                       j.requested_count, j.actual_count, j.source, j.result_json,
                       j.failure_code, j.failure_message, j.created_at, j.updated_at
                FROM highlight_candidate_job j
                JOIN media m ON m.id = j.media_id
                WHERE j.owner_id = ? AND j.job_uid = ?
                """,
                (rs, rowNum) -> new CandidateJobRow(
                        rs.getString("job_uid"),
                        rs.getString("media_uid"),
                        rs.getString("status"),
                        rs.getString("stage"),
                        rs.getInt("requested_count"),
                        rs.getInt("actual_count"),
                        rs.getString("source"),
                        rs.getString("result_json"),
                        rs.getString("failure_code"),
                        rs.getString("failure_message"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                ownerId,
                jobUid);
        return rows.stream().findFirst();
    }

    @Transactional
    public Optional<CandidateJob> claimCandidateJob() {
        List<CandidateJob> rows = jdbcTemplate.query(
                """
                SELECT j.id, j.job_uid, j.owner_id, j.media_id, j.requested_count,
                       j.attempt_no, j.max_attempts, j.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, j.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       m.media_uid, m.display_name, m.duration_ms
                FROM highlight_candidate_job j
                JOIN media m ON m.id = j.media_id
                WHERE j.status = 'QUEUED'
                   OR (j.status = 'RUNNING' AND j.lease_until < UTC_TIMESTAMP(3))
                ORDER BY j.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new CandidateJob(
                        rs.getLong("id"),
                        rs.getString("job_uid"),
                        rs.getString("owner_id"),
                        rs.getLong("media_id"),
                        rs.getInt("requested_count"),
                        rs.getInt("attempt_no"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fence_token"),
                        rs.getString("media_uid"),
                        rs.getString("display_name"),
                        rs.getLong("duration_ms"),
                        rs.getLong("queue_wait_ms")));
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        CandidateJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE highlight_candidate_job
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = 'MAX_ATTEMPTS',
                        failure_message = '候选生成重试次数已用尽',
                        finished_at = UTC_TIMESTAMP(3),
                        lease_until = NULL, updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    job.id());
            return Optional.empty();
        }

        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE highlight_candidate_job
                SET status = 'RUNNING', stage = 'ANALYZING',
                    attempt_no = ?, fence_token = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                nextFence,
                LEASE_SECONDS,
                job.id());
        return Optional.of(new CandidateJob(
                job.id(),
                job.jobUid(),
                job.ownerId(),
                job.mediaId(),
                job.requestedCount(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.queueWaitMs()));
    }

    public boolean renewCandidateLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE highlight_candidate_job
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public Optional<AnalysisContext> latestAnalysis(String ownerId, long mediaId) {
        List<AnalysisContext> rows = jdbcTemplate.query(
                """
                SELECT transcript,
                       JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.summary')) AS summary
                FROM analysis_run
                WHERE owner_id = ? AND media_id = ? AND status = 'SUCCEEDED'
                  AND transcript IS NOT NULL AND transcript <> ''
                ORDER BY id DESC
                LIMIT 1
                """,
                (rs, rowNum) -> new AnalysisContext(
                        rs.getString("transcript"),
                        rs.getString("summary")),
                ownerId,
                mediaId);
        return rows.stream().findFirst();
    }

    @Transactional
    public boolean completeCandidateJob(
            CandidateJob job,
            int actualCount,
            String source,
            String resultJson) {

        return jdbcTemplate.update(
                """
                UPDATE highlight_candidate_job
                SET status = 'SUCCEEDED', stage = 'DONE',
                    actual_count = ?, source = ?, result_json = ?,
                    failure_code = NULL, failure_message = NULL,
                    finished_at = UTC_TIMESTAMP(3), lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                actualCount,
                source,
                resultJson,
                job.id(),
                job.fenceToken()) == 1;
    }

    public void failCandidateJob(CandidateJob job, String code, String message) {
        jdbcTemplate.update(
                """
                UPDATE highlight_candidate_job
                SET status = 'FAILED', stage = 'FAILED',
                    failure_code = ?, failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3), lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                code,
                message,
                job.id(),
                job.fenceToken());
    }

    public void updateCandidateStage(CandidateJob job, String stage) {
        jdbcTemplate.update(
                """
                UPDATE highlight_candidate_job
                SET stage = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                stage,
                job.id(),
                job.fenceToken());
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
                       TIMESTAMPDIFF(MICROSECOND, e.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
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
                        rs.getString("object_key"),
                        rs.getLong("queue_wait_ms")));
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
                job.objectKey(),
                job.queueWaitMs()));
    }

    public boolean renewExportLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE highlight_export
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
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

    public record RevisionRow(
            String revisionUid,
            int revisionNo,
            int itemCount,
            String createdAt) {
    }

    public record RevisionDetail(
            long id,
            long setId,
            long mediaId,
            String mediaUid,
            String revisionUid,
            int revisionNo,
            String createdAt) {
    }

    public record CandidateJobRow(
            String jobUid,
            String mediaUid,
            String status,
            String stage,
            int requestedCount,
            int actualCount,
            String source,
            String resultJson,
            String failureCode,
            String failureMessage,
            String createdAt,
            String updatedAt) {
    }

    public record CandidateJob(
            long id,
            String jobUid,
            String ownerId,
            long mediaId,
            int requestedCount,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String mediaUid,
            String displayName,
            long durationMs,
            long queueWaitMs) {
    }

    public record AnalysisContext(String transcript, String summary) {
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
            String objectKey,
            long queueWaitMs) {
    }
}