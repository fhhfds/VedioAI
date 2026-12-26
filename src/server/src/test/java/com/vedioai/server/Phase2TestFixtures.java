package com.vedioai.server;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

public final class Phase2TestFixtures {

    private Phase2TestFixtures() {
    }

    public static String createReadyMedia(JdbcTemplate jdbcTemplate, String ownerId, String displayName) {
        jdbcTemplate.update(
                """
                INSERT INTO owner_media_guard (owner_id) VALUES (?)
                ON DUPLICATE KEY UPDATE owner_id = owner_id
                """,
                ownerId);

        String uploadUid = "upl_p2_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES
                        (?, ?, ?, 'video/mp4', 100, 100, 1,
                         'media-policy-v1', JSON_OBJECT('fixture', true), 'COMPLETED',
                         DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            statement.setString(3, displayName);
            return statement;
        }, uploadKey);
        Number uploadId = uploadKey.getKey();
        if (uploadId == null) {
            throw new IllegalStateException("upload fixture id missing");
        }

        String mediaUid = "med_p2_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder mediaKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO media
                        (media_uid, owner_id, source_upload_session_id, display_name,
                         original_name, size_bytes, duration_ms, container_format,
                         video_codec, width, height, status, version)
                    VALUES (?, ?, ?, ?, ?, 100, 3000, 'mp4', 'h264', 640, 360, 'READY', 1)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, mediaUid);
            statement.setString(2, ownerId);
            statement.setLong(3, uploadId.longValue());
            statement.setString(4, displayName);
            statement.setString(5, displayName);
            return statement;
        }, mediaKey);
        if (mediaKey.getKey() == null) {
            throw new IllegalStateException("media fixture id missing");
        }
        return mediaUid;
    }

    public static long createAnalysisRun(
            JdbcTemplate jdbcTemplate,
            String ownerId,
            long mediaId,
            String runUid,
            String status) {

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO analysis_run
                        (run_uid, owner_id, media_id, goal, model, status, stage,
                         report_json, transcript, finished_at)
                    VALUES (?, ?, ?, 'p2-fixture', 'deepseek-ai/DeepSeek-V3.2', ?, ?,
                            JSON_OBJECT('summary','fixture summary','keyPoints',JSON_ARRAY(),
                                'evidence',JSON_ARRAY(),'gaps',JSON_ARRAY()),
                            'fixture transcript',
                            CASE WHEN ? = 'SUCCEEDED' THEN UTC_TIMESTAMP(3) ELSE NULL END)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, runUid);
            statement.setString(2, ownerId);
            statement.setLong(3, mediaId);
            statement.setString(4, status);
            statement.setString(5, "SUCCEEDED".equals(status) ? "DONE" : "QUEUED");
            statement.setString(6, status);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("analysis fixture id missing");
        }
        return key.longValue();
    }
}