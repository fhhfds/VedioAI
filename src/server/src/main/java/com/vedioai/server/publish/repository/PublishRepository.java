package com.vedioai.server.publish.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PublishRepository {

    private static final int LEASE_SECONDS = 900;

    private final JdbcTemplate jdbcTemplate;

    public PublishRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public String createTarget(String ownerId, String name) {
        String targetUid = "ptg_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO publish_target (target_uid, owner_id, name, target_type, enabled)
                VALUES (?, ?, ?, 'LOCAL_OUTBOX', TRUE)
                """,
                targetUid,
                ownerId,
                name);
        return targetUid;
    }

    public List<TargetRow> listTargets(String ownerId) {
        return jdbcTemplate.query(
                """
                SELECT target_uid, name, target_type, enabled, created_at
                FROM publish_target
                WHERE owner_id = ?
                ORDER BY id DESC
                """,
                (rs, rowNum) -> new TargetRow(
                        rs.getString("target_uid"),
                        rs.getString("name"),
                        rs.getString("target_type"),
                        rs.getBoolean("enabled"),
                        instant(rs.getTimestamp("created_at"))),
                ownerId);
    }

    public Optional<TargetRow> findTarget(String ownerId, String targetUid) {
        List<TargetRow> rows = jdbcTemplate.query(
                """
                SELECT target_uid, name, target_type, enabled, created_at
                FROM publish_target
                WHERE owner_id = ? AND target_uid = ?
                """,
                (rs, rowNum) -> new TargetRow(
                        rs.getString("target_uid"),
                        rs.getString("name"),
                        rs.getString("target_type"),
                        rs.getBoolean("enabled"),
                        instant(rs.getTimestamp("created_at"))),
                ownerId,
                targetUid);
        return rows.stream().findFirst();
    }

    public long targetId(String ownerId, String targetUid) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM publish_target WHERE owner_id = ? AND target_uid = ?",
                Long.class,
                ownerId,
                targetUid);
        return id == null ? -1 : id;
    }

    @Transactional
    public String createBatch(
            String ownerId,
            String batchUid,
            long targetId,
            List<ItemSeed> items) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO publish_batch
                        (batch_uid, owner_id, target_id, status, item_count)
                    VALUES (?, ?, ?, 'QUEUED', ?)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, batchUid);
            statement.setString(2, ownerId);
            statement.setLong(3, targetId);
            statement.setInt(4, items.size());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("publish batch id was not generated");
        }
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO publish_item
                    (batch_id, row_key, artifact_id, payload_json, status)
                VALUES (?, ?, ?, ?, 'PENDING')
                """,
                items.stream()
                        .map(item -> new Object[] {
                                key.longValue(),
                                item.rowKey(),
                                item.artifactId(),
                                item.payloadJson()
                        })
                        .toList());
        return batchUid;
    }

    public Optional<BatchRow> findBatch(String ownerId, String batchUid) {
        List<BatchRow> rows = jdbcTemplate.query(
                """
                SELECT b.id, b.batch_uid, b.owner_id, b.status, b.item_count,
                       b.attempt_no, b.max_attempts, b.fence_token,
                       b.failure_message, b.created_at, b.updated_at, b.finished_at,
                       t.target_uid, t.name AS target_name, t.target_type
                FROM publish_batch b
                JOIN publish_target t ON t.id = b.target_id
                WHERE b.owner_id = ? AND b.batch_uid = ?
                """,
                (rs, rowNum) -> batchRow(rs),
                ownerId,
                batchUid);
        return rows.stream().findFirst();
    }

    public List<ItemRow> items(long batchId) {
        return jdbcTemplate.query(
                """
                SELECT row_key, artifact_id, payload_json, status, remote_id,
                       receipt_json, last_error, attempt_no
                FROM publish_item
                WHERE batch_id = ?
                ORDER BY id
                """,
                (rs, rowNum) -> new ItemRow(
                        rs.getString("row_key"),
                        rs.getString("artifact_id"),
                        rs.getString("payload_json"),
                        rs.getString("status"),
                        rs.getString("remote_id"),
                        rs.getString("receipt_json"),
                        rs.getString("last_error"),
                        rs.getInt("attempt_no")),
                batchId);
    }

    @Transactional
    public Optional<BatchJob> claimBatch() {
        return claimBatch(null, null);
    }

    @Transactional
    public Optional<BatchJob> claimBatchByUid(String batchUid, String eventUid) {
        return claimBatch(batchUid, eventUid);
    }

    private Optional<BatchJob> claimBatch(String batchUid, String eventUid) {
        String uidCondition = batchUid == null ? "" : " AND b.batch_uid = ?";
        if (eventUid != null) {
            uidCondition += " AND b.status = 'QUEUED' AND (b.mq_event_uid IS NULL OR b.mq_event_uid = ?)";
        }
        Object[] claimArgs = eventUid == null ? new Object[] { batchUid } : new Object[] { batchUid, eventUid };
        String sql = """
                SELECT b.id, b.batch_uid, b.owner_id, b.status, b.item_count,
                       b.attempt_no, b.max_attempts, b.fence_token,
                       TIMESTAMPDIFF(MICROSECOND, b.created_at, UTC_TIMESTAMP(3)) DIV 1000
                           AS queue_wait_ms,
                       t.target_uid, t.name AS target_name, t.target_type
                FROM publish_batch b
                JOIN publish_target t ON t.id = b.target_id
                WHERE ((b.status = 'QUEUED') AND COALESCE(b.next_attempt_at <= UTC_TIMESTAMP(3), TRUE)
                   OR (b.status = 'RUNNING' AND b.lease_until < UTC_TIMESTAMP(3)))
                """ + uidCondition + """
                ORDER BY b.id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """;
        java.util.function.Function<java.sql.ResultSet, BatchJob> mapper = rs -> {
            try {
                return new BatchJob(
                        rs.getLong("id"),
                        rs.getString("batch_uid"),
                        rs.getString("owner_id"),
                        rs.getString("status"),
                        rs.getInt("item_count"),
                        rs.getInt("attempt_no"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fence_token"),
                        rs.getString("target_uid"),
                        rs.getString("target_name"),
                        rs.getString("target_type"),
                        rs.getLong("queue_wait_ms"));
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        };
        List<BatchJob> rows = batchUid == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs))
                : jdbcTemplate.query(sql, (rs, rowNum) -> mapper.apply(rs), claimArgs);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        BatchJob job = rows.get(0);
        int nextAttempt = job.attemptNo() + 1;
        if (nextAttempt > job.maxAttempts()) {
            jdbcTemplate.update(
                    """
                    UPDATE publish_batch
                    SET status = 'FAILED', failure_message = '发布重试次数已用尽',
                        lease_until = NULL, finished_at = UTC_TIMESTAMP(3),
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """,
                    job.id());
            return Optional.empty();
        }

        long nextFence = job.fenceToken() + 1;
        jdbcTemplate.update(
                """
                UPDATE publish_batch
                SET status = 'RUNNING', attempt_no = ?, fence_token = ?,
                    lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                nextAttempt,
                nextFence,
                LEASE_SECONDS,
                job.id());
        return Optional.of(new BatchJob(
                job.id(),
                job.batchUid(),
                job.ownerId(),
                "RUNNING",
                job.itemCount(),
                nextAttempt,
                job.maxAttempts(),
                nextFence,
                job.targetUid(),
                job.targetName(),
                job.targetType(),
                job.queueWaitMs()));
    }

    public boolean renewBatchLease(long id, long fenceToken, int extendSeconds) {
        return jdbcTemplate.update(
                """
                UPDATE publish_batch
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """,
                extendSeconds,
                id,
                fenceToken) == 1;
    }

    public List<ItemRow> pendingItems(long batchId) {
        return jdbcTemplate.query(
                """
                SELECT row_key, artifact_id, payload_json, status, remote_id,
                       receipt_json, last_error, attempt_no
                FROM publish_item
                WHERE batch_id = ? AND status = 'PENDING'
                ORDER BY id
                """,
                (rs, rowNum) -> new ItemRow(
                        rs.getString("row_key"),
                        rs.getString("artifact_id"),
                        rs.getString("payload_json"),
                        rs.getString("status"),
                        rs.getString("remote_id"),
                        rs.getString("receipt_json"),
                        rs.getString("last_error"),
                        rs.getInt("attempt_no")),
                batchId);
    }

    public boolean completeItem(BatchJob job, String rowKey, String status,
            String remoteId, String receipt, String error) {
        return jdbcTemplate.update("""
                UPDATE publish_item i JOIN publish_batch b ON b.id = i.batch_id
                SET i.status = ?, i.remote_id = ?, i.receipt_json = ?, i.last_error = ?,
                    i.attempt_no = i.attempt_no + 1, i.updated_at = UTC_TIMESTAMP(3)
                WHERE i.batch_id = ? AND i.row_key = ? AND i.status = 'PENDING'
                  AND b.status = 'RUNNING' AND b.fence_token = ? AND b.lease_until > UTC_TIMESTAMP(3)
                """, status, remoteId, receipt, error, job.id(), rowKey, job.fenceToken()) == 1;
    }

    public boolean finishClaimedBatch(BatchJob job, String status) {
        return jdbcTemplate.update("""
                UPDATE publish_batch SET status = ?, failure_message = NULL, lease_until = NULL,
                    finished_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'RUNNING' AND fence_token = ? AND lease_until > UTC_TIMESTAMP(3)
                """, status, job.id(), job.fenceToken()) == 1;
    }

    public void markItemSent(long batchId, String rowKey, String remoteId, String receipt) {
        jdbcTemplate.update(
                """
                UPDATE publish_item
                SET status = 'SENT', remote_id = ?, receipt_json = ?,
                    last_error = NULL, attempt_no = attempt_no + 1,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE batch_id = ? AND row_key = ?
                """,
                remoteId,
                receipt,
                batchId,
                rowKey);
    }

    public void finishBatch(long batchId, String status, String message) {
        jdbcTemplate.update(
                """
                UPDATE publish_batch
                SET status = ?, failure_message = ?, lease_until = NULL,
                    finished_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3)
                WHERE id = ?
                """,
                status,
                message,
                batchId);
    }

    @Transactional
    public boolean retryBatch(String ownerId, String batchUid) {
        Optional<BatchRow> found = findBatch(ownerId, batchUid);
        if (found.isEmpty()) {
            return false;
        }
        BatchRow batch = found.get();
        if (!"PARTIAL".equals(batch.status()) && !"FAILED".equals(batch.status())) {
            return false;
        }
        int requeued = jdbcTemplate.update("""
                UPDATE publish_batch
                SET status = 'QUEUED', attempt_no = 0, failure_message = NULL,
                    lease_until = NULL, finished_at = NULL,
                    next_attempt_at = NULL, mq_event_uid = NULL, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status IN ('PARTIAL', 'FAILED')
                """, batch.id());
        if (requeued == 0) {
            return false;
        }
        jdbcTemplate.update("""
                UPDATE publish_item SET status = 'PENDING', available_at = UTC_TIMESTAMP(3),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE batch_id = ? AND status = 'FAILED'
                """, batch.id());
        return true;
    }

    public List<ItemRow> itemsByStatus(long batchId, String status) {
        return jdbcTemplate.query(
                """
                SELECT row_key, artifact_id, payload_json, status, remote_id,
                       receipt_json, last_error, attempt_no
                FROM publish_item
                WHERE batch_id = ? AND status = ?
                ORDER BY id
                """,
                (rs, rowNum) -> new ItemRow(
                        rs.getString("row_key"),
                        rs.getString("artifact_id"),
                        rs.getString("payload_json"),
                        rs.getString("status"),
                        rs.getString("remote_id"),
                        rs.getString("receipt_json"),
                        rs.getString("last_error"),
                        rs.getInt("attempt_no")),
                batchId,
                status);
    }

    private BatchRow batchRow(ResultSet rs) throws SQLException {
        return new BatchRow(
                rs.getLong("id"),
                rs.getString("batch_uid"),
                rs.getString("owner_id"),
                rs.getString("status"),
                rs.getInt("item_count"),
                rs.getInt("attempt_no"),
                rs.getInt("max_attempts"),
                rs.getLong("fence_token"),
                rs.getString("failure_message"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")),
                nullableInstant(rs.getTimestamp("finished_at")),
                rs.getString("target_uid"),
                rs.getString("target_name"),
                rs.getString("target_type"));
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    private static String nullableInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    public record TargetRow(
            String targetUid,
            String name,
            String type,
            boolean enabled,
            String createdAt) {
    }

    public record ItemSeed(String rowKey, long artifactId, String payloadJson) {
    }

    public record ItemRow(
            String rowKey,
            String artifactId,
            String payloadJson,
            String status,
            String remoteId,
            String receipt,
            String lastError,
            int attemptNo) {
    }

    public record BatchRow(
            long id,
            String batchUid,
            String ownerId,
            String status,
            int itemCount,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String failureMessage,
            String createdAt,
            String updatedAt,
            String finishedAt,
            String targetUid,
            String targetName,
            String targetType) {
    }

    public record BatchJob(
            long id,
            String batchUid,
            String ownerId,
            String status,
            int itemCount,
            int attemptNo,
            int maxAttempts,
            long fenceToken,
            String targetUid,
            String targetName,
            String targetType,
            long queueWaitMs) {
    }
}