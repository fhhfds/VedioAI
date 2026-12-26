package com.vedioai.server.common.mq;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MqOutboxRepository {

    private static final String COLUMNS = """
            SELECT id, event_uid, exchange_name, routing_key,
                   payload_json, attempt_no, status, claim_token
            FROM mq_outbox
            """;

    private final JdbcTemplate jdbc;

    public MqOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(String eventId, String exchange, String route, String payload, LocalDateTime due) {
        jdbc.update("""
                INSERT INTO mq_outbox (event_uid, exchange_name, routing_key, payload_json, next_run_at)
                VALUES (?, ?, ?, CAST(? AS JSON), ?)
                ON DUPLICATE KEY UPDATE event_uid = event_uid
                """, eventId, exchange, route, payload, due);
    }

    Optional<OutboxEvent> findByEventUid(String eventUid) {
        return jdbc.query(COLUMNS + " WHERE event_uid = ?", this::event, eventUid)
                .stream().findFirst();
    }

    List<OutboxEvent> findDue(int limit) {
        return jdbc.query(COLUMNS + """
                WHERE status = 'PENDING' AND next_run_at <= UTC_TIMESTAMP(3)
                  AND (claim_until IS NULL OR claim_until <= UTC_TIMESTAMP(3))
                ORDER BY next_run_at, id LIMIT ?
                """, this::event, Math.max(1, limit));
    }

    boolean claim(OutboxEvent event, long leaseMs) {
        return jdbc.update("""
                UPDATE mq_outbox SET claim_until = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(3)),
                    claim_token = claim_token + 1
                WHERE id = ? AND claim_token = ? AND status = 'PENDING'
                  AND next_run_at <= UTC_TIMESTAMP(3)
                  AND (claim_until IS NULL OR claim_until <= UTC_TIMESTAMP(3))
                """, leaseMs * 1000, event.id(), event.claimToken()) == 1;
    }

    boolean markSent(OutboxEvent event) {
        return jdbc.update("""
                UPDATE mq_outbox SET status = 'SENT', attempt_no = attempt_no + 1,
                    sent_at = UTC_TIMESTAMP(3), claim_until = NULL, last_error = NULL
                WHERE id = ? AND claim_token = ? AND status = 'PENDING'
                """, event.id(), event.claimToken() + 1) == 1;
    }

    boolean markFailed(OutboxEvent event, String error, int delay, boolean dead) {
        return jdbc.update("""
                UPDATE mq_outbox SET status = ?, attempt_no = attempt_no + 1,
                    last_error = ?, claim_until = NULL,
                    next_run_at = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(3))
                WHERE id = ? AND claim_token = ? AND status = 'PENDING'
                """, dead ? "DEAD" : "PENDING",
                error.substring(0, Math.min(500, error.length())), delay,
                event.id(), event.claimToken() + 1) == 1;
    }

    void replaySent(String eventUid) {
        jdbc.update("""
                UPDATE mq_outbox SET status = 'PENDING', attempt_no = 0,
                    next_run_at = UTC_TIMESTAMP(3), sent_at = NULL
                WHERE event_uid = ? AND status = 'SENT'
                  AND sent_at <= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 MINUTE)
                """, eventUid);
    }

    private OutboxEvent event(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new OutboxEvent(rs.getLong("id"), rs.getString("event_uid"),
                rs.getString("exchange_name"), rs.getString("routing_key"), rs.getString("payload_json"),
                rs.getInt("attempt_no"), rs.getString("status"), rs.getLong("claim_token"));
    }

    record OutboxEvent(long id, String eventUid, String exchangeName, String routingKey,
            String payloadJson, int attemptNo, String status, long claimToken) {
    }
}
