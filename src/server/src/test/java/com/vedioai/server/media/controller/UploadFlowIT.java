package com.vedioai.server.media.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.delivery-mode=local-catcher",
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.chunk-size-bytes=4",
                "vedioai.media.storage-root=target/test-media-store",
                "vedioai.media.storage-type=local",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false"
        })
class UploadFlowIT extends IdentityIntegrationTestBase {

    @Test
    void createIsIdempotentAndEnforcesLimits() throws Exception {
        RegisteredUser user = registerUser("上传会话用户");
        TestAccountClient client = loggedIn(user.email(), user.password());

        TestAccountClient anonymous = new TestAccountClient(port);
        anonymous.refreshCsrf();
        assertEquals(401, anonymous.postWithHeaders(
                "/api/uploads",
                createBody("video.mp4", 10),
                Map.of("Idempotency-Key", key())).status());

        TestAccountClient.Response missingKey = client.post(
                "/api/uploads", createBody("video.mp4", 10));
        assertEquals(400, missingKey.status(), missingKey.body());
        assertTrue(missingKey.body().contains("INVALID_ARGUMENT"));

        String firstKey = key();
        TestAccountClient.Response created = client.postWithHeaders(
                "/api/uploads",
                createBody("video.mp4", 10),
                Map.of("Idempotency-Key", firstKey));
        assertEquals(201, created.status(), created.body());
        String uploadId = TestAccountClient.jsonString(created.body(), "uploadId");
        assertNotNull(uploadId);
        assertTrue(created.body().contains("\"totalParts\":3"));
        assertTrue(created.body().contains("\"chunkSizeBytes\":4"));
        assertTrue(created.body().contains("\"receivedParts\":[]"));

        TestAccountClient.Response replay = client.postWithHeaders(
                "/api/uploads",
                createBody("video.mp4", 10),
                Map.of("Idempotency-Key", firstKey));
        assertEquals(200, replay.status(), replay.body());
        assertEquals(uploadId, TestAccountClient.jsonString(replay.body(), "uploadId"));

        TestAccountClient.Response conflict = client.postWithHeaders(
                "/api/uploads",
                createBody("video.mp4", 11),
                Map.of("Idempotency-Key", firstKey));
        assertEquals(409, conflict.status(), conflict.body());
        assertTrue(conflict.body().contains("IDEMPOTENCY_CONFLICT"));

        TestAccountClient.Response badExtension = client.postWithHeaders(
                "/api/uploads",
                createBody("video.avi", 10),
                Map.of("Idempotency-Key", key()));
        assertEquals(400, badExtension.status(), badExtension.body());

        assertEquals(201, client.postWithHeaders(
                "/api/uploads", createBody("second.mp4", 10), Map.of("Idempotency-Key", key())).status());
        TestAccountClient.Response limit = client.postWithHeaders(
                "/api/uploads", createBody("third.mp4", 10), Map.of("Idempotency-Key", key()));
        assertEquals(409, limit.status(), limit.body());
        assertTrue(limit.body().contains("UPLOAD_LIMIT"));
    }

    @Test
    void partsAreIdempotentResumableAndOwnerIsolated() throws Exception {
        RegisteredUser owner = registerUser("分片上传用户");
        RegisteredUser other = registerUser("分片其他用户");
        TestAccountClient ownerClient = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        String uploadId = createUpload(ownerClient, "parts.mp4", 10);
        byte[] part0 = "abcd".getBytes(StandardCharsets.UTF_8);
        String part0Sha = sha256(part0);

        TestAccountClient.Response first = putPart(ownerClient, uploadId, 0, part0, part0Sha);
        assertEquals(201, first.status(), first.body());
        assertTrue(first.body().contains("\"partNo\":0"));
        assertEquals(200, putPart(ownerClient, uploadId, 0, part0, part0Sha).status());

        TestAccountClient.Response different = putPart(
                ownerClient, uploadId, 0, "wxyz".getBytes(StandardCharsets.UTF_8), sha256(
                        "wxyz".getBytes(StandardCharsets.UTF_8)));
        assertEquals(409, different.status(), different.body());
        assertTrue(different.body().contains("UPLOAD_PART_CONFLICT"));

        assertEquals(409, putPart(
                ownerClient, uploadId, 0, part0, "0".repeat(64)).status());

        byte[] part1 = "efgh".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "ij".getBytes(StandardCharsets.UTF_8);
        assertEquals(400, putPart(
                ownerClient, uploadId, 1, part1, "0".repeat(64)).status());
        assertEquals(400, putPart(
                ownerClient, uploadId, 1, "abc".getBytes(StandardCharsets.UTF_8),
                sha256("abc".getBytes(StandardCharsets.UTF_8))).status());
        assertEquals(201, putPart(ownerClient, uploadId, 1, part1, sha256(part1)).status());
        assertEquals(201, putPart(ownerClient, uploadId, 2, part2, sha256(part2)).status());

        TestAccountClient.Response state = ownerClient.get("/api/uploads/" + uploadId);
        assertEquals(200, state.status(), state.body());
        assertTrue(state.body().contains("\"status\":\"UPLOADING\""));
        assertTrue(state.body().contains("\"partNo\":0"));
        assertTrue(state.body().contains("\"partNo\":1"));
        assertTrue(state.body().contains("\"partNo\":2"));

        assertEquals(404, otherClient.get("/api/uploads/" + uploadId).status());
        assertEquals(404, putPart(otherClient, uploadId, 2, part2, sha256(part2)).status());

        Long assetId = jdbcTemplate.queryForObject(
                "SELECT id FROM file_asset WHERE owner_id = ? ORDER BY id DESC LIMIT 1",
                Long.class,
                owner.userId());
        assertNotNull(assetId);
        String objectKey = jdbcTemplate.queryForObject(
                "SELECT object_key FROM file_asset WHERE id = ?",
                String.class,
                assetId);
        assertTrue(Files.isRegularFile(Path.of("target/test-media-store").resolve(objectKey)));

        assertEquals(204, ownerClient.delete("/api/uploads/" + uploadId).status());
        TestAccountClient.Response cancelled = ownerClient.get("/api/uploads/" + uploadId);
        assertEquals(200, cancelled.status(), cancelled.body());
        assertTrue(cancelled.body().contains("\"status\":\"CANCELLED\""));
        assertEquals(204, ownerClient.delete("/api/uploads/" + uploadId).status());

        TestAccountClient.Response afterCancel = putPart(
                ownerClient, uploadId, 2, part2, sha256(part2));
        assertEquals(409, afterCancel.status(), afterCancel.body());
        assertTrue(afterCancel.body().contains("UPLOAD_STATE_CONFLICT"));
    }

    @Test
    void completeCreatesOneMediaAndJobAndRejectsIncompleteUpload() throws Exception {
        RegisteredUser owner = registerUser("完成上传用户");
        RegisteredUser other = registerUser("完成任务其他用户");
        TestAccountClient ownerClient = loggedIn(owner.email(), owner.password());
        TestAccountClient otherClient = loggedIn(other.email(), other.password());

        String incompleteId = createUpload(ownerClient, "incomplete.mp4", 10);
        TestAccountClient.Response incomplete = ownerClient.post(
                "/api/uploads/" + incompleteId + "/complete", null);
        assertEquals(409, incomplete.status(), incomplete.body());
        assertTrue(incomplete.body().contains("UPLOAD_INCOMPLETE"));

        String uploadId = createUpload(ownerClient, "complete.mp4", 10);
        byte[] part0 = "abcd".getBytes(StandardCharsets.UTF_8);
        byte[] part1 = "efgh".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "ij".getBytes(StandardCharsets.UTF_8);
        putPart(ownerClient, uploadId, 0, part0, sha256(part0));
        putPart(ownerClient, uploadId, 1, part1, sha256(part1));
        putPart(ownerClient, uploadId, 2, part2, sha256(part2));

        TestAccountClient.Response completed = ownerClient.post(
                "/api/uploads/" + uploadId + "/complete", null);
        assertEquals(202, completed.status(), completed.body());
        String mediaId = TestAccountClient.jsonString(completed.body(), "mediaId");
        String jobId = TestAccountClient.jsonString(completed.body(), "jobId");
        assertNotNull(mediaId);
        assertNotNull(jobId);
        assertTrue(mediaId.startsWith("med_"));
        assertTrue(jobId.startsWith("job_"));

        TestAccountClient.Response replay = ownerClient.post(
                "/api/uploads/" + uploadId + "/complete", null);
        assertEquals(200, replay.status(), replay.body());
        assertEquals(mediaId, TestAccountClient.jsonString(replay.body(), "mediaId"));
        assertEquals(jobId, TestAccountClient.jsonString(replay.body(), "jobId"));

        assertEquals("PROBE_PENDING", jdbcTemplate.queryForObject(
                "SELECT status FROM media WHERE media_uid = ?",
                String.class,
                mediaId));
        assertEquals("QUEUED", jdbcTemplate.queryForObject(
                "SELECT status FROM job WHERE job_uid = ?",
                String.class,
                jobId));
        assertEquals("COMPLETING", jdbcTemplate.queryForObject(
                "SELECT status FROM upload_session WHERE upload_uid = ?",
                String.class,
                uploadId));

        TestAccountClient.Response job = ownerClient.get("/api/jobs/" + jobId);
        assertEquals(200, job.status(), job.body());
        assertTrue(job.body().contains("\"mediaId\":\"" + mediaId + "\""));
        assertEquals(404, otherClient.get("/api/jobs/" + jobId).status());
    }

    @Test
    void expiredUploadReturnsGone() throws Exception {
        RegisteredUser user = registerUser("过期上传用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String uploadId = createUpload(client, "expired.mp4", 10);

        jdbcTemplate.update(
                """
                UPDATE upload_session
                SET expires_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE)
                WHERE upload_uid = ?
                """,
                uploadId);

        assertEquals(410, client.get("/api/uploads/" + uploadId).status());
        byte[] body = "abcd".getBytes(StandardCharsets.UTF_8);
        assertEquals(410, putPart(client, uploadId, 0, body, sha256(body)).status());
        assertEquals(410, client.delete("/api/uploads/" + uploadId).status());
    }

    private String createUpload(TestAccountClient client, String filename, long size) throws Exception {
        TestAccountClient.Response response = client.postWithHeaders(
                "/api/uploads",
                createBody(filename, size),
                Map.of("Idempotency-Key", key()));
        assertEquals(201, response.status(), response.body());
        String uploadId = TestAccountClient.jsonString(response.body(), "uploadId");
        assertNotNull(uploadId);
        assertNotEquals("", uploadId);
        return uploadId;
    }

    private TestAccountClient.Response putPart(
            TestAccountClient client,
            String uploadId,
            int partNo,
            byte[] body,
            String sha256) throws Exception {

        return client.putBytes(
                "/api/uploads/" + uploadId + "/parts/" + partNo,
                body,
                Map.of("X-Part-SHA256", sha256));
    }

    private static String createBody(String filename, long size) {
        return "{\"filename\":\"" + filename + "\",\"sizeBytes\":" + size
                + ",\"contentType\":\"video/mp4\"}";
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}