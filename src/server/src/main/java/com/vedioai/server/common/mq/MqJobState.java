package com.vedioai.server.common.mq;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MqJobState {

    enum Type {
        MEDIA(MqJobTypes.MEDIA_INGEST, MqRoutes.MEDIA_INGEST, "job", "job_uid", "RUNNING", "available_at",
                " AND job_type = 'MEDIA_INGEST'", ", lease_owner = NULL, execution_id = NULL, stage = 'QUEUED'"),
        ANALYSIS(MqJobTypes.ANALYSIS, MqRoutes.AI_ANALYSIS, "analysis_run", "run_uid", "RUNNING", "next_attempt_at",
                "", ", lease_owner = NULL, execution_id = NULL, stage = 'QUEUED'"),
        SCRIPT(MqJobTypes.NARRATION_SCRIPT, MqRoutes.AI_GENERATE, "narration_project", "project_uid", "GENERATING",
                "next_attempt_at", "", ""),
        RENDER(MqJobTypes.NARRATION_RENDER, MqRoutes.MEDIA_EXPORT, "narration_render", "render_uid", "RUNNING",
                "next_attempt_at", "", ", lease_owner = NULL, execution_id = NULL, stage = 'QUEUED'"),
        PUBLISH(MqJobTypes.PUBLISH_BATCH, MqRoutes.PUBLISH_BATCH, "publish_batch", "batch_uid", "RUNNING",
                "next_attempt_at", "", ""),
        STUDY_INDEX(MqJobTypes.STUDY_INDEX, MqRoutes.STUDY_INDEX, "study_media_index", "index_job_uid", "RUNNING",
                "next_attempt_at", "", ", lease_owner = NULL, execution_id = NULL, stage = 'QUEUED'");

        final String jobType;
        final String route;
        final String table;
        final String uid;
        final String running;
        final String due;
        final String scope;
        final String release;

        Type(String jobType, String route, String table, String uid, String running, String due,
                String scope, String release) {
            this.jobType = jobType;
            this.route = route;
            this.table = table;
            this.uid = uid;
            this.running = running;
            this.due = due;
            this.scope = scope;
            this.release = release;
        }

        boolean canCallModel() {
            return this == ANALYSIS || this == SCRIPT || this == RENDER;
        }

        String availableStage() {
            return this == ANALYSIS || this == STUDY_INDEX ? " AND stage <> 'WAITING_TRANSCRIPT'" : "";
        }

        static Type find(String name) {
            for (Type type : values()) {
                if (type.jobType.equals(name)) {
                    return type;
                }
            }
            return null;
        }
    }

    private final JdbcTemplate jdbc;

    public MqJobState(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    LocalDateTime now() {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);
    }

    Job lock(Type type, String uid) {
        return jdbc.query("""
                SELECT status, mq_event_uid, fence_token, attempt_no, max_attempts,
                       (COALESCE(%s <= UTC_TIMESTAMP(3), TRUE)%s) AS due,
                       COALESCE(lease_until <= UTC_TIMESTAMP(3), FALSE) AS expired
                FROM %s WHERE %s = ?%s FOR UPDATE
                """.formatted(type.due, type.availableStage(), type.table, type.uid, type.scope), (rs, row) ->
                new Job(rs.getString("status"), rs.getString("mq_event_uid"),
                        rs.getLong("fence_token"), rs.getBoolean("due"), rs.getBoolean("expired"),
                        rs.getInt("attempt_no"), rs.getInt("max_attempts")),
                uid).stream().findFirst().orElse(null);
    }

    void bind(Type type, String uid, String eventUid, LocalDateTime due, int attempts) {
        jdbc.update("UPDATE " + type.table + " SET mq_event_uid = ?, " + type.due + " = ?, max_attempts = GREATEST(max_attempts, ?) WHERE "
                + type.uid + " = ? AND status = 'QUEUED'" + type.scope, eventUid, due, attempts, uid);
    }

    void release(Type type, String uid, String eventUid, LocalDateTime due) {
        jdbc.update("""
                UPDATE %s SET status = 'QUEUED', mq_event_uid = ?, %s = ?,
                    lease_until = NULL, updated_at = UTC_TIMESTAMP(3)%s WHERE %s = ?%s
                """.formatted(type.table, type.due, type.release, type.uid, type.scope), eventUid, due, uid);
    }

    List<String> expiredModelExecutions(Type type, int limit) {
        return jdbc.queryForList("""
                SELECT %s FROM %s WHERE status = ? AND mq_event_uid IS NOT NULL
                    AND lease_until <= UTC_TIMESTAMP(3)%s ORDER BY id LIMIT ?
                """.formatted(type.uid, type.table, type.scope), String.class, type.running, limit);
    }

    List<String> stalled(Type type, int limit) {
        return jdbc.queryForList("""
                SELECT %s FROM %s
                WHERE ((status = ? AND lease_until <= UTC_TIMESTAMP(3))
                    OR (status = 'QUEUED' AND COALESCE(%s <= UTC_TIMESTAMP(3), TRUE) AND (
                        mq_event_uid IS NULL OR EXISTS (
                            SELECT 1 FROM mq_outbox WHERE event_uid = %s.mq_event_uid AND (
                                status = 'DEAD' OR (status = 'SENT'
                                  AND sent_at <= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)))))))
                    %s%s ORDER BY id LIMIT ?
                """.formatted(type.uid, type.table, type.due, type.table, type.scope, type.availableStage()),
                String.class, type.running, limit);
    }

    record Job(String status, String eventUid, long fence, boolean due, boolean expired, int attempts, int maxAttempts) {
        boolean queued() {
            return "QUEUED".equals(status);
        }
    }
}
