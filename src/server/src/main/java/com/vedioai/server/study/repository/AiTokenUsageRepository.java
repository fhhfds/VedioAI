package com.vedioai.server.study.repository;

import java.util.List;

import com.vedioai.server.study.dto.StudyDtos.ScenarioUsageView;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AiTokenUsageRepository {

    private final JdbcTemplate jdbcTemplate;

    public AiTokenUsageRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void lockOwnerGuard(String ownerId) {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);
    }

    public void lockProviderQuotaGuard(String provider, String quotaGroup) {
        jdbcTemplate.update(
                """
                INSERT INTO study_provider_quota_guard (provider, quota_group) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE quota_group = quota_group
                """,
                provider,
                quotaGroup);
    }

    public int countProviderInFlight(String provider, String quotaGroup) {
        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_token_usage
                WHERE provider = ? AND quota_group = ? AND status = 'RESERVED'
                  AND created_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)
                """,
                Integer.class,
                provider,
                quotaGroup);
    }

    public int countProviderScenarioInFlight(String provider, String quotaGroup, String scenario) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM ai_token_usage
                WHERE provider = ? AND quota_group = ? AND scenario = ? AND status = 'RESERVED'
                  AND created_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)
                """, Integer.class, provider, quotaGroup, scenario);
    }

    public int countInFlight(String ownerId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_token_usage
                WHERE owner_id = ? AND status = 'RESERVED'
                  AND created_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)
                """,
                Integer.class,
                ownerId);
        return count == null ? 0 : count;
    }

    public long sumTodayUsedTokens(String ownerId) {
        Long sum = jdbcTemplate.queryForObject(
                """
                SELECT COALESCE(SUM(
                    CASE
                        WHEN status = 'RESERVED' THEN reserved_tokens
                        WHEN total_tokens IS NOT NULL THEN total_tokens
                        WHEN status = 'UNKNOWN' THEN reserved_tokens
                        ELSE 0
                    END
                ), 0)
                FROM ai_token_usage
                WHERE owner_id = ?
                  AND created_at >= CAST(UTC_DATE() AS DATETIME(3))
                """,
                Long.class,
                ownerId);
        return sum == null ? 0L : sum;
    }

    public void insertReserved(
            String callUid,
            String ownerId,
            String refType,
            String refUid,
            String scenario,
            String provider,
            String quotaGroup,
            String model,
            String configVersion,
            int reservedTokens,
            String traceId) {

        jdbcTemplate.update(
                """
                INSERT INTO ai_token_usage
                    (call_uid, owner_id, ref_type, ref_uid, scenario, provider, quota_group,
                     model, config_version, status, reserved_tokens, usage_source, trace_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?, 'UNKNOWN', ?)
                """,
                callUid,
                ownerId,
                refType,
                refUid,
                scenario,
                provider,
                quotaGroup,
                model,
                configVersion,
                Math.max(0, reservedTokens),
                truncate(traceId, 64));
    }

    public void settle(
            String callUid,
            String status,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            String usageSource,
            Integer latencyMs,
            String errorCode) {

        jdbcTemplate.update(
                """
                UPDATE ai_token_usage
                SET status = ?,
                    input_tokens = ?,
                    output_tokens = ?,
                    total_tokens = ?,
                    usage_source = ?,
                    latency_ms = ?,
                    error_code = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE call_uid = ? AND status = 'RESERVED'
                """,
                status,
                inputTokens,
                outputTokens,
                totalTokens,
                usageSource,
                latencyMs,
                truncate(errorCode, 64),
                callUid);
    }

    public void settleReservedByRef(String refType, String refUid, String status, String errorCode) {
        jdbcTemplate.update(
                """
                UPDATE ai_token_usage
                SET status = ?,
                    usage_source = 'UNKNOWN',
                    error_code = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE ref_type = ? AND ref_uid = ? AND status = 'RESERVED'
                """,
                status,
                truncate(errorCode, 64),
                refType,
                refUid);
    }

    public TodayAggregate queryTodayAggregate(String ownerId) {
        List<TodayAggregate> rows = jdbcTemplate.query(
                """
                SELECT
                    COALESCE(SUM(CASE
                        WHEN status = 'RESERVED' THEN reserved_tokens
                        WHEN total_tokens IS NOT NULL THEN total_tokens
                        WHEN status = 'UNKNOWN' THEN reserved_tokens
                        ELSE 0 END), 0) AS used_tokens,
                    COALESCE(SUM(CASE WHEN usage_source = 'ACTUAL' AND total_tokens IS NOT NULL
                        THEN total_tokens ELSE 0 END), 0) AS actual_tokens,
                    COALESCE(SUM(CASE WHEN usage_source = 'ESTIMATED' AND total_tokens IS NOT NULL
                        THEN total_tokens ELSE 0 END), 0) AS estimated_tokens,
                    COALESCE(SUM(CASE WHEN status = 'UNKNOWN' THEN 1 ELSE 0 END), 0) AS unknown_calls
                FROM ai_token_usage
                WHERE owner_id = ?
                  AND created_at >= CAST(UTC_DATE() AS DATETIME(3))
                """,
                (rs, rowNum) -> new TodayAggregate(
                        rs.getLong("used_tokens"),
                        rs.getLong("actual_tokens"),
                        rs.getLong("estimated_tokens"),
                        rs.getLong("unknown_calls")),
                ownerId);
        return rows.isEmpty() ? new TodayAggregate(0, 0, 0, 0) : rows.get(0);
    }

    public List<ScenarioUsageView> queryTodayScenarios(String ownerId) {
        return jdbcTemplate.query(
                """
                SELECT scenario,
                       COUNT(*) AS call_count,
                       COALESCE(SUM(CASE WHEN usage_source = 'ACTUAL' AND total_tokens IS NOT NULL
                           THEN total_tokens ELSE 0 END), 0) AS actual_tokens,
                       COALESCE(SUM(CASE WHEN usage_source = 'ESTIMATED' AND total_tokens IS NOT NULL
                           THEN total_tokens ELSE 0 END), 0) AS estimated_tokens,
                       COALESCE(SUM(CASE WHEN status = 'UNKNOWN' THEN 1 ELSE 0 END), 0) AS unknown_calls
                FROM ai_token_usage
                WHERE owner_id = ?
                  AND created_at >= CAST(UTC_DATE() AS DATETIME(3))
                GROUP BY scenario
                ORDER BY scenario ASC
                """,
                (rs, rowNum) -> new ScenarioUsageView(
                        rs.getString("scenario"),
                        rs.getLong("call_count"),
                        rs.getLong("actual_tokens"),
                        rs.getLong("estimated_tokens"),
                        rs.getLong("unknown_calls")),
                ownerId);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    public record TodayAggregate(
            long usedTokens,
            long actualTokens,
            long estimatedTokens,
            long unknownCalls) {
    }
}
