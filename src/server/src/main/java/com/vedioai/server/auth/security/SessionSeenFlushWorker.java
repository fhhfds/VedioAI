package com.vedioai.server.auth.security;

import java.util.List;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SessionSeenFlushWorker {

    private static final Logger log = LoggerFactory.getLogger(SessionSeenFlushWorker.class);
    private static final int BATCH_SIZE = 500;

    private final SessionGuardCache cache;
    private final JdbcTemplate jdbcTemplate;
    private final WorkerRunner workerRunner;

    public SessionSeenFlushWorker(
            SessionGuardCache cache,
            JdbcTemplate jdbcTemplate,
            WorkerRunner workerRunner) {

        this.cache = cache;
        this.jdbcTemplate = jdbcTemplate;
        this.workerRunner = workerRunner;
    }

    @Scheduled(
            scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.redis.seen-flush-interval-ms:15000}",
            initialDelayString = "15000")
    public void scheduledRun() {
        workerRunner.run("session-seen-flush", cache.isEnabled(), this::runOnce);
    }

    public boolean runOnce() {
        if (!cache.isEnabled()) {
            return false;
        }
        List<Long> guardIds = cache.popDirtySeen(BATCH_SIZE);
        if (guardIds.isEmpty()) {
            return false;
        }
        try {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE auth_session_guard
                    SET last_seen_at = UTC_TIMESTAMP(3), updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ? AND status = 'ACTIVE'
                    """,
                    guardIds,
                    guardIds.size(),
                    (statement, guardId) -> statement.setLong(1, guardId));
            return true;
        } catch (RuntimeException exception) {
            try {
                cache.requeueDirtySeen(guardIds);
            } catch (RuntimeException requeueException) {
                log.warn("session_seen_flush_requeue_failed count={}", guardIds.size());
            }
            log.warn("session_seen_flush_failed count={} type={}",
                    guardIds.size(), exception.getClass().getSimpleName());
            return false;
        }
    }
}