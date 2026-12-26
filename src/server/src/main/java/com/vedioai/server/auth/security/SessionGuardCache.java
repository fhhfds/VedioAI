package com.vedioai.server.auth.security;

import java.util.List;

import com.vedioai.server.common.redis.RedisFeatureProperties;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class SessionGuardCache {

    private static final String DIRTY_SEEN_KEY = "sg:dirty_seen";
    private static final String SEEN_PREFIX = "sg:seen:";

    private static final String POP_LUA = """
            local ids = redis.call('SPOP', KEYS[1], tonumber(ARGV[1]))
            if type(ids) == 'string' then
                return {ids}
            end
            return ids
            """;
    private static final DefaultRedisScript<List> POP_SCRIPT =
            new DefaultRedisScript<>(POP_LUA, List.class);

    private static final DefaultRedisScript<Long> RECORD_SEEN = new DefaultRedisScript<>("""
            if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'EX', 60) then
                return redis.call('SADD', KEYS[2], ARGV[2])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisFeatureProperties properties;

    public SessionGuardCache(
            StringRedisTemplate redisTemplate,
            RedisFeatureProperties properties) {

        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public boolean isEnabled() {
        return properties.isSessionCacheEnabled();
    }

    public void recordSeen(long guardId) {
        redisTemplate.execute(RECORD_SEEN, List.of(SEEN_PREFIX + guardId, DIRTY_SEEN_KEY),
                Long.toString(System.currentTimeMillis()), Long.toString(guardId));
    }

    public List<Long> popDirtySeen(int limit) {
        List<?> result = redisTemplate.execute(
                POP_SCRIPT,
                List.of(DIRTY_SEEN_KEY),
                Integer.toString(Math.max(1, limit)));
        if (result == null || result.isEmpty()) {
            return List.of();
        }
        return result.stream()
                .map(value -> Long.parseLong(String.valueOf(value)))
                .toList();
    }

    public void requeueDirtySeen(List<Long> guardIds) {
        if (guardIds == null || guardIds.isEmpty()) {
            return;
        }
        String[] values = guardIds.stream().map(String::valueOf).toArray(String[]::new);
        redisTemplate.opsForSet().add(DIRTY_SEEN_KEY, values);
    }

}
