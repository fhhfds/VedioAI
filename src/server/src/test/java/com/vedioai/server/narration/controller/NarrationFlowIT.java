package com.vedioai.server.narration.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.narration.tts.NarrationTts;
import com.vedioai.server.narration.worker.NarrationRenderWorker;
import com.vedioai.server.narration.worker.NarrationScriptWorker;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
                "vedioai.analysis.asr-enabled=false",
                "vedioai.narration.worker-enabled=false",
                "vedioai.artifact.cleanup-enabled=false"
        })
@Import(NarrationFlowIT.FakeTtsConfig.class)
class NarrationFlowIT extends IdentityIntegrationTestBase {

    @Autowired
    private NarrationScriptWorker scriptWorker;

    @Autowired
    private NarrationRenderWorker renderWorker;

    @Value("${vedioai.media.storage-root}")
    private String storageRoot;

    @Test
    void narrationScriptAndRenderFlow() throws Exception {
        RegisteredUser owner = registerUser("解说用户");
        RegisteredUser other = registerUser("解说其他用户");
        String objectKey = "tests/narration-" + UUID.randomUUID() + ".mp4";
        createVideo(objectKey);
        String mediaId = createReadyMedia(owner.userId(), objectKey);
        createAnalysis(owner.userId(), mediaId);

        TestAccountClient client = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        TestAccountClient.Response created = client.post(
                "/api/narrations",
                "{\"mediaId\":\"" + mediaId + "\"}");
        assertEquals(200, created.status(), created.body());
        String projectId = TestAccountClient.jsonString(created.body(), "projectId");
        assertNotNull(projectId);

        TestAccountClient.Response saved = client.put(
                "/api/narrations/" + projectId,
                """
                {"expectedRevision":0,"voice":"doc","speed":1.05,"duckingDb":-14,
                 "segments":[
                   {"segmentId":"seg-1","startMs":0,"endMs":2000,"text":"第一段解说"}
                 ]}
                """);
        assertEquals(200, saved.status(), saved.body());
        assertTrue(saved.body().contains("\"revision\":1"));

        TestAccountClient.BinaryResponse preview = client.postBytes(
                "/api/narrations/" + projectId + "/segments/seg-1/preview",
                "{\"text\":\"第一段解说\",\"voice\":\"doc\",\"speed\":1.05}");
        assertEquals(200, preview.status());
        assertTrue(preview.body().length > 0);

        TestAccountClient.Response stale = client.put(
                "/api/narrations/" + projectId,
                """
                {"expectedRevision":0,"voice":"doc","speed":1.05,"duckingDb":-14,
                 "segments":[]}
                """);
        assertEquals(409, stale.status(), stale.body());

        TestAccountClient.Response generated = client.post(
                "/api/narrations/" + projectId + "/generate", "{}");
        assertEquals(202, generated.status(), generated.body());

        jdbcTemplate.update(
                """
                UPDATE narration_project
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND project_uid <> ?
                """,
                projectId);
        assertTrue(scriptWorker.runOnce());

        TestAccountClient.Response scripted = client.get("/api/narrations/" + projectId);
        assertEquals(200, scripted.status(), scripted.body());
        assertTrue(scripted.body().contains("\"status\":\"READY\""));
        assertTrue(scripted.body().contains("\"scriptSource\":\"TRANSCRIPT\""));
        assertTrue(scripted.body().contains("第一句"));
        TestAccountClient.Response createdRevision = client.post(
                "/api/narrations/" + projectId + "/revisions", "{}");
        assertEquals(200, createdRevision.status(), createdRevision.body());
        String revisionId = TestAccountClient.jsonString(createdRevision.body(), "revisionId");
        assertNotNull(revisionId);
        assertTrue(createdRevision.body().contains("\"approvalStatus\":\"PENDING\""));

        assertEquals(409, client.post(
                "/api/narrations/" + projectId + "/renders",
                "{\"revisionId\":\"" + revisionId + "\"}").status());

        TestAccountClient.Response approved = client.post(
                "/api/narrations/revisions/" + revisionId + "/approve", "{}");
        assertEquals(200, approved.status(), approved.body());
        assertTrue(approved.body().contains("\"approvalStatus\":\"APPROVED\""));

        TestAccountClient.Response revisions = client.get(
                "/api/narrations/" + projectId + "/revisions");
        assertEquals(200, revisions.status(), revisions.body());
        assertTrue(revisions.body().contains(revisionId));

        TestAccountClient.Response submitted = client.post(
                "/api/narrations/" + projectId + "/renders",
                "{\"revisionId\":\"" + revisionId + "\"}");
        assertEquals(202, submitted.status(), submitted.body());
        String renderId = TestAccountClient.jsonString(submitted.body(), "renderId");
        assertNotNull(renderId);

        jdbcTemplate.update(
                """
                UPDATE narration_render
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND render_uid <> ?
                """,
                renderId);
        assertTrue(renderWorker.runOnce());

        TestAccountClient.Response done = client.get("/api/narrations/renders/" + renderId);
        assertEquals(200, done.status(), done.body());
        assertTrue(done.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(done.body().contains("\"downloadable\":true"));

        TestAccountClient.BinaryResponse download = client.getBytes(
                "/api/narrations/renders/" + renderId + "/download");
        assertEquals(200, download.status());
        assertTrue(download.body().length > 1000);

        TestAccountClient.Response artifacts = client.get(
                "/api/artifacts?kind=NARRATION_MP4&mediaId=" + mediaId);
        assertEquals(200, artifacts.status(), artifacts.body());
        assertTrue(artifacts.body().contains("\"kind\":\"NARRATION_MP4\""));
        assertTrue(artifacts.body().contains("\"sourceType\":\"NARRATION_RENDER\""));
        String artifactId = TestAccountClient.jsonString(artifacts.body(), "artifactId");
        assertNotNull(artifactId);
        String artifactPath = "/api/artifacts/" + artifactId;
        var artifactDownload = client.getBytes(artifactPath + "/download");
        assertEquals(200, artifactDownload.status());
        assertEquals(download.body().length, artifactDownload.body().length);
        assertEquals(204, client.delete(artifactPath + "?expectedVersion=0").status());

        assertEquals(404, otherClient.get("/api/narrations/" + projectId).status());
        assertEquals(404, otherClient.get(
                "/api/narrations/revisions/" + revisionId).status());
        assertEquals(404, otherClient.postBytes(
                "/api/narrations/" + projectId + "/segments/seg-1/preview",
                "{\"text\":\"偷听\",\"voice\":\"doc\",\"speed\":1.0}").status());
        assertEquals(404, otherClient.get(
                "/api/narrations/renders/" + renderId).status());

        Files.deleteIfExists(Path.of(storageRoot).resolve(objectKey));
    }

    private void createVideo(String objectKey) throws Exception {
        Path target = Path.of(storageRoot).resolve(objectKey).toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Process process = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=320x240:d=4",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
                "-shortest", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac",
                target.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertTrue(process.waitFor(120, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
    }

    private String createReadyMedia(String ownerId, String objectKey) throws Exception {
        jdbcTemplate.update(
                "INSERT INTO owner_media_guard (owner_id) VALUES (?) "
                        + "ON DUPLICATE KEY UPDATE owner_id = owner_id",
                ownerId);

        String uploadUid = "upl_narration_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES (?, ?, 'narration.mp4', 'video/mp4', 100, 100, 1,
                            'media-policy-v1', JSON_OBJECT('fixture', true), 'COMPLETED',
                            DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, uploadUid);
            statement.setString(2, ownerId);
            return statement;
        }, uploadKey);
        long uploadId = uploadKey.getKey().longValue();

        long size = Files.size(Path.of(storageRoot).resolve(objectKey));
        KeyHolder assetKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO file_asset
                        (owner_id, upload_session_id, asset_kind, storage_profile,
                         object_key, expected_size_bytes, actual_size_bytes, sha256,
                         status, write_token, version, stored_at)
                    VALUES (?, ?, 'ORIGINAL', 'local', ?, ?, ?,
                            UNHEX(REPEAT('00', 32)), 'REFERENCED', 'fixture', 1,
                            UTC_TIMESTAMP(3))
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, ownerId);
            statement.setLong(2, uploadId);
            statement.setString(3, objectKey);
            statement.setLong(4, size);
            statement.setLong(5, size);
            return statement;
        }, assetKey);
        long assetId = assetKey.getKey().longValue();

        String mediaId = "med_narration_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO media
                    (media_uid, owner_id, source_upload_session_id, file_asset_id,
                     display_name, original_name, size_bytes, duration_ms,
                     container_format, video_codec, audio_codec, width, height,
                     status, version)
                VALUES (?, ?, ?, ?, 'narration.mp4', 'narration.mp4', ?, 4000,
                        'mp4', 'h264', 'aac', 320, 240, 'READY', 2)
                """,
                mediaId,
                ownerId,
                uploadId,
                assetId,
                size);
        return mediaId;
    }

    private void createAnalysis(String ownerId, String mediaId) {
        jdbcTemplate.update(
                """
                INSERT INTO analysis_run
                    (run_uid, owner_id, media_id, goal, model, status, stage,
                     transcript, report_json, finished_at)
                VALUES (?, ?, (SELECT id FROM media WHERE media_uid = ?),
                        '解说测试', 'deepseek-ai/DeepSeek-V3.2', 'SUCCEEDED', 'DONE',
                        '第一句话。第二句话。第三句话。第四句话。',
                        JSON_OBJECT('summary', '测试摘要'), UTC_TIMESTAMP(3))
                """,
                "ana_narration_" + UUID.randomUUID().toString().replace("-", ""),
                ownerId,
                mediaId);
    }

    @TestConfiguration
    static class FakeTtsConfig {

        @Bean
        @Primary
        NarrationTts fakeNarrationTts() {
            return (text, voiceId, speed, output) -> {
                try {
                    Process process = new ProcessBuilder(
                            "ffmpeg", "-y",
                            "-f", "lavfi", "-i", "anullsrc=r=44100:cl=stereo",
                            "-t", "0.5", "-q:a", "4",
                            output.toString())
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
                    if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                        throw new IllegalStateException("fake tts failed");
                    }
                } catch (Exception exception) {
                    throw new IllegalStateException("fake tts failed", exception);
                }
            };
        }
    }
}
