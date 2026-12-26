package com.vedioai.server.common.ratelimit;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.vedioai.server.common.redis.RedisFeatureProperties;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    private static final String LUA = """
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)
            local count = redis.call('ZCARD', KEYS[1])
            if count >= limit then
                local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
                local retryAfterMs = (tonumber(oldest[2]) + window) - now
                return {0, count, math.max(1, retryAfterMs)}
            end
            redis.call('ZADD', KEYS[1], now, ARGV[4])
            redis.call('PEXPIRE', KEYS[1], window + 1000)
            return {1, count + 1, 0}
            """;

    private static final DefaultRedisScript<List> SCRIPT =
            new DefaultRedisScript<>(LUA, List.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisFeatureProperties properties;
    private final MeterRegistry meterRegistry;
    private final Map<String, Deque<Long>> fallbackBuckets = new ConcurrentHashMap<>();

    public RedisRateLimiter(
            StringRedisTemplate redisTemplate,
            RedisFeatureProperties properties,
            MeterRegistry meterRegistry) {

        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    public void check(String scope, String subject, int windowSeconds, int maxRequests) {
        if (!properties.isRateLimitEnabled()) {
            return;
        }
        String key = "rl:" + scope + ":" + subject;
        long nowMs = System.currentTimeMillis();
        long windowMs = Math.max(1L, windowSeconds) * 1000L;
        try {
            List<?> result = redisTemplate.execute(
                    SCRIPT,
                    List.of(key),
                    Long.toString(nowMs),
                    Long.toString(windowMs),
                    Integer.toString(Math.max(1, maxRequests)),
                    UUID.randomUUID().toString());
            if (result == null || result.isEmpty()) {
                throw new IllegalStateException("empty rate limit script result");
            }
            long allowed = number(result.get(0));
            if (allowed == 0L) {
                long retryAfterMs = result.size() > 2 ? number(result.get(2)) : windowMs;
                meterRegistry.counter("vedioai.ratelimit.blocked", "scope", scope).increment();
                throw new RateLimitExceededException((retryAfterMs + 999L) / 1000L);
            }
            meterRegistry.counter("vedioai.ratelimit.allowed", "scope", scope).increment();
        } catch (RateLimitExceededException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            meterRegistry.counter("vedioai.ratelimit.fallback", "scope", scope).increment();
            log.warn("ratelimit_redis_unavailable scope={} type={}",
                    scope, exception.getClass().getSimpleName());
            if (scope.startsWith("AI_") || scope.startsWith("TTS_")
                    || (isSensitive(scope) && properties.isRateLimitFailClosed())) {
                throw new RateLimitUnavailableException();
            }
            checkLocalFallback(key, windowMs, maxRequests, scope);
        }
    }

    private void checkLocalFallback(String key, long windowMs, int maxRequests, String scope) {
        long now = System.currentTimeMillis();
        Deque<Long> bucket = fallbackBuckets.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && bucket.peekFirst() <= now - windowMs) {
                bucket.pollFirst();
            }
            if (bucket.size() >= maxRequests) {
                long oldest = bucket.peekFirst() == null ? now : bucket.peekFirst();
                long retryAfterMs = Math.max(1L, oldest + windowMs - now);
                meterRegistry.counter("vedioai.ratelimit.blocked", "scope", scope).increment();
                throw new RateLimitExceededException((retryAfterMs + 999L) / 1000L);
            }
            bucket.addLast(now);
        }
        if (fallbackBuckets.size() > 10_000) {
            fallbackBuckets.clear();
        }
    }

    private static boolean isSensitive(String scope) {
        return scope.startsWith("LOGIN") || scope.startsWith("OTP");
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}