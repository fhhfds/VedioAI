package com.vedioai.server.analysis.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;

import com.vedioai.server.analysis.worker.AnalysisWorker;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.delivery-mode=local-catcher",
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.storage-type=local",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.analysis.api-key=",
                "vedioai.analysis.asr-enabled=false"
        })
class AnalysisFlowIT extends IdentityIntegrationTestBase {

    @Autowired
    private AnalysisWorker analysisWorker;

    @Test
    void analysisRunAndQuestionFlow() throws Exception {
        RegisteredUser owner = registerUser("分析用户");
        RegisteredUser other = registerUser("分析其他用户");
        String mediaId = createReadyMedia(owner.userId());

        TestAccountClient client = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        TestAccountClient.Response models = client.get("/api/analysis/models");
        assertEquals(200, models.status(), models.body());
        assertTrue(models.body().contains("deepseek-ai/DeepSeek-V3.2"));
        assertFalse(models.body().contains("Embedding"));
        assertFalse(models.body().contains("Reranker"));

        TestAccountClient.Response badModel = client.post(
                "/api/analysis",
                "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"总结视频核心内容\","
                        + "\"model\":\"unknown/model\"}");
        assertEquals(400, badModel.status(), badModel.body());
        assertTrue(badModel.body().contains("INVALID_MODEL"));

        TestAccountClient.Response created = client.post(
                "/api/analysis",
                "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"总结视频核心内容\","
                        + "\"model\":\"Qwen/Qwen3-32B\"}");
        assertEquals(202, created.status(), created.body());
        String analysisId = TestAccountClient.jsonString(created.body(), "analysisId");
        assertNotNull(analysisId);
        assertTrue(analysisId.startsWith("ana_"));
        assertTrue(created.body().contains("\"status\":\"QUEUED\""));
        assertTrue(created.body().contains("\"model\":\"Qwen/Qwen3-32B\""));

        jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND run_uid <> ?
                """,
                analysisId);
        analysisWorker.runOnce();

        TestAccountClient.Response done = client.get("/api/analysis/" + analysisId);
        assertEquals(200, done.status(), done.body());
        assertTrue(done.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(done.body().contains("未配置 AI 模型"));
        assertTrue(done.body().contains("缺少语音转写"));

        TestAccountClient.Response answered = client.post(
                "/api/analysis/" + analysisId + "/questions",
                "{\"question\":\"这个视频讲了什么？\"}");
        assertEquals(200, answered.status(), answered.body());
        assertTrue(answered.body().contains("无法回答视频内容问题"));

        TestAccountClient.Response history = client.get("/api/analysis/" + analysisId);
        assertEquals(200, history.status(), history.body());
        assertTrue(history.body().contains("\"role\":\"USER\""));
        assertTrue(history.body().contains("\"role\":\"ASSISTANT\""));

        assertEquals(404, otherClient.get("/api/analysis/" + analysisId).status());
        assertEquals(404, otherClient.post(
                "/api/analysis",
                "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"读别人的视频\"}").status());
    }

    @Test
    void analysisHistoryIsListedPerMediaAndOwner() throws Exception {
        RegisteredUser owner = registerUser("历史用户");
        RegisteredUser other = registerUser("历史其他用户");
        String mediaA = createReadyMedia(owner.userId());
        String mediaB = createReadyMedia(owner.userId());

        TestAccountClient client = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        String older = createRun(client, mediaA, "第一次分析");
        String newer = createRun(client, mediaA, "第二次分析");
        createRun(client, mediaB, "其他素材分析");

        jdbcTemplate.update(
                """
                UPDATE analysis_run
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND run_uid <> ?
                """,
                older);
        analysisWorker.runOnce();

        TestAccountClient.Response answered = client.post(
                "/api/analysis/" + older + "/questions",
                "{\"question\":\"补充一个问题\"}");
        assertEquals(200, answered.status(), answered.body());

        TestAccountClient.Response listA = client.get(
                "/api/analysis?mediaId=" + mediaA);
        assertEquals(200, listA.status(), listA.body());
        assertTrue(listA.body().contains(older));
        assertTrue(listA.body().contains(newer));
        assertTrue(listA.body().indexOf(newer) < listA.body().indexOf(older));
        assertTrue(listA.body().contains("\"messageCount\":2"));
        assertFalse(listA.body().contains(mediaB));

        assertEquals(404, otherClient.get("/api/analysis?mediaId=" + mediaA).status());
        assertEquals(400, client.get("/api/analysis?mediaId=" + mediaA + "&limit=0").status());
        assertEquals(400, client.get("/api/analysis?mediaId=" + mediaA + "&limit=51").status());
    }

    private String createRun(
            TestAccountClient client,
            String mediaId,
            String goal) throws Exception {

        TestAccountClient.Response created = client.post(
                "/api/analysis",
                "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"" + goal + "\"}");
        assertEquals(202, created.status(), created.body());
        return TestAccountClient.jsonString(created.body(), "analysisId");
    }

    private String createReadyMedia(String ownerId) {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) "
                        + "ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);

        String uploadUid = "upl_analysis_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES (?, ?, 'analysis.mp4', 'video/mp4', 100, 100, 1,
                            'media-policy-v1', JSON_OBJECT('fixture', true), 'COMPLETED',
                            DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            return statement;
        }, uploadKey);
        long uploadId = uploadKey.getKey().longValue();

        KeyHolder assetKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO file_asset
                        (owner_id, upload_session_id, asset_kind, storage_profile,
                         object_key, expected_size_bytes, actual_size_bytes, sha256,
                         status, write_token, version, stored_at)
                    VALUES (?, ?, 'ORIGINAL', 'local', ?, 100, 100,
                            UNHEX(REPEAT('00', 32)), 'REFERENCED', 'fixture', 1,
                            UTC_TIMESTAMP(3))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, ownerId);
            statement.setLong(2, uploadId);
            statement.setString(3, "uploads/" + uploadUid + "/original-fixture");
            return statement;
        }, assetKey);
        long assetId = assetKey.getKey().longValue();

        String mediaId = "med_analysis_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO media
                    (media_uid, owner_id, source_upload_session_id, file_asset_id,
                     display_name, original_name, size_bytes, duration_ms,
                     container_format, video_codec, audio_codec, width, height,
                     status, version)
                VALUES (?, ?, ?, ?, 'analysis.mp4', 'analysis.mp4', 100, 1000,
                        'mp4', 'h264', 'aac', 640, 360, 'READY', 2)
                """,
                mediaId,
                ownerId,
                uploadId,
                assetId);
        return mediaId;
    }
}