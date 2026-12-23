package com.vedioai.server.narration.tts;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.repository.TtsCacheRepository.TtsCacheEntry;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decorator around {@link NarrationTts} providing content-addressed MP3 caching backed by
 * {@code tts_audio_cache} and {@link FileStore}. Re-rendering after minor edits only synthesizes
 * modified segments while identical segments are served from cache at zero AI cost.
 */
public class CachedNarrationTts implements NarrationTts {

    private static final Logger log = LoggerFactory.getLogger(CachedNarrationTts.class);

    private final NarrationTts delegate;
    private final TtsCacheRepository cacheRepository;
    private final FileStore fileStore;
    private final NarrationProperties properties;
    private final MeterRegistry meterRegistry;

    public CachedNarrationTts(
            NarrationTts delegate,
            TtsCacheRepository cacheRepository,
            FileStore fileStore,
            NarrationProperties properties,
            MeterRegistry meterRegistry) {

        this.delegate = delegate;
        this.cacheRepository = cacheRepository;
        this.fileStore = fileStore;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public void synthesize(String text, String voiceId, double speed, Path output) {
        double clampedSpeed = clampSpeed(speed);
        String key = computeContentHash(properties.getTtsModel(), voiceId, clampedSpeed, text);

        Optional<TtsCacheEntry> cached = findCacheEntryQuietly(key);
        if (cached.isPresent() && copyFromCache(cached.get(), output)) {
            meterRegistry.counter("vedioai.tts.cache", "result", "hit").increment();
            recordHitQuietly(key);
            return;
        }

        meterRegistry.counter("vedioai.tts.cache", "result", "miss").increment();
        delegate.synthesize(text, voiceId, speed, output);
        storeInCacheQuietly(key, voiceId, clampedSpeed, output);
    }

    public static String computeContentHash(
            String ttsModel,
            String voiceId,
            double speed,
            String text) {

        double clampedSpeed = clampSpeed(speed);
        String normalizedText = text == null ? "" : text.trim().replaceAll("\\s+", " ");
        String canonical = (ttsModel == null ? "" : ttsModel.trim())
                + "|" + (voiceId == null ? "" : voiceId.trim())
                + "|" + String.format(Locale.ROOT, "%.2f", clampedSpeed)
                + "|" + normalizedText;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static double clampSpeed(double speed) {
        return Math.max(0.25, Math.min(4.0, speed));
    }

    private Optional<TtsCacheEntry> findCacheEntryQuietly(String key) {
        try {
            return cacheRepository.findByHash(key);
        } catch (RuntimeException exception) {
            log.warn("tts_cache_lookup_failed key={} type={}",
                    key, exception.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private boolean copyFromCache(TtsCacheEntry entry, Path output) {
        if (entry.sizeBytes() <= 0) {
            return false;
        }
        try (InputStream input = fileStore.openRange(entry.objectKey(), 0, entry.sizeBytes())) {
            long copied = Files.copy(input, output, StandardCopyOption.REPLACE_EXISTING);
            if (copied > 0) {
                return true;
            }
        } catch (IOException | RuntimeException exception) {
            log.warn("tts_cache_object_missing key={} objectKey={} evicting_entry",
                    entry.contentSha256(), entry.objectKey());
            evictQuietly(entry.contentSha256());
        }
        return false;
    }

    private void storeInCacheQuietly(String key, String voiceId, double speed, Path output) {
        try {
            if (!Files.isRegularFile(output)) {
                return;
            }
            long size = Files.size(output);
            if (size <= 0) {
                return;
            }
            String objectKey = "cache/tts/" + key + ".mp3";
            try (InputStream input = Files.newInputStream(output)) {
                fileStore.storeExport(objectKey, input, size, "audio/mpeg");
            }
            cacheRepository.insertIgnore(
                    key,
                    properties.getTtsModel(),
                    voiceId,
                    speed,
                    objectKey,
                    size,
                    null);
        } catch (IOException | RuntimeException exception) {
            log.warn("tts_cache_store_failed key={} type={}",
                    key, exception.getClass().getSimpleName());
        }
    }

    private void recordHitQuietly(String key) {
        try {
            cacheRepository.recordHit(key);
        } catch (RuntimeException exception) {
            log.debug("tts_cache_hit_update_failed key={}", key);
        }
    }

    private void evictQuietly(String key) {
        try {
            cacheRepository.deleteByHash(key);
        } catch (RuntimeException exception) {
            log.debug("tts_cache_evict_failed key={}", key);
        }
    }
}
