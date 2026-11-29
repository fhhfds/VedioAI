package com.vedioai.server.media.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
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
                "vedioai.media.worker-enabled=false"
        })
class MediaIngestIT extends IdentityIntegrationTestBase {

    @Autowired
    private MediaIngestWorker mediaIngestWorker;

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