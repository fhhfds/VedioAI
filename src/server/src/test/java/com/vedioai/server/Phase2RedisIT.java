package com.vedioai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.auth.security.SessionSeenFlushWorker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {
                "vedioai.auth.mail.delivery-mode=local-catcher",
                "vedioai.auth.mail.dispatcher-enabled=false",
                "vedioai.media.storage-type=local",
                "vedioai.media.worker-enabled=false",
                "vedioai.media.cleanup-enabled=false",
                "vedioai.analysis.worker-enabled=false",
                "vedioai.narration.worker-enabled=false",
                "vedioai.artifact.cleanup-enabled=false",
                "vedioai.publish.worker-enabled=false",
                "vedioai.redis.enabled=true",
                "vedioai.redis.session-cache-enabled=true",
                "vedioai.redis.hot-cache-enabled=true",
                "vedioai.redis.rate-limit-enabled=false",
                "vedioai.mq.enabled=false",
                "spring.data.redis.database=15"
        })
class Phase2RedisIT extends IdentityIntegrationTestBase {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private SessionSeenFlushWorker sessionSeenFlushWorker;

    @BeforeEach
    void clearRedisTestDatabase() {
        var connection = (org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory)
                redisTemplate.getConnectionFactory();
        assertNotNull(connection);
        assertEquals("127.0.0.1", connection.getHostName());
        assertEquals(16379, connection.getPort());
        assertEquals(15, connection.getDatabase());
        Set<String> keys = redisTemplate.keys("*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void concurrentIdempotentAnalysisRequestsCreateSingleRun() throws Exception {
        RegisteredUser user = registerUser("幂等并发用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String mediaId = Phase2TestFixtures.createReadyMedia(
                jdbcTemplate, user.userId(), "idempotent-video.mp4");
        String key = UUID.randomUUID().toString();
        String goal = "idempotent-goal-" + UUID.randomUUID();
        String body = "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"" + goal + "\"}";

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        String analysisId = null;
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return rawPost(
                            "/api/analysis",
                            body,
                            client.cookie(),
                            client.csrfToken(),
                            Map.of("Idempotency-Key", key));
                }));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get());
            }

            int accepted = 0;
            for (HttpResponse<String> response : responses) {
                assertTrue(
                        response.statusCode() == 202 || response.statusCode() == 409,
                        "unexpected status " + response.statusCode() + ": " + response.body());
                if (response.statusCode() == 202) {
                    accepted++;
                    String currentId = TestAccountClient.jsonString(response.body(), "analysisId");
                    assertNotNull(currentId, response.body());
                    if (analysisId == null) {
                        analysisId = currentId;
                    } else {
                        assertEquals(analysisId, currentId);
                    }
                } else {
                    assertTrue(response.body().contains("REQUEST_IN_PROGRESS"), response.body());
                }
            }
            assertTrue(accepted >= 1);
        } finally {
            pool.shutdownNow();
        }

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM analysis_run WHERE owner_id = ? AND goal = ?",
                Integer.class,
                user.userId(),
                goal);
        assertEquals(1, count);

        TestAccountClient.Response replay = client.postWithHeaders(
                "/api/analysis",
                body,
                Map.of("Idempotency-Key", key));
        assertEquals(202, replay.status(), replay.body());
        assertEquals(analysisId, TestAccountClient.jsonString(replay.body(), "analysisId"));

        TestAccountClient.Response conflict = client.postWithHeaders(
                "/api/analysis",
                "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"" + goal + "-different\"}",
                Map.of("Idempotency-Key", key));
        assertEquals(409, conflict.status(), conflict.body());
        assertTrue(conflict.body().contains("IDEMPOTENCY_KEY_CONFLICT"), conflict.body());
    }

    @Test
    void databaseRejectsRevokedSessionsWithRedisEnabled() throws Exception {
        RegisteredUser user = registerUser("缓存失效用户");
        TestAccountClient clientA = loggedIn(user.email(), user.password());
        TestAccountClient clientB = loggedIn(user.email(), user.password());

        assertEquals(200, clientA.get("/api/auth/sessions").status());
        assertEquals(200, clientB.get("/api/auth/sessions").status());

        String changePassword = "{\"currentPassword\":\"" + user.password()
                + "\",\"newPassword\":\"Changed-Passphrase-42!\"}";
        assertEquals(204, clientA.post("/api/auth/password/change", changePassword).status());

        TestAccountClient.Response afterChange = clientB.get("/api/auth/sessions");
        assertEquals(401, afterChange.status(), afterChange.body());
        assertTrue(afterChange.body().contains("SESSION_EXPIRED"), afterChange.body());

        RegisteredUser other = registerUser("设备撤销用户");
        TestAccountClient first = loggedIn(other.email(), other.password());
        TestAccountClient second = loggedIn(other.email(), other.password());
        String secondSessionUid = sessionUid(second);
        assertEquals(200, second.get("/api/auth/sessions").status());
        assertEquals(204, first.delete("/api/auth/sessions/" + secondSessionUid).status());

        TestAccountClient.Response afterRevoke = second.get("/api/auth/sessions");
        assertEquals(401, afterRevoke.status(), afterRevoke.body());
        assertTrue(afterRevoke.body().contains("SESSION_EXPIRED"), afterRevoke.body());
    }

    @Test
    void sessionSeenThrottleQueuesDirtyGuardAndFlushesLastSeen() throws Exception {
        RegisteredUser user = registerUser("在线节流用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        long userId = databaseUserId(user.userId());
        jdbcTemplate.update(
                "UPDATE auth_session_guard SET last_seen_at = '2020-01-01 00:00:00' WHERE user_id = ?",
                userId);

        assertEquals(200, client.get("/api/auth/sessions").status());
        Long guardId = jdbcTemplate.queryForObject(
                "SELECT id FROM auth_session_guard WHERE user_id = ? AND status = 'ACTIVE' ORDER BY id DESC LIMIT 1",
                Long.class,
                userId);
        assertNotNull(guardId);
        assertTrue(Boolean.TRUE.equals(redisTemplate.opsForSet().isMember(
                "sg:dirty_seen", Long.toString(guardId))));

        assertTrue(sessionSeenFlushWorker.runOnce());
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT last_seen_at > '2020-01-02 00:00:00' FROM auth_session_guard WHERE id = ?",
                Integer.class,
                guardId) == 1);
    }

    @Test
    void hotCacheServesDetailAndInvalidatesOnFolderMoveWithNullSentinel() throws Exception {
        RegisteredUser user = registerUser("热点缓存用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String mediaId = Phase2TestFixtures.createReadyMedia(
                jdbcTemplate, user.userId(), "cached-video.mp4");
        String cacheKey = "cache:media:detail:" + user.userId() + ":" + mediaId;

        assertEquals(200, client.get("/api/media/" + mediaId).status());
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(cacheKey)));
        String cachedValue = redisTemplate.opsForValue().get(cacheKey);
        assertNotNull(cachedValue);
        assertTrue(cachedValue.contains("\"logicalExpireAt\""));

        TestAccountClient.Response createdFolder = client.post(
                "/api/media/folders", "{\"name\":\"缓存测试\"}");
        assertEquals(201, createdFolder.status(), createdFolder.body());
        String folderId = TestAccountClient.jsonString(createdFolder.body(), "folderId");
        TestAccountClient.Response assigned = client.put(
                "/api/media/" + mediaId + "/folder",
                "{\"folderId\":\"" + folderId + "\"}");
        assertEquals(200, assigned.status(), assigned.body());
        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(cacheKey)));

        TestAccountClient.Response detail = client.get("/api/media/" + mediaId);
        assertEquals(200, detail.status(), detail.body());
        assertTrue(detail.body().contains("\"folderName\":\"缓存测试\""));

        String missingId = "med_missing_" + UUID.randomUUID().toString().replace("-", "");
        String missingKey = "cache:media:detail:" + user.userId() + ":" + missingId;
        assertEquals(404, client.get("/api/media/" + missingId).status());
        assertEquals("__NULL__", redisTemplate.opsForValue().get(missingKey));
        assertEquals(404, client.get("/api/media/" + missingId).status());

        long mediaRowId = jdbcTemplate.queryForObject(
                "SELECT id FROM media WHERE media_uid = ?", Long.class, mediaId);
        String runUid = "ana_p2_" + UUID.randomUUID().toString().replace("-", "");
        Phase2TestFixtures.createAnalysisRun(
                jdbcTemplate, user.userId(), mediaRowId, runUid, "SUCCEEDED");
        TestAccountClient.Response run = client.get("/api/analysis/" + runUid);
        assertEquals(200, run.status(), run.body());
        String runKey = "cache:analysis:run:" + user.userId() + ":" + runUid;
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(runKey)));
    }

    private HttpResponse<String> rawPost(
            String path,
            String body,
            String cookie,
            String csrf,
            Map<String, String> extraHeaders) throws Exception {

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        if (csrf != null) {
            builder.header("X-CSRF-TOKEN", csrf);
        }
        extraHeaders.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String sessionUid(TestAccountClient client) throws Exception {
        return TestAccountClient.jsonString(client.me().body(), "sessionId");
    }
}