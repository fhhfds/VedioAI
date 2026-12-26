package com.vedioai.server.common.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.redis.RedisFeatureProperties;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class LogicalCache {

    private static final Logger log = LoggerFactory.getLogger(LogicalCache.class);
    private static final String NULL_SENTINEL = "__NULL__";
    private static final String LOCK_PREFIX = "lock:cache:";

    private final StringRedisTemplate redisTemplate;
    private final RedisFeatureProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final Executor cacheExecutor;

    public LogicalCache(
            StringRedisTemplate redisTemplate,
            RedisFeatureProperties properties,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor cacheExecutor) {

        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.cacheExecutor = cacheExecutor;
    }

    public <T> Optional<T> get(
            String key,
            Class<T> type,
            Supplier<Optional<T>> loader) {

        if (!properties.isHotCacheEnabled()) {
            return loader.get();
        }
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw != null) {
                if (NULL_SENTINEL.equals(raw)) {
                    meterRegistry.counter("vedioai.cache", "result", "null").increment();
                    return Optional.empty();
                }
                JsonNode root = objectMapper.readTree(raw);
                JsonNode dataNode = root.get("data");
                long logicalExpireAt = root.path("logicalExpireAt").asLong(0L);
                T value = dataNode == null || dataNode.isNull()
                        ? null
                        : objectMapper.treeToValue(dataNode, type);
                if (System.currentTimeMillis() >= logicalExpireAt) {
                    meterRegistry.counter("vedioai.cache", "result", "stale").increment();
                    if (tryLock(key)) {
                        scheduleRefresh(key, type, loader);
                    }
                } else {
                    meterRegistry.counter("vedioai.cache", "result", "hit").increment();
                }
                return Optional.ofNullable(value);
            }
            meterRegistry.counter("vedioai.cache", "result", "miss").increment();
            Optional<T> loaded = loader.get();
            if (loaded.isPresent()) {
                put(key, loaded.get());
            } else {
                putNull(key);
            }
            return loaded;
        } catch (Exception exception) {
            meterRegistry.counter("vedioai.cache", "result", "fallback").increment();
            log.debug("cache_read_failed key={} type={}",
                    key, exception.getClass().getSimpleName());
            try {
                redisTemplate.delete(key);
            } catch (RuntimeException ignored) {
                // Redis unavailable; caller still gets the DB result below.
            }
            return loader.get();
        }
    }

    public void put(String key, Object value) {
        try {
            long logicalExpireAt = System.currentTimeMillis()
                    + Math.max(1L, properties.getCacheLogicalTtl().toMillis());
            String json = objectMapper.writeValueAsString(Map.of(
                    "data", value,
                    "logicalExpireAt", logicalExpireAt));
            long physicalSeconds = Math.max(1L, properties.getCacheLogicalTtl().toSeconds() * 3L);
            redisTemplate.opsForValue().set(key, json, Duration.ofSeconds(physicalSeconds));
        } catch (Exception exception) {
            log.debug("cache_write_failed key={} type={}",
                    key, exception.getClass().getSimpleName());
        }
    }

    public void putNull(String key) {
        try {
            redisTemplate.opsForValue().set(
                    key,
                    NULL_SENTINEL,
                    Duration.ofSeconds(Math.max(1L, properties.getCacheNullTtl().toSeconds())));
        } catch (RuntimeException exception) {
            log.debug("cache_write_null_failed key={} type={}",
                    key, exception.getClass().getSimpleName());
        }
    }

    public void evict(String key) {
        if (!properties.isHotCacheEnabled()) {
            return;
        }
        afterCommit(() -> {
            try {
                redisTemplate.delete(key);
            } catch (RuntimeException exception) {
                log.debug("cache_evict_failed key={} type={}",
                        key, exception.getClass().getSimpleName());
            }
        });
    }

    public void evictAll(Collection<String> keys) {
        if (!properties.isHotCacheEnabled() || keys == null || keys.isEmpty()) {
            return;
        }
        afterCommit(() -> {
            try {
                redisTemplate.delete(keys);
            } catch (RuntimeException exception) {
                log.debug("cache_evict_all_failed count={} type={}",
                        keys.size(), exception.getClass().getSimpleName());
            }
        });
    }

    private boolean tryLock(String key) {
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                    LOCK_PREFIX + key, "1", Duration.ofSeconds(15));
            return Boolean.TRUE.equals(acquired);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private void releaseLock(String key) {
        try {
            redisTemplate.delete(LOCK_PREFIX + key);
        } catch (RuntimeException ignored) {
            // Lock expires automatically.
        }
    }

    private <T> void scheduleRefresh(String key, Class<T> type, Supplier<Optional<T>> loader) {
        try {
            cacheExecutor.execute(() -> {
                try {
                    Optional<T> fresh = loader.get();
                    if (fresh.isPresent()) {
                        put(key, fresh.get());
                    } else {
                        putNull(key);
                    }
                    meterRegistry.counter("vedioai.cache", "result", "rebuilt").increment();
                } catch (RuntimeException exception) {
                    log.debug("cache_refresh_failed key={} type={}",
                            key, exception.getClass().getSimpleName());
                } finally {
                    releaseLock(key);
                }
            });
        } catch (RejectedExecutionException exception) {
            releaseLock(key);
        }
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}