package com.vedioai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.common.redis.RedisFeatureProperties;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "vedioai.auth.mail.dispatcher-enabled=false",
        "vedioai.media.worker-enabled=false",
        "vedioai.analysis.worker-enabled=false",
        "vedioai.redis.enabled=true",
        "vedioai.redis.rate-limit-enabled=false",
        "spring.data.redis.port=1",
        "spring.data.redis.connect-timeout=200ms",
        "spring.data.redis.timeout=200ms"
})
class Phase2RedisOutageIT extends IdentityIntegrationTestBase {

    @Autowired
    private RedisFeatureProperties redis;

    @Test
    void fallsBackToDatabaseAndReplaysExistingTasksWhileRedisIsUnavailable() throws Exception {
        RegisteredUser user = registerUser("Redis outage");
        TestAccountClient client = loggedIn(user.email(), user.password());
        TestAccountClient other = loggedIn(user.email(), user.password());
        assertEquals(200, other.me().status());
        assertEquals(404, client.get("/api/highlights").status());
        String session = TestAccountClient.jsonString(other.me().body(), "sessionId");
        long dbUser = databaseUserId(user.userId());
        jdbcTemplate.update("UPDATE auth_session_guard SET last_seen_at = '2020-01-01 00:00:00' WHERE user_id = ?", dbUser);
        assertEquals(200, client.me().status());
        assertTrue(jdbcTemplate.queryForObject("""
                SELECT MAX(last_seen_at) > '2020-01-02 00:00:00' FROM auth_session_guard WHERE user_id = ?
                """, Boolean.class, dbUser));

        String media = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "outage.mp4");
        String body = "{\"mediaId\":\"" + media + "\",\"goal\":\"outage-replay\"}";
        Map<String, String> headers = Map.of("Idempotency-Key", UUID.randomUUID().toString());
        var created = client.postWithHeaders("/api/analysis", body, headers);
        assertEquals(202, created.status(), created.body());
        redis.setRateLimitEnabled(true);
        try {
            var replay = client.postWithHeaders("/api/analysis", body, headers);
            assertEquals(202, replay.status(), replay.body());
            assertEquals(TestAccountClient.jsonString(created.body(), "analysisId"),
                    TestAccountClient.jsonString(replay.body(), "analysisId"));
            var newWork = client.postWithHeaders("/api/analysis", body,
                    Map.of("Idempotency-Key", UUID.randomUUID().toString()));
            assertEquals(503, newWork.status(), newWork.body());
            assertEquals(204, client.delete("/api/auth/sessions/" + session).status());
            assertEquals(401, other.me().status());
        } finally {
            redis.setRateLimitEnabled(false);
        }
    }
}
