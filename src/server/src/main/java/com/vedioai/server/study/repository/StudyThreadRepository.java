package com.vedioai.server.study.repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.vedioai.server.study.dto.StudyDtos.ThreadSummary;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class StudyThreadRepository {

    private final JdbcTemplate jdbcTemplate;

    public StudyThreadRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public long insertThread(
            String threadUid,
            long workspaceId,
            String ownerId,
            String title,
            String model) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO study_thread (thread_uid, workspace_id, owner_id, title, model)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, threadUid);
            statement.setLong(2, workspaceId);
            statement.setString(3, ownerId);
            statement.setString(4, title);
            statement.setString(5, model);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("study_thread id was not generated");
        }
        return key.longValue();
    }

    public List<ThreadSummary> listThreads(String ownerId, long workspaceId) {
        return jdbcTemplate.query(
                """
                SELECT t.thread_uid, w.workspace_uid, t.title, t.model,
                       t.created_at, t.updated_at,
                       (SELECT st.turn_uid FROM study_turn st
                        WHERE st.thread_id = t.id AND st.active_slot = 1 LIMIT 1) AS active_turn_id,
                       (SELECT COUNT(*) FROM study_turn st WHERE st.thread_id = t.id) AS turn_count
                FROM study_thread t
                JOIN study_workspace w ON w.id = t.workspace_id
                WHERE t.workspace_id = ? AND t.owner_id = ? AND w.archived_at IS NULL
                ORDER BY t.updated_at DESC, t.id DESC
                """,
                (rs, rowNum) -> new ThreadSummary(
                        rs.getString("thread_uid"),
                        rs.getString("workspace_uid"),
                        rs.getString("title"),
                        rs.getString("model"),
                        rs.getString("active_turn_id"),
                        rs.getInt("turn_count"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                workspaceId,
                ownerId);
    }

    public Optional<ThreadRow> findActiveThread(String ownerId, String threadUid) {
        List<ThreadRow> rows = jdbcTemplate.query(
                """
                SELECT t.id, t.thread_uid, t.workspace_id, w.workspace_uid, t.owner_id,
                       t.title, t.model, t.created_at, t.updated_at
                FROM study_thread t
                JOIN study_workspace w ON w.id = t.workspace_id
                WHERE t.thread_uid = ? AND t.owner_id = ? AND w.archived_at IS NULL
                """,
                (rs, rowNum) -> new ThreadRow(
                        rs.getLong("id"),
                        rs.getString("thread_uid"),
                        rs.getLong("workspace_id"),
                        rs.getString("workspace_uid"),
                        rs.getString("owner_id"),
                        rs.getString("title"),
                        rs.getString("model"),
                        instant(rs.getTimestamp("created_at")),
                        instant(rs.getTimestamp("updated_at"))),
                threadUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public void touchThread(long threadId, String model) {
        jdbcTemplate.update(
                "UPDATE study_thread SET model = ?, updated_at = UTC_TIMESTAMP(3) WHERE id = ?",
                model,
                threadId);
    }

    public Optional<TurnRow> findTurnByIdempotencyKey(
            String ownerId,
            long threadId,
            String requestKey) {

        List<TurnRow> rows = jdbcTemplate.query(
                """
                SELECT st.*, t.thread_uid, w.workspace_uid
                FROM study_turn st
                JOIN study_thread t ON t.id = st.thread_id
                JOIN study_workspace w ON w.id = st.workspace_id
                WHERE st.owner_id = ? AND st.thread_id = ? AND st.request_key = ?
                """,
                (rs, rowNum) -> turnRow(rs),
                ownerId,
                threadId,
                requestKey);
        return rows.stream().findFirst();
    }

    public Optional<TurnRow> findRunningTurn(long threadId) {
        List<TurnRow> rows = jdbcTemplate.query(
                """
                SELECT st.*, t.thread_uid, w.workspace_uid
                FROM study_turn st
                JOIN study_thread t ON t.id = st.thread_id
                JOIN study_workspace w ON w.id = st.workspace_id
                WHERE st.thread_id = ? AND st.active_slot = 1
                LIMIT 1
                """,
                (rs, rowNum) -> turnRow(rs),
                threadId);
        return rows.stream().findFirst();
    }

    public Optional<TurnRow> findActiveTurnByUid(String ownerId, String turnUid) {
        List<TurnRow> rows = jdbcTemplate.query(
                """
                SELECT st.*, t.thread_uid, w.workspace_uid
                FROM study_turn st
                JOIN study_thread t ON t.id = st.thread_id
                JOIN study_workspace w ON w.id = st.workspace_id
                WHERE st.turn_uid = ? AND st.owner_id = ? AND w.archived_at IS NULL
                """,
                (rs, rowNum) -> turnRow(rs),
                turnUid,
                ownerId);
        return rows.stream().findFirst();
    }

    public List<TurnRow> listTurns(long threadId) {
        return jdbcTemplate.query(
                """
                SELECT st.*, t.thread_uid, w.workspace_uid
                FROM study_turn st
                JOIN study_thread t ON t.id = st.thread_id
                JOIN study_workspace w ON w.id = st.workspace_id
                WHERE st.thread_id = ?
                ORDER BY st.id ASC
                """,
                (rs, rowNum) -> turnRow(rs),
                threadId);
    }

    public List<TurnRow> listRecentCompletedTurns(long threadId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<TurnRow> desc = jdbcTemplate.query(
                """
                SELECT st.*, t.thread_uid, w.workspace_uid
                FROM study_turn st
                JOIN study_thread t ON t.id = st.thread_id
                JOIN study_workspace w ON w.id = st.workspace_id
                WHERE st.thread_id = ? AND st.status = 'COMPLETED'
                ORDER BY st.id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> turnRow(rs),
                threadId,
                limit);
        List<TurnRow> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        return asc;
    }

    public long insertRunningTurn(
            String turnUid,
            long threadId,
            long workspaceId,
            String ownerId,
            String requestKey,
            String requestHash,
            String question,
            String model,
            String scopeMediaIdsJson,
            long timeoutMillis) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO study_turn
                        (turn_uid, thread_id, workspace_id, owner_id, request_key, request_hash,
                         question, model, scope_media_ids_json, status, active_slot, evidence_status,
                         deadline_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', 1, 'PENDING',
                            DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? MICROSECOND))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, turnUid);
            statement.setLong(2, threadId);
            statement.setLong(3, workspaceId);
            statement.setString(4, ownerId);
            statement.setString(5, requestKey);
            statement.setString(6, requestHash);
            statement.setString(7, question);
            statement.setString(8, model);
            statement.setString(9, scopeMediaIdsJson);
            statement.setLong(10, Math.max(1000L, timeoutMillis) * 1000L);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("study_turn id was not generated");
        }
        return key.longValue();
    }

    public void insertMessageIgnore(
            long threadId,
            long turnId,
            String role,
            String content,
            String citationsJson,
            String toolStepsJson,
            String usageJson) {

        jdbcTemplate.update(
                """
                INSERT IGNORE INTO study_message
                    (thread_id, turn_id, role, content, citations_json, tool_steps_json, usage_json)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                threadId,
                turnId,
                role,
                content,
                citationsJson,
                toolStepsJson,
                usageJson);
    }

    public List<MessageRow> listMessages(long threadId) {
        return jdbcTemplate.query(
                """
                SELECT m.id, st.turn_uid, m.role, m.content,
                       m.citations_json, m.tool_steps_json, m.usage_json, m.created_at
                FROM study_message m
                JOIN study_turn st ON st.id = m.turn_id
                WHERE m.thread_id = ?
                ORDER BY m.id ASC
                """,
                (rs, rowNum) -> new MessageRow(
                        rs.getLong("id"),
                        rs.getString("turn_uid"),
                        rs.getString("role"),
                        rs.getString("content"),
                        rs.getString("citations_json"),
                        rs.getString("tool_steps_json"),
                        rs.getString("usage_json"),
                        instant(rs.getTimestamp("created_at"))),
                threadId);
    }

    public boolean completeTurn(
            long turnId,
            String evidenceStatus,
            String answerText,
            String citationsJson,
            String toolStepsJson,
            String usageJson) {

        return jdbcTemplate.update(
                """
                UPDATE study_turn
                SET status = 'COMPLETED',
                    active_slot = NULL,
                    evidence_status = ?,
                    answer_text = ?,
                    citations_json = ?,
                    tool_steps_json = ?,
                    usage_json = ?,
                    failure_code = NULL,
                    failure_message = NULL,
                    finished_at = UTC_TIMESTAMP(3),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'RUNNING'
                """,
                evidenceStatus,
                answerText,
                citationsJson,
                toolStepsJson,
                usageJson,
                turnId) == 1;
    }

    public boolean finishTurnNonCompleted(
            long turnId,
            String status,
            String failureCode,
            String failureMessage,
            String partialAnswer,
            String toolStepsJson,
            String usageJson) {

        String safeMessage = failureMessage == null
                ? null
                : (failureMessage.length() > 500 ? failureMessage.substring(0, 500) : failureMessage);
        return jdbcTemplate.update(
                """
                UPDATE study_turn
                SET status = ?,
                    active_slot = NULL,
                    evidence_status = CASE WHEN evidence_status = 'PENDING' THEN 'INSUFFICIENT' ELSE evidence_status END,
                    answer_text = COALESCE(?, answer_text),
                    tool_steps_json = COALESCE(?, tool_steps_json),
                    usage_json = COALESCE(?, usage_json),
                    failure_code = ?,
                    failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'RUNNING'
                """,
                status,
                partialAnswer,
                toolStepsJson,
                usageJson,
                failureCode,
                safeMessage,
                turnId) == 1;
    }

    public boolean requestCancel(long turnId) {
        return jdbcTemplate.update(
                """
                UPDATE study_turn
                SET cancel_requested = 1, updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'RUNNING'
                """,
                turnId) == 1;
    }

    public boolean isCancelRequested(long turnId) {
        Boolean flag = jdbcTemplate.queryForObject(
                "SELECT cancel_requested = 1 FROM study_turn WHERE id = ?",
                Boolean.class,
                turnId);
        return Boolean.TRUE.equals(flag);
    }

    public List<ExpiredTurn> findExpiredRunningTurns(int limit) {
        return jdbcTemplate.query(
                """
                SELECT id, turn_uid
                FROM study_turn
                WHERE status = 'RUNNING' AND deadline_at <= UTC_TIMESTAMP(3)
                ORDER BY id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new ExpiredTurn(rs.getLong("id"), rs.getString("turn_uid")),
                limit);
    }

    public Map<String, MediaAccessState> findMediaAccessStates(
            String ownerId,
            long workspaceId,
            Collection<String> mediaUids) {

        if (mediaUids == null || mediaUids.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(mediaUids.size(), "?"));
        List<Object> args = new ArrayList<>(mediaUids.size() + 1);
        args.add(ownerId);
        args.addAll(mediaUids);
        Map<String, String> mediaStatuses = new HashMap<>();
        jdbcTemplate.query(
                """
                SELECT media_uid, status, deleted_at
                FROM media
                WHERE owner_id = ? AND media_uid IN (""" + placeholders + ")",
                rs -> {
                    boolean deleted = rs.getTimestamp("deleted_at") != null
                            || "DELETED".equals(rs.getString("status"));
                    mediaStatuses.put(
                            rs.getString("media_uid"),
                            deleted ? "DELETED" : rs.getString("status"));
                },
                args.toArray());

        List<Object> wsArgs = new ArrayList<>(mediaUids.size() + 2);
        wsArgs.add(workspaceId);
        wsArgs.add(ownerId);
        wsArgs.addAll(mediaUids);
        Set<String> inWorkspace = new HashSet<>(jdbcTemplate.queryForList(
                """
                SELECT m.media_uid
                FROM study_workspace_media wm
                JOIN study_workspace w ON w.id = wm.workspace_id
                JOIN media m ON m.id = wm.media_id
                WHERE wm.workspace_id = ? AND w.owner_id = ? AND w.archived_at IS NULL
                  AND m.media_uid IN (""" + placeholders + ")",
                String.class,
                wsArgs.toArray()));

        Map<String, MediaAccessState> states = new HashMap<>();
        for (String uid : mediaUids) {
            String status = mediaStatuses.get(uid);
            states.put(uid, new MediaAccessState(status, inWorkspace.contains(uid)));
        }
        return states;
    }

    private static TurnRow turnRow(ResultSet rs) throws SQLException {
        return new TurnRow(
                rs.getLong("id"),
                rs.getString("turn_uid"),
                rs.getLong("thread_id"),
                rs.getString("thread_uid"),
                rs.getLong("workspace_id"),
                rs.getString("workspace_uid"),
                rs.getString("owner_id"),
                rs.getString("request_key"),
                rs.getString("request_hash"),
                rs.getString("question"),
                rs.getString("model"),
                rs.getString("scope_media_ids_json"),
                rs.getString("status"),
                rs.getString("evidence_status"),
                rs.getString("answer_text"),
                rs.getString("citations_json"),
                rs.getString("tool_steps_json"),
                rs.getString("usage_json"),
                rs.getString("failure_code"),
                rs.getString("failure_message"),
                rs.getBoolean("cancel_requested"),
                instant(rs.getTimestamp("deadline_at")),
                instant(rs.getTimestamp("created_at")),
                nullableInstant(rs.getTimestamp("finished_at")));
    }

    private static String instant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH.toString() : timestamp.toInstant().toString();
    }

    private static String nullableInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    public record ThreadRow(
            long id,
            String threadUid,
            long workspaceId,
            String workspaceUid,
            String ownerId,
            String title,
            String model,
            String createdAt,
            String updatedAt) {
    }

    public record TurnRow(
            long id,
            String turnUid,
            long threadId,
            String threadUid,
            long workspaceId,
            String workspaceUid,
            String ownerId,
            String requestKey,
            String requestHash,
            String question,
            String model,
            String scopeMediaIdsJson,
            String status,
            String evidenceStatus,
            String answerText,
            String citationsJson,
            String toolStepsJson,
            String usageJson,
            String failureCode,
            String failureMessage,
            boolean cancelRequested,
            String deadlineAt,
            String createdAt,
            String finishedAt) {
    }

    public record MessageRow(
            long id,
            String turnUid,
            String role,
            String content,
            String citationsJson,
            String toolStepsJson,
            String usageJson,
            String createdAt) {
    }

    public record ExpiredTurn(long id, String turnUid) {
    }

    public record MediaAccessState(String status, boolean inWorkspace) {
    }
}
