package com.vedioai.server.analysis.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AnalysisRepository {

    private static final int LEASE_SECONDS = 600;

    private final JdbcTemplate jdbcTemplate;

    public AnalysisRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<MediaSource> findMedia(String ownerId, String mediaId) {
        List<MediaSource> rows = jdbcTemplate.query(
                """
                SELECT m.id, m.media_uid, m.display_name, m.duration_ms, m.width, m.height,
                       m.status, fa.object_key
                FROM media m
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE m.media_uid = ? AND m.owner_id = ? AND m.deleted_at IS NULL
                """,
                (rs, rowNum) -> mediaSource(rs),
                mediaId,
                ownerId);
        return rows.stream().findFirst();
    }

    public long insertRun(
            String runUid,
            String ownerId,
            long mediaId,
            String goal,
            String model) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO analysis_run
                        (run_uid, owner_id, media_id, goal, model, status, stage)
                    VALUES (?, ?, ?, ?, ?, 'QUEUED', 'QUEUED')
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, runUid);
            statement.setString(2, ownerId);
            statement.setLong(3, mediaId);
            statement.setString(4, goal);
            statement.setString(5, model);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("analysis id was not generated");
        }
        return key.longValue();
    }

    public Optional<RunRow> findRun(String ownerId, String runUid) {
        List<RunRow> rows = jdbcTemplate.query(
                """
                SELECT r.*, m.media_uid
                FROM analysis_run r
                JOIN media m ON m.id = r.media_id
                WHERE r.run_uid = ? AND r.owner_id = ?
                """,
                (rs, rowNum) -> runRow(rs),
                runUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public List<RunSummaryRow> listRuns(String ownerId, String mediaUid, int limit) {
        return jdbcTemplate.query(
                """
                SELECT r.run_uid, m.media_uid, r.goal, r.model, r.status, r.stage,
                       r.created_at, r.updated_at,
                       (SELECT COUNT(*) FROM analysis_message am WHERE am.run_id = r.id)
                           AS message_count
                FROM analysis_run r
                JOIN media m ON m.id = r.media_id
                WHERE r.owner_id = ? AND m.media_uid = ? AND m.deleted_at IS NULL
                ORDER BY r.created_at DESC, r.id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> new RunSummaryRow(
                        rs.getString("run_uid"),
                        rs.getString("media_uid"),
                        rs.getString("goal"),
                        rs.getString("model"),
                        rs.getString("status"),
                        rs.getString("stage"),
                        rs.getInt("message_count"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                ownerId,
                mediaUid,
                limit);
    }

    @Transactional
    public Optional<AnalysisJob> claimNext() {
        return claim(null, null);
    }

    @Transactional
    public Optional<AnalysisJob> claimByUid(String runUid, String eventUid) {
        return claim(runUid, eventUid);
    }

    private Optional<AnalysisJob> claim(String runUid, String eventUid) {
        String uidCondition = runUid == null ? "" : " AND r.run_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND r.status = 'QUEUED' AND (r.mq_event_uid IS NULL OR r.mq_event_uid = ?)";
        }
        Object[] claimArgs = eventUid == null ? new Object[] { runUid } : new Object[] { runUid, eventUid };
        String sql = """
                SELECT r.id, r.run_uid, r.owner_id, r.media_id, r.goal, r.model,
                       r.attempt_no, r.max_attempts, r.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, r.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       m.media_uid, m.display_name, m.duration_ms, m.width, m.height,
                       m.status AS media_status, fa.object_key
                FROM analysis_run r
                JOIN media m ON m.id = r.media_id
                LEFT JOIN file_asset fa ON fa.id = m.file_asset_id
                WHERE ((r.status = 'QUEUED'
                       AND ((r.lease_until IS NULL OR r.lease_until < UTC_TIMESTAMP(3)) AND COALESCE(r.next_attempt_at <= UTC_TIMESTAMP(3), TRUE)))
                   OR (r.status = 'RUNNING' AND r.mq_event_uid IS NULL AND r.lease_until < UTC_TIMESTAMP(3)))
                  AND r.stage <> 'WAITING_TRANSCRIPT'
                """ + uidCondition + """
                ORDER BY r.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        List<AnalysisJob> rows = runUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> job(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> job(rs), claimArgs);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        AnalysisJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE analysis_run
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = 'MAX_ATTEMPTS',
                        failure_message = '分析重试次数已用尽',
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
                UPDATE analysis_run
                SET status = 'RUNNING',
                    stage = 'CONTEXT',
                    attempt_no = ?,
                    execution_id = ?,
                    fence_token = ?,
                    lease_owner = 'analysis-worker',
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    started_at = COALESCE(started_at, UTC_TIMESTAMP(3)),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                "analysis_" + java.util.UUID.randomUUID(),
                nextFence,
                LEASE_SECONDS,
                job.id());

        return Optional.of(new AnalysisJob(
                job.id(),
                job.runUid(),
                job.ownerId(),
                job.mediaId(),
                job.goal(),
                job.model(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.mediaUid(),
                job.displayName(),
                job.durationMs(),
                job.width(),
                job.height(),
                job.mediaStatus(),
                job.objectKey(),
                job.queueWaitMs()));
    }

    public boolean renewLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public boolean isMediaReady(String ownerId, long mediaId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM media
                WHERE id = ? AND owner_id = ? AND status = 'READY' AND deleted_at IS NULL
                """,
                Integer.class,
                mediaId,
                ownerId);
        return count != null && count > 0;
    }

    @Transactional
    public boolean complete(AnalysisJob job, String transcript, String reportJson) {
        return jdbcTemplate.update(
                """
                UPDATE analysis_run r
                JOIN media m ON m.id = r.media_id
                SET r.status = 'SUCCEEDED',
                    r.stage = 'DONE',
                    r.transcript = ?,
                    r.report_json = ?,
                    r.finished_at = UTC_TIMESTAMP(3),
                    r.lease_owner = NULL,
                    r.lease_until = NULL,
                    r.updated_at = UTC_TIMESTAMP(3)
                WHERE r.id = ? AND r.fence_token = ? AND r.status = 'RUNNING'
                  AND m.status = 'READY' AND m.deleted_at IS NULL
                """,
                transcript,
                reportJson,
                job.id(),
                job.fenceToken()) == 1;
    }

    @Transactional
    public void fail(AnalysisJob job, String code, String message) {
        jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET status = 'FAILED',
                    stage = 'FAILED',
                    failure_code = ?,
                    failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL,
                    lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ?
                """,
                code,
                message,
                job.id(),
                job.fenceToken());
    }

    public boolean release(AnalysisJob job) {
        return jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET status = 'QUEUED',
                    stage = 'QUEUED',
                    lease_owner = NULL,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 10 SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                job.id(),
                job.fenceToken()) == 1;
    }

    public void updateStage(AnalysisJob job, String stage) {
        jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET stage = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                stage,
                job.id(),
                job.fenceToken());
    }

    public List<MessageRow> messages(long runId) {
        return jdbcTemplate.query(
                """
                SELECT role, content, evidence_json, created_at
                FROM analysis_message
                WHERE run_id = ?
                ORDER BY id
                """,
                (rs, rowNum) -> new MessageRow(
                        rs.getString("role"),
                        rs.getString("content"),
                        rs.getString("evidence_json"),
                        instant(rs.getTimestamp("created_at"))),
                runId);
    }

    public void insertMessage(long runId, String role, String content, String evidenceJson) {
        jdbcTemplate.update(
                """
                INSERT INTO analysis_message (run_id, role, content, evidence_json)
                VALUES (?, ?, ?, ?)
                """,
                runId,
                role,
                content,
                evidenceJson);
    }

    private MediaSource mediaSource(ResultSet rs) throws SQLException {
        return new MediaSource(
                rs.getLong("id"),
                rs.getString("media_uid"),
                rs.getString("display_name"),
                rs.getLong("duration_ms"),
                nullableInt(rs, "width"),
                nullableInt(rs, "height"),
                rs.getString("status"),
                rs.getString("object_key"));
    }

    private RunRow runRow(ResultSet rs) throws SQLException {
        return new RunRow(
                rs.getLong("id"),
                rs.getString("run_uid"),
                rs.getString("media_uid"),
                rs.getString("goal"),
                rs.getString("model"),
                rs.getString("status"),
                rs.getString("stage"),
                rs.getString("transcript"),
                rs.getString("report_json"),
                rs.getString("failure_code"),
                rs.getString("failure_message"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private AnalysisJob job(ResultSet rs) throws SQLException {
        return new AnalysisJob(
                rs.getLong("id"),
                rs.getString("run_uid"),
                rs.getString("owner_id"),
                rs.getLong("media_id"),
                rs.getString("goal"),
                rs.getString("model"),
                rs.getInt("attempt_no"),
                rs.getInt("max_attempts"),
                rs.getLong("fence_token"),
                rs.getString("media_uid"),
                rs.getString("display_name"),
                rs.getLong("duration_ms"),
                nullableInt(rs, "width"),
                nullableInt(rs, "height"),
                rs.getString("media_status"),
                rs.getString("object_key"),
                rs.getLong("queue_wait_ms"));
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : ((Number) value).intValue();
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    public record MediaSource(
            long id,
            String mediaUid,
            String displayName,
            long durationMs,
            Integer width,
            Integer height,
            String status,
            String objectKey) {
    }

    public record RunSummaryRow(
            String runUid,
            String mediaUid,
            String goal,
            String model,
            String status,
            String stage,
            int messageCount,
            String createdAt,
            String updatedAt) {
    }

    public record RunRow(
            long id,
            String runUid,
            String mediaUid,
            String goal,
            String model,
            String status,
            String stage,
            String transcript,
            String reportJson,
            String failureCode,
            String failureMessage,
            String createdAt,
            String updatedAt) {
    }

    public record MessageRow(
            String role,
            String content,
            String evidenceJson,
            String createdAt) {
    }

    public record AnalysisJob(
            long id,
            String runUid,
            String ownerId,
            long mediaId,
            String goal,
            String model,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String mediaUid,
            String displayName,
            long durationMs,
            Integer width,
            Integer height,
            String mediaStatus,
            String objectKey,
            long queueWaitMs) {
    }
}
