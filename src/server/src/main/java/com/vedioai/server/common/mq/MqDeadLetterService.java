package com.vedioai.server.common.mq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class MqDeadLetterService {

    private static final Logger log = LoggerFactory.getLogger(MqDeadLetterService.class);
    private static final String CODE = "MQ_RETRY_EXHAUSTED";
    private static final String MESSAGE = "任务重试次数已用尽";

    private final JdbcTemplate jdbcTemplate;

    public MqDeadLetterService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void markFailed(MqJobMessage message) {
        markFailed(message, CODE, MESSAGE);
    }

    public void markPublishFailed(MqJobMessage message) {
        markFailed(message, "MQ_PUBLISH_FAILED", "消息投递失败");
    }

    public void markExecutionUnknown(MqJobMessage message) {
        markFailed(message, "MQ_EXECUTION_UNKNOWN", "执行租约已过期，模型调用结果待核对");
    }

    private void markFailed(MqJobMessage message, String code, String reason) {
        int updated = switch (message.jobType()) {
            case MqJobTypes.MEDIA_INGEST -> updateMediaIngest(message.jobId(), code, reason);
            case MqJobTypes.ANALYSIS -> jdbcTemplate.update(
                    """
                    UPDATE analysis_run
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = ?, failure_message = ?,
                        finished_at = UTC_TIMESTAMP(3),
                        lease_owner = NULL, lease_until = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE run_uid = ? AND status IN ('QUEUED','RUNNING')
                    """,
                    code, reason, message.jobId());
            case MqJobTypes.NARRATION_SCRIPT -> jdbcTemplate.update(
                    """
                    UPDATE narration_project
                    SET status = 'FAILED', script_error = ?,
                        lease_until = NULL, updated_at = UTC_TIMESTAMP(3)
                    WHERE project_uid = ? AND status IN ('QUEUED','GENERATING')
                    """,
                    reason, message.jobId());
            case MqJobTypes.NARRATION_RENDER -> jdbcTemplate.update(
                    """
                    UPDATE narration_render
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = ?, failure_message = ?,
                        finished_at = UTC_TIMESTAMP(3),
                        lease_owner = NULL, lease_until = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE render_uid = ? AND status IN ('QUEUED','RUNNING')
                    """,
                    code, reason, message.jobId());
            case MqJobTypes.PUBLISH_BATCH -> jdbcTemplate.update(
                    """
                    UPDATE publish_batch
                    SET status = 'FAILED', failure_message = ?,
                        lease_until = NULL, finished_at = UTC_TIMESTAMP(3),
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE batch_uid = ? AND status IN ('QUEUED','RUNNING')
                    """,
                    reason, message.jobId());
            case MqJobTypes.STUDY_INDEX -> jdbcTemplate.update(
                    """
                    UPDATE study_media_index
                    SET status = 'FAILED', stage = 'FAILED',
                        failure_code = ?, failure_message = ?,
                        finished_at = UTC_TIMESTAMP(3),
                        lease_owner = NULL, lease_until = NULL,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE index_job_uid = ? AND status IN ('QUEUED','RUNNING')
                    """,
                    code, reason, message.jobId());
            default -> 0;
        };
        if (updated == 0) {
            log.info("mq_dead_letter_no_db_change jobType={} jobId={}",
                    message.jobType(), message.jobId());
        } else {
            log.warn("mq_dead_letter_marked_failed jobType={} jobId={}",
                    message.jobType(), message.jobId());
        }
    }

    private int updateMediaIngest(String jobId, String code, String reason) {
        int updated = jdbcTemplate.update(
                """
                UPDATE job
                SET status = 'FAILED', stage = 'FAILED',
                    failure_code = ?, failure_message = ?,
                    finished_at = UTC_TIMESTAMP(3),
                    lease_owner = NULL, lease_until = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE job_uid = ? AND job_type = 'MEDIA_INGEST'
                  AND status IN ('QUEUED','RUNNING')
                """,
                code, reason, jobId);
        if (updated > 0) {
            jdbcTemplate.update(
                    """
                    UPDATE media m
                    JOIN job j ON j.media_id = m.id
                    SET m.status = 'FAILED',
                        m.failure_code = ?,
                        m.failure_message = ?,
                        m.version = m.version + 1,
                        m.updated_at = UTC_TIMESTAMP(3)
                    WHERE j.job_uid = ? AND m.status = 'PROBE_PENDING'
                    """,
                    code, reason, jobId);
            jdbcTemplate.update(
                    """
                    UPDATE upload_session s
                    JOIN media m ON m.source_upload_session_id = s.id
                    JOIN job j ON j.media_id = m.id
                    SET s.status = 'FAILED',
                        s.failure_code = ?,
                        s.failure_message = ?,
                        s.terminal_at = UTC_TIMESTAMP(3),
                        s.version = s.version + 1,
                        s.updated_at = UTC_TIMESTAMP(3)
                    WHERE j.job_uid = ?
                      AND s.status NOT IN ('COMPLETED','FAILED','CANCELLED','EXPIRED')
                    """,
                    code, reason, jobId);
        }
        return updated;
    }
}