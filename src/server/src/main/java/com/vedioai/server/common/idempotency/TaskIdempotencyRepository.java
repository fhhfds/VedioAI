package com.vedioai.server.common.idempotency;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TaskIdempotencyRepository {

    private final JdbcTemplate jdbc;

    public TaskIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public StoredResponse lock(String owner, String operation, String key, String hash) {
        jdbc.update("""
                INSERT INTO task_idempotency (owner_id, operation, request_key, request_hash)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE request_key = request_key
                """, owner, operation, key, hash);
        return jdbc.queryForObject("""
                SELECT request_hash, response_status, response_body
                FROM task_idempotency
                WHERE owner_id = ? AND operation = ? AND request_key = ?
                FOR UPDATE
                """, (rs, row) -> new StoredResponse(
                        rs.getString("request_hash"),
                        rs.getObject("response_status", Integer.class),
                        rs.getString("response_body")), owner, operation, key);
    }

    public void complete(String owner, String operation, String key, int status, String body) {
        jdbc.update("""
                UPDATE task_idempotency SET response_status = ?, response_body = ?
                WHERE owner_id = ? AND operation = ? AND request_key = ?
                """, status, body, owner, operation, key);
    }

    public record StoredResponse(String hash, Integer status, String body) {
    }
}
