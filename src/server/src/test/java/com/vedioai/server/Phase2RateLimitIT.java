package com.vedioai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.common.ratelimit.RateLimitExceededException;
import com.vedioai.server.common.ratelimit.RedisRateLimiter;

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
                "vedioai.redis.rate-limit-enabled=true",
                "vedioai.mq.enabled=false",
                "spring.data.redis.database=15"
        })
class Phase2RateLimitIT extends IdentityIntegrationTestBase {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RedisRateLimiter rateLimiter;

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
    void luaSlidingWindowEnforcesExactLimitAndReturnsRetryAfter() {
        String subject = "subject-" + UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            rateLimiter.check("PHASE2_UNIT", subject, 60, 3);
        }
        RateLimitExceededException exception = assertThrows(
                RateLimitExceededException.class,
                () -> rateLimiter.check("PHASE2_UNIT", subject, 60, 3));
        assertTrue(exception.getRetryAfterSeconds() >= 1);
        assertTrue(exception.getRetryAfterSeconds() <= 60);
    }

    @Test
    void otpEndpointReturns429AndRetryAfterOnNPlusOneRequest() throws Exception {
        TestAccountClient client = new TestAccountClient(port);
        client.refreshCsrf();
        String email = "p2otp+" + UUID.randomUUID().toString().replace("-", "") + "@example.invalid";
        String body = "{\"email\":\"" + email + "\"}";

        TestAccountClient.Response first = client.post(
                "/api/auth/registration-challenges", body);
        assertEquals(202, first.status(), first.body());

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/auth/registration-challenges"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Cookie", client.cookie())
                .header("X-CSRF-TOKEN", client.csrfToken())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> second = httpClient.send(
                request, HttpResponse.BodyHandlers.ofString());
        assertEquals(429, second.statusCode(), second.body());
        assertTrue(second.body().contains("RATE_LIMITED"));
        assertTrue(second.headers().firstValue("Retry-After").isPresent());
        long retryAfter = Long.parseLong(second.headers().firstValue("Retry-After").orElse("0"));
        assertTrue(retryAfter >= 1 && retryAfter <= 60);
    }
}