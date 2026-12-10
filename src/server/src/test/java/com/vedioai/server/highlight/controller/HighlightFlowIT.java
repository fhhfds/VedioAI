package com.vedioai.server.highlight.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.vedioai.server.artifact.worker.ArtifactCleanupWorker;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.highlight.worker.HighlightExportWorker;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
                "vedioai.analysis.asr-enabled=false",
                "vedioai.highlight.worker-enabled=false",
                "vedioai.artifact.cleanup-enabled=false"
        })
class HighlightFlowIT extends IdentityIntegrationTestBase {

    @Autowired
    private HighlightExportWorker highlightExportWorker;

    @Autowired
    private ArtifactCleanupWorker artifactCleanupWorker;

    @Value("${vedioai.media.storage-root}")
    private String storageRoot;

    @Test
    void highlightSaveAndExportFlow() throws Exception {
        RegisteredUser owner = registerUser("高光用户");
        RegisteredUser other = registerUser("高光其他用户");
        String objectKey = "tests/highlight-" + UUID.randomUUID() + ".mp4";
        createVideo(objectKey);
        String mediaId = createReadyMedia(owner.userId(), objectKey);

        TestAccountClient client = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        TestAccountClient.Response empty = client.get("/api/highlights?mediaId=" + mediaId);
        assertEquals(200, empty.status(), empty.body());
        assertTrue(empty.body().contains("\"revision\":0"));

        String items = """
                {"expectedRevision":0,"items":[
                  {"itemId":"hl-1","startMs":0,"endMs":1000,"title":"开场","status":"ACCEPTED"},
                  {"itemId":"hl-2","startMs":1000,"endMs":2000,"title":"结尾","status":"ACCEPTED"},
                  {"itemId":"hl-3","startMs":0,"endMs":500,"title":"待定","status":"PENDING"}
                ]}
                """;
        TestAccountClient.Response saved = client.put(
                "/api/highlights?mediaId=" + mediaId, items);
        assertEquals(200, saved.status(), saved.body());
        assertTrue(saved.body().contains("\"revision\":1"));

        TestAccountClient.Response stale = client.put(
                "/api/highlights?mediaId=" + mediaId, items);
        assertEquals(409, stale.status(), stale.body());

        TestAccountClient.Response loaded = client.get("/api/highlights?mediaId=" + mediaId);
        assertTrue(loaded.body().contains("开场"));
        assertTrue(loaded.body().contains("PENDING"));

        TestAccountClient.Response invalid = client.put(
                "/api/highlights?mediaId=" + mediaId,
                """
                {"expectedRevision":1,"items":[
                  {"itemId":"hl-bad","startMs":3000,"endMs":2000,"title":"坏时间","status":"ACCEPTED"}
                ]}
                """);
        assertEquals(400, invalid.status(), invalid.body());

        TestAccountClient.Response submitted = client.post(
                "/api/highlights/exports",
                "{\"mediaId\":\"" + mediaId + "\",\"expectedRevision\":1}");
        assertEquals(202, submitted.status(), submitted.body());
        String exportId = TestAccountClient.jsonString(submitted.body(), "exportId");
        assertNotNull(exportId);

        jdbcTemplate.update(
                """
                UPDATE highlight_export
                SET lease_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND export_uid <> ?
                """,
                exportId);
        assertTrue(highlightExportWorker.runOnce());

        TestAccountClient.Response done = client.get(
                "/api/highlights/exports/" + exportId);
        assertEquals(200, done.status(), done.body());
        assertTrue(done.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(done.body().contains("\"itemCount\":2"));
        assertTrue(done.body().contains("\"downloadable\":true"));

        TestAccountClient.BinaryResponse download = client.getBytes(
                "/api/highlights/exports/" + exportId + "/download");
        assertEquals(200, download.status());
        Set<String> entries = zipEntries(download.body());
        assertTrue(entries.contains("highlights.csv"));
        assertTrue(entries.contains("highlights.json"));
        assertTrue(entries.contains("clips/001.mp4"));
        assertTrue(entries.contains("clips/002.mp4"));

        TestAccountClient.Response artifacts = client.get(
                "/api/artifacts?kind=HIGHLIGHT_ZIP&mediaId=" + mediaId);
        assertEquals(200, artifacts.status(), artifacts.body());
        assertTrue(artifacts.body().contains("\"kind\":\"HIGHLIGHT_ZIP\""));
        assertTrue(artifacts.body().contains("\"mediaId\":\"" + mediaId + "\""));
        String artifactId = TestAccountClient.jsonString(artifacts.body(), "artifactId");
        long artifactVersion = TestAccountClient.jsonLong(artifacts.body(), "version");
        assertNotNull(artifactId);
        Long artifactRowId = jdbcTemplate.queryForObject(
                "SELECT id FROM artifact WHERE artifact_uid = ?",
                Long.class,
                artifactId);
        String artifactObjectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM artifact WHERE artifact_uid = ?",
                String.class,
                artifactId);

        TestAccountClient.BinaryResponse artifactDownload = client.getBytes(
                "/api/artifacts/" + artifactId + "/download");
        assertEquals(200, artifactDownload.status());
        assertTrue(zipEntries(artifactDownload.body()).contains("highlights.csv"));

        TestAccountClient.Response otherArtifacts = otherClient.get("/api/artifacts");
        assertEquals(200, otherArtifacts.status(), otherArtifacts.body());
        assertTrue(otherArtifacts.body().contains("\"total\":0"));

        jdbcTemplate.update(
                """
                UPDATE artifact
                SET retain_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY),
                    cleanup_state = 'NONE', cleanup_next_run_at = NULL
                WHERE id <> ?
                """,
                artifactRowId);
        jdbcTemplate.update(
                "UPDATE artifact SET retain_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE) "
                        + "WHERE id = ?",
                artifactRowId);
        jdbcTemplate.update(
                "INSERT INTO artifact_ref (artifact_id, ref_type, ref_id) "
                        + "VALUES (?, 'PUBLISH', 'test-ref')",
                artifactRowId);
        assertFalse(artifactCleanupWorker.runOnce());
        assertEquals("READY", jdbcTemplate.queryForObject(
                "SELECT status FROM artifact WHERE id = ?", String.class, artifactRowId));
        jdbcTemplate.update(
                "DELETE FROM artifact_ref WHERE artifact_id = ?", artifactRowId);

        assertEquals(409, client.delete(
                "/api/artifacts/" + artifactId + "?expectedVersion=999").status());
        assertEquals(204, client.delete(
                "/api/artifacts/" + artifactId + "?expectedVersion=" + artifactVersion).status());
        assertEquals(409, client.getBytes(
                "/api/artifacts/" + artifactId + "/download").status());

        assertTrue(artifactCleanupWorker.runOnce());
        assertEquals("DELETED", jdbcTemplate.queryForObject(
                "SELECT status FROM artifact WHERE id = ?", String.class, artifactRowId));
        assertEquals("DONE", jdbcTemplate.queryForObject(
                "SELECT cleanup_state FROM artifact WHERE id = ?",
                String.class,
                artifactRowId));
        assertFalse(Files.exists(Path.of(storageRoot).resolve(artifactObjectKey)));

        assertEquals(404, otherClient.get("/api/highlights?mediaId=" + mediaId).status());
        assertEquals(404, otherClient.get("/api/highlights/exports/" + exportId).status());

        Files.deleteIfExists(Path.of(storageRoot).resolve(objectKey));
    }

    private void createVideo(String objectKey) throws Exception {
        Path target = Path.of(storageRoot).resolve(objectKey).toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Process process = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=320x240:d=2",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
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

        String uploadUid = "upl_highlight_" + UUID.randomUUID().toString().replace("-", "");
        KeyHolder uploadKey = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO upload_session
                        (upload_uid, owner_id, original_name, declared_content_type,
                         expected_size_bytes, chunk_size_bytes, total_parts,
                         policy_version, policy_snapshot, status, expires_at)
                    VALUES (?, ?, 'highlight.mp4', 'video/mp4', 100, 100, 1,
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

        String mediaId = "med_highlight_" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                """
                INSERT INTO media
                    (media_uid, owner_id, source_upload_session_id, file_asset_id,
                     display_name, original_name, size_bytes, duration_ms,
                     container_format, video_codec, audio_codec, width, height,
                     status, version)
                VALUES (?, ?, ?, ?, 'highlight.mp4', 'highlight.mp4', ?, 2000,
                        'mp4', 'h264', 'aac', 320, 240, 'READY', 2)
                """,
                mediaId,
                ownerId,
                uploadId,
                assetId,
                size);
        return mediaId;
    }

    private static Set<String> zipEntries(byte[] bytes) throws Exception {
        Set<String> entries = new HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.add(entry.getName());
            }
        }
        return entries;
    }
}