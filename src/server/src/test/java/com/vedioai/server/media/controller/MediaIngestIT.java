package com.vedioai.server.media.controller;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.worker.MediaCleanupWorker;
import com.vedioai.server.media.worker.MediaIngestWorker;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.delivery-mode=local-catcher",
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.chunk-size-bytes=1048576",
                "vedioai.media.storage-root=target/test-media-store",
                "vedioai.media.storage-type=local",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false"
        })
class MediaIngestIT extends IdentityIntegrationTestBase {

    @Autowired
    private MediaIngestWorker mediaIngestWorker;

    @Autowired
    private MediaCleanupWorker mediaCleanupWorker;

    @TempDir
    Path tempDir;

    @Test
    void workerAssemblesAndProbesUploadedVideo() throws Exception {
        Assumptions.assumeTrue(commandAvailable());
        Path video = generateVideo();

        RegisteredUser user = registerUser("入库处理用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        byte[] bytes = Files.readAllBytes(video);

        String uploadId = createUpload(client, video.getFileName().toString(), bytes.length);
        TestAccountClient.Response part = client.putBytes(
                "/api/uploads/" + uploadId + "/parts/0",
                bytes,
                Map.of("X-Part-SHA256", sha256(bytes)));
        assertEquals(201, part.status(), part.body());

        TestAccountClient.Response completion = client.post(
                "/api/uploads/" + uploadId + "/complete", null);
        assertEquals(202, completion.status(), completion.body());
        String mediaId = TestAccountClient.jsonString(completion.body(), "mediaId");
        String jobId = TestAccountClient.jsonString(completion.body(), "jobId");
        assertNotNull(mediaId);
        assertNotNull(jobId);

        jdbcTemplate.update(
                """
                UPDATE job
                SET available_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE status = 'QUEUED' AND job_uid <> ?
                """,
                jobId);

        for (int attempt = 0; attempt < 3; attempt++) {
            mediaIngestWorker.runOnce();
            String status = jdbcTemplate.queryForObject(
                    "SELECT status FROM media WHERE media_uid = ?",
                    String.class,
                    mediaId);
            if ("READY".equals(status) || "FAILED".equals(status)) {
                break;
            }
        }

        assertEquals("READY", jdbcTemplate.queryForObject(
                "SELECT status FROM media WHERE media_uid = ?", String.class, mediaId));
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                "SELECT status FROM job WHERE job_uid = ?", String.class, jobId));
        assertEquals("COMPLETED", jdbcTemplate.queryForObject(
                "SELECT status FROM upload_session WHERE upload_uid = ?", String.class, uploadId));
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT duration_ms FROM media WHERE media_uid = ?", Long.class, mediaId) > 0);
        assertEquals("h264", jdbcTemplate.queryForObject(
                "SELECT video_codec FROM media WHERE media_uid = ?", String.class, mediaId));

        TestAccountClient.Response detail = client.get("/api/media/" + mediaId);
        assertEquals(200, detail.status(), detail.body());
        assertTrue(detail.body().contains("\"status\":\"READY\""));

        TestAccountClient.Response ticket = client.get("/api/media/" + mediaId + "/playback");
        assertEquals(200, ticket.status(), ticket.body());
        String playbackUrl = TestAccountClient.jsonString(ticket.body(), "url");
        assertNotNull(playbackUrl);

        HttpClient media = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpResponse<byte[]> full = media.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + playbackUrl))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, full.statusCode());
        assertArrayEquals(bytes, full.body());

        HttpResponse<byte[]> ranged = media.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + playbackUrl))
                        .header("Range", "bytes=0-99")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, ranged.statusCode());
        assertEquals(100, ranged.body().length);
        assertTrue(ranged.headers().firstValue("Content-Range").orElse("").startsWith("bytes 0-99/"));

        HttpResponse<byte[]> head = media.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + playbackUrl))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(head.statusCode() == 200 || head.statusCode() == 206);
        assertEquals(0, head.body().length);

        HttpResponse<byte[]> invalid = media.send(
                HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + port + "/api/media/" + mediaId
                                        + "/content?ticket=invalid"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(403, invalid.statusCode());

        RegisteredUser other = registerUser("播放其他用户");
        TestAccountClient otherClient = loggedIn(other.email(), other.password());
        assertEquals(404, otherClient.get("/api/media/" + mediaId + "/playback").status());

        assertEquals(204, client.post("/api/auth/logout", null).status());
        HttpResponse<byte[]> afterLogout = media.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + playbackUrl))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(403, afterLogout.statusCode());

        assertEquals(200, client.login(user.email(), user.password()).status());
        assertEquals(200, client.me().status());
        long mediaVersion = TestAccountClient.jsonLong(detail.body(), "version");
        Long assetId = jdbcTemplate.queryForObject(
                "SELECT file_asset_id FROM media WHERE media_uid = ?", Long.class, mediaId);
        String objectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_asset WHERE id = ?", String.class, assetId);
        Path stored = Path.of("target/test-media-store").resolve(objectKey);
        assertTrue(Files.isRegularFile(stored));

        assertEquals(409, client.delete(
                "/api/media/" + mediaId + "?expectedVersion=" + (mediaVersion - 1)).status());
        assertEquals(204, client.delete(
                "/api/media/" + mediaId + "?expectedVersion=" + mediaVersion).status());
        assertEquals(404, client.get("/api/media/" + mediaId).status());
        assertEquals(404, client.get("/api/media/" + mediaId + "/playback").status());
        assertEquals(204, client.delete(
                "/api/media/" + mediaId + "?expectedVersion=" + mediaVersion).status());

        jdbcTemplate.update(
                """
                UPDATE cleanup_record
                SET next_run_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 1 DAY)
                WHERE file_asset_id <> ?
                """,
                assetId);
        mediaCleanupWorker.runOnce();
        assertEquals("DELETED", jdbcTemplate.queryForObject(
                "SELECT status FROM file_asset WHERE id = ?", String.class, assetId));
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                "SELECT status FROM cleanup_record WHERE file_asset_id = ?", String.class, assetId));
        assertTrue(Files.notExists(stored));
    }

    private String createUpload(TestAccountClient client, String filename, long size) throws Exception {
        TestAccountClient.Response response = client.postWithHeaders(
                "/api/uploads",
                "{\"filename\":\"" + filename + "\",\"sizeBytes\":" + size
                        + ",\"contentType\":\"video/mp4\"}",
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(201, response.status(), response.body());
        String uploadId = TestAccountClient.jsonString(response.body(), "uploadId");
        assertNotNull(uploadId);
        return uploadId;
    }

    private Path generateVideo() throws Exception {
        Path output = tempDir.resolve("probe.mp4");
        Process process = new ProcessBuilder(
                "ffmpeg", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=32x32:d=1",
                "-f", "lavfi", "-i", "anullsrc=channel_layout=mono:sample_rate=8000",
                "-shortest",
                "-c:v", "libx264",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-movflags", "+faststart",
                output.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertTrue(process.waitFor() == 0, "ffmpeg failed to generate fixture");
        return output;
    }

    private boolean commandAvailable() {
        try {
            return new ProcessBuilder("ffmpeg", "-version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .waitFor() == 0;
        } catch (Exception exception) {
            return false;
        }
    }

    private static String sha256(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(value));
    }
}