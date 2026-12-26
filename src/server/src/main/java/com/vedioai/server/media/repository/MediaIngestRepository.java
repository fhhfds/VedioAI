package com.vedioai.server.media.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.domain.MediaIngestJob;
import com.vedioai.server.media.domain.MediaProbeResult;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class MediaIngestRepository {

    private static final int LEASE_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 3;

    private final JdbcTemplate jdbcTemplate;

    public MediaIngestRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<CompletionResult> findCompletion(long sessionId) {
        List<CompletionResult> rows = jdbcTemplate.query(
                """
                SELECT m.media_uid, j.job_uid, j.status
                FROM media m
                JOIN job j ON j.media_id = m.id AND j.job_type = 'MEDIA_INGEST'
                WHERE m.source_upload_session_id = ?
                """,
                (rs, rowNum) -> new CompletionResult(
                        rs.getString("media_uid"),
                        rs.getString("job_uid"),
                        rs.getString("status")),
                sessionId);
        return rows.stream().findFirst();
    }

    public long insertMedia(
            String mediaUid,
            String ownerId,
            long sessionId,
            String displayName,
            long sizeBytes) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO media
                        (media_uid, owner_id, source_upload_session_id, display_name,
                         original_name, size_bytes, status, version)
                    VALUES (?, ?, ?, ?, ?, ?, 'PROBE_PENDING', 1)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, mediaUid);
            statement.setString(2, ownerId);
            statement.setLong(3, sessionId);
            statement.setString(4, displayName);
            statement.setString(5, displayName);
            statement.setLong(6, sizeBytes);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("media id was not generated");
        }
        return key.longValue();
    }

    public long insertJob(String jobUid, String ownerId, long mediaId, long inputVersion) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO job
                        (job_uid, owner_id, media_id, job_type, status, stage,
                         input_media_version, max_attempts)
                    VALUES (?, ?, ?, 'MEDIA_INGEST', 'QUEUED', 'QUEUED', ?, ?)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, jobUid);
            statement.setString(2, ownerId);
            statement.setLong(3, mediaId);
            statement.setLong(4, inputVersion);
            statement.setInt(5, MAX_ATTEMPTS);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("job id was not generated");
        }
        return key.longValue();
    }

    public void markCompleting(long sessionId) {
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'COMPLETING', version = version + 1, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status IN ('CREATED','UPLOADING')
                """,
                sessionId);
    }

    @Transactional
    public Optional<MediaIngestJob> claimNext() {
        return claim(null, null);
    }

    @Transactional
    public Optional<MediaIngestJob> claimByUid(String jobUid, String eventUid) {
        return claim(jobUid, eventUid);
    }

    private Optional<MediaIngestJob> claim(String jobUid, String eventUid) {
        String uidCondition = jobUid == null ? "" : " AND j.job_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND j.status = 'QUEUED' AND (j.mq_event_uid IS NULL OR j.mq_event_uid = ?)";
        }
        Object[] claimArgs = eventUid == null ? new Object[] { jobUid } : new Object[] { jobUid, eventUid };
        String sql = """
                SELECT j.id, j.job_uid, j.media_id, m.media_uid, j.owner_id,
                       j.input_media_version, j.attempt_no, j.max_attempts,
                       j.fence_token, s.id AS session_id, s.upload_uid,
                       s.expected_size_bytes, s.total_parts,
                       TIMESTAMPDIFF(MICROSECOND, j.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms
                FROM job j
                JOIN media m ON m.id = j.media_id
                JOIN upload_session s ON s.id = m.source_upload_session_id
                WHERE ((j.status = 'QUEUED' AND j.available_at <= UTC_TIMESTAMP(3))
                   OR (j.status = 'RUNNING' AND j.lease_until < UTC_TIMESTAMP(3)))
                """ + uidCondition + """
                ORDER BY j.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        List<MediaIngestJob> rows = jobUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> job(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> job(rs), claimArgs);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        MediaIngestJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            failExhausted(job);
            return Optional.empty();
        }

        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'RUNNING',
                    stage = 'ASSEMBLING',
                    attempt_no = ?,
                    execution_id = ?,
                    fence_token = ?,
                    lease_owner = 'media-worker',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    heartbeat_at = UTC_TIMESTAMP(3),
                    started_at = COALESCE(started_at, UTC_TIMESTAMP(3)),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "exec_" + java.util.UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());

        return Optional.of(new MediaIngestJob(
                job.id(),
                job.jobUid(),
                job.mediaId(),
                job.mediaUid(),
                job.ownerId(),
                job.uploadSessionId(),
                job.uploadUid(),
                job.expectedSizeBytes(),
                job.totalParts(),
                job.inputMediaVersion(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.queueWaitMs()));
    }

    public boolean renewLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE job
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    heartbeat_at = UTC_TIMESTAMP(3),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public long insertOriginalAsset(
            MediaIngestJob job,
            String storageProfile,
            String objectKey,
            long sizeBytes,
            byte[] sha256) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO file_asset
                        (owner_id, upload_session_id, asset_kind, storage_profile,
                         object_key, expected_size_bytes, actual_size_bytes, sha256,
                         status, write_token, version, stored_at)
                    VALUES (?, ?, 'ORIGINAL', ?, ?, ?, ?, ?, 'STORED', ?, 1,
                            UTC_TIMESTAMP(3))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, job.ownerId());
            statement.setLong(2, job.uploadSessionId());
            statement.setString(3, storageProfile);
            statement.setString(4, objectKey);
            statement.setLong(5, sizeBytes);
            statement.setLong(6, sizeBytes);
            statement.setBytes(7, sha256);
            statement.setString(8, "exec_" + job.fenceToken());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("original asset id was not generated");
        }
        return key.longValue();
    }

    @Transactional
    public boolean complete(
            MediaIngestJob job,
            long assetId,
            MediaProbeResult probe) {

        int updatedJob = jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'SUCCEEDED',
                    stage = 'DONE',
                    progress_percent = 100,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL,
                    lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                job.id(),
                job.fenceToken());
        if (updatedJob != 1) {
            return false;
        }

        jdbcTemplate.update(
                """
                UPDATE media
                SET file_asset_id = ?,
                    duration_ms = ?,
                    container_format = ?,
                    video_codec = ?,
                    audio_codec = ?,
                    width = ?,
                    height = ?,
                    status = 'READY',
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'PROBE_PENDING'
                """,
                assetId,
                probe.durationMs(),
                probe.container(),
                probe.videoCodec(),
                probe.audioCodec(),
                probe.width(),
                probe.height(),
                job.mediaId());

        jdbcTemplate.update(
                "UPDATE file_asset SET status = 'REFERENCED', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                assetId);
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'COMPLETED',
                    terminal_at = UTC_TIMESTAMP(3),
                    receipt_retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                job.uploadSessionId());
        markPartsForCleanup(job.uploadSessionId());
        return true;
    }

    @Transactional
    public void fail(
            MediaIngestJob job,
            String code,
            String message,
            Long assetId) {

        jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'FAILED',
                    stage = 'FAILED',
                    failure_code = ?,
                    failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL,
                    lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'RUNNING'
                """,
                code,
                message,
                job.id());
        jdbcTemplate.update(
                """
                UPDATE media
                SET status = 'FAILED',
                    failure_code = ?,
                    failure_message = ?,
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'PROBE_PENDING'
                """,
                code,
                message,
                job.mediaId());
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'FAILED',
                    failure_code = ?,
                    failure_message = ?,
                    terminal_at = UTC_TIMESTAMP(3),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                code,
                message,
                job.uploadSessionId());

        if (assetId != null) {
            jdbcTemplate.update(
                    "UPDATE file_asset SET status = 'DELETE_PENDING', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                    assetId);
            jdbcTemplate.update(
                    """
                    INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                    VALUES (?, 'INGEST_FAILED', 'PENDING', UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE reason = reason
                    """,
                    assetId);
        }
        markPartsForCleanup(job.uploadSessionId());
    }

    public void markPartsForCleanup(long sessionId) {
        jdbcTemplate.update(
                """
                INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                SELECT fa.id, 'PARTS_CONSUMED', 'PENDING', UTC_TIMESTAMP(3)
                FROM file_asset fa
                JOIN upload_part up ON up.file_asset_id = fa.id
                WHERE up.upload_session_id = ? AND fa.status = 'STORED'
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

    public void orphanAsset(long assetId) {
        jdbcTemplate.update(
                "UPDATE file_asset SET status = 'DELETE_PENDING', updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                assetId);
        jdbcTemplate.update(
                """
                INSERT INTO cleanup_record (file_asset_id, reason, status, next_run_at)
                VALUES (?, 'ORPHAN', 'PENDING', UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE reason = reason
                """,
                assetId);
    }

    @Transactional
    public void release(MediaIngestJob job) {
        jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'QUEUED',
                    stage = 'QUEUED',
                    lease_owner = NULL,
                    lease_until = NULL,
                    available_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                job.id(),
                job.fenceToken());
    }

    public Optional<JobView> findJob(String ownerId, String jobUid) {
        List<JobView> rows = jdbcTemplate.query(
                """
                SELECT j.job_uid, j.status, j.stage, j.progress_percent,
                       j.failure_code, j.failure_message, j.updated_at, m.media_uid
                FROM job j
                JOIN media m ON m.id = j.media_id
                WHERE j.owner_id = ? AND j.job_uid = ?
                """,
                (rs, rowNum) -> new JobView(
                        rs.getString("job_uid"),
                        rs.getString("media_uid"),
                        rs.getString("status"),
                        rs.getString("stage"),
                        (Integer) rs.getObject("progress_percent"),
                        rs.getString("failure_code"),
                        rs.getString("failure_message"),
                        instant(rs.getTimestamp("updated_at"))),
                ownerId,
                jobUid);
        return rows.stream().findFirst();
    }

    private void failExhausted(MediaIngestJob job) {
        jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'FAILED', stage = 'FAILED',
                    failure_code = 'MAX_ATTEMPTS',
                    failure_message = '处理重试次数已用尽',
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                job.id());
        jdbcTemplate.update(
                """
                UPDATE media
                SET status = 'FAILED',
                    failure_code = 'MAX_ATTEMPTS',
                    failure_message = '处理重试次数已用尽',
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'PROBE_PENDING'
                """,
                job.mediaId());
        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET status = 'FAILED',
                    failure_code = 'MAX_ATTEMPTS',
                    failure_message = '处理重试次数已用尽',
                    terminal_at = UTC_TIMESTAMP(3),
                    version = version + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                job.uploadSessionId());
        markPartsForCleanup(job.uploadSessionId());
    }

    private MediaIngestJob job(ResultSet rs) throws SQLException {
        return new MediaIngestJob(
                rs.getLong("id"),
                rs.getString("job_uid"),
                rs.getLong("media_id"),
                rs.getString("media_uid"),
                rs.getString("owner_id"),
                rs.getLong("session_id"),
                rs.getString("upload_uid"),
                rs.getLong("expected_size_bytes"),
                rs.getInt("total_parts"),
                rs.getLong("input_media_version"),
                rs.getInt("attempt_no"),
                rs.getInt("max_attempts"),
                rs.getLong("fence_token"),
                rs.getLong("queue_wait_ms"));
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    public record CompletionResult(String mediaId, String jobId, String jobStatus) {
    }

    public record JobView(
            String jobId,
            String mediaId,
            String status,
            String stage,
            Integer progressPercent,
            String failureCode,
            String failureMessage,
            String updatedAt) {
    }
}