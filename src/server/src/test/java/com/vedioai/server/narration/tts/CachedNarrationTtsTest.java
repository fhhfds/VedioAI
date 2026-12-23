package com.vedioai.server.narration.tts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.storage.LocalFileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.repository.TtsCacheRepository;
import com.vedioai.server.narration.repository.TtsCacheRepository.TtsCacheEntry;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CachedNarrationTtsTest {

    @TempDir
    Path tempDir;

    @Test
    void servesCachedAudioOnSecondCallAndRecordsHitMissMetrics() throws Exception {
        MediaProperties mediaProperties = new MediaProperties();
        mediaProperties.setStorageRoot(tempDir.resolve("store").toString());
        LocalFileStore fileStore = new LocalFileStore(mediaProperties);

        NarrationProperties narrationProperties = new NarrationProperties();
        narrationProperties.setTtsModel("FunAudioLLM/CosyVoice2-0.5B");

        Map<String, TtsCacheEntry> inMemory = new ConcurrentHashMap<>();
        TtsCacheRepository repo = mock(TtsCacheRepository.class);
        when(repo.findByHash(anyString())).thenAnswer(invocation ->
                Optional.ofNullable(inMemory.get(invocation.getArgument(0))));
        org.mockito.Mockito.doAnswer(invocation -> {
            String hash = invocation.getArgument(0);
            String objectKey = invocation.getArgument(4);
            long size = invocation.getArgument(5);
            return inMemory.putIfAbsent(hash, new TtsCacheEntry(hash, objectKey, size, 0)) == null;
        }).when(repo).insertIgnore(
                anyString(), anyString(), anyString(), anyDouble(), anyString(), anyLong(), any());

        AtomicInteger delegateCalls = new AtomicInteger();
        byte[] fakeMp3 = "ID3-FAKE-MP3-PAYLOAD".getBytes(StandardCharsets.UTF_8);
        NarrationTts delegate = (text, voiceId, speed, output) -> {
            delegateCalls.incrementAndGet();
            try {
                Files.write(output, fakeMp3);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        };

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CachedNarrationTts cachedTts = new CachedNarrationTts(
                delegate, repo, fileStore, narrationProperties, registry);

        Path firstOut = tempDir.resolve("first.mp3");
        cachedTts.synthesize("  考研数学  第一章极限  ", "alex", 1.0, firstOut);
        assertEquals(1, delegateCalls.get());
        assertArrayEquals(fakeMp3, Files.readAllBytes(firstOut));

        // Normalized whitespace + same voice/speed should hit cache with 0 delegate calls.
        Path secondOut = tempDir.resolve("second.mp3");
        cachedTts.synthesize("考研数学 第一章极限", "alex", 1.001, secondOut);
        assertEquals(1, delegateCalls.get());
        assertArrayEquals(fakeMp3, Files.readAllBytes(secondOut));

        String expectedHash = CachedNarrationTts.computeContentHash(
                "FunAudioLLM/CosyVoice2-0.5B", "alex", 1.0, "考研数学 第一章极限");
        verify(repo).recordHit(eq(expectedHash));
        assertEquals(1.0, registry.counter("vedioai.tts.cache", "result", "miss").count());
        assertEquals(1.0, registry.counter("vedioai.tts.cache", "result", "hit").count());
    }

    @Test
    void evictsStaleCacheEntryAndRegeneratesWhenObjectMissing() throws Exception {
        MediaProperties mediaProperties = new MediaProperties();
        mediaProperties.setStorageRoot(tempDir.resolve("store-stale").toString());
        LocalFileStore fileStore = new LocalFileStore(mediaProperties);

        NarrationProperties narrationProperties = new NarrationProperties();
        TtsCacheRepository repo = mock(TtsCacheRepository.class);
        String hash = CachedNarrationTts.computeContentHash(
                narrationProperties.getTtsModel(), "alex", 1.0, "核心考点");
        when(repo.findByHash(hash)).thenReturn(Optional.of(
                new TtsCacheEntry(hash, "cache/tts/missing.mp3", 128, 3)));

        byte[] regenerated = "REGENERATED-AUDIO".getBytes(StandardCharsets.UTF_8);
        AtomicInteger delegateCalls = new AtomicInteger();
        NarrationTts delegate = (text, voiceId, speed, output) -> {
            delegateCalls.incrementAndGet();
            try {
                Files.write(output, regenerated);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        };

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CachedNarrationTts cachedTts = new CachedNarrationTts(
                delegate, repo, fileStore, narrationProperties, registry);

        Path output = tempDir.resolve("healed.mp3");
        cachedTts.synthesize("核心考点", "alex", 1.0, output);

        assertEquals(1, delegateCalls.get());
        assertArrayEquals(regenerated, Files.readAllBytes(output));
        verify(repo).deleteByHashAndObjectKey(hash, "cache/tts/missing.mp3");
        assertEquals(1.0, registry.counter("vedioai.tts.cache", "result", "miss").count());
    }

    @Test
    void evictsTruncatedCacheObjectAndRegenerates() throws Exception {
        MediaProperties mediaProperties = new MediaProperties();
        mediaProperties.setStorageRoot(tempDir.resolve("store-truncated").toString());
        LocalFileStore fileStore = new LocalFileStore(mediaProperties);

        NarrationProperties narrationProperties = new NarrationProperties();
        TtsCacheRepository repo = mock(TtsCacheRepository.class);
        String hash = CachedNarrationTts.computeContentHash(
                narrationProperties.getTtsModel(), "alex", 1.0, "截断缓存");
        String objectKey = "cache/tts/" + hash + ".mp3";
        try (var input = new java.io.ByteArrayInputStream("SHORT".getBytes(StandardCharsets.UTF_8))) {
            fileStore.storeExport(objectKey, input, 5, "audio/mpeg");
        }
        when(repo.findByHash(hash)).thenReturn(Optional.of(
                new TtsCacheEntry(hash, objectKey, 128, 1)));

        byte[] regenerated = "REGENERATED-AUDIO".getBytes(StandardCharsets.UTF_8);
        AtomicInteger delegateCalls = new AtomicInteger();
        NarrationTts delegate = (text, voiceId, speed, output) -> {
            delegateCalls.incrementAndGet();
            try {
                Files.write(output, regenerated);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        };

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CachedNarrationTts cachedTts = new CachedNarrationTts(
                delegate, repo, fileStore, narrationProperties, registry);

        Path output = tempDir.resolve("truncated-healed.mp3");
        cachedTts.synthesize("截断缓存", "alex", 1.0, output);

        assertEquals(1, delegateCalls.get());
        assertArrayEquals(regenerated, Files.readAllBytes(output));
        verify(repo).deleteByHashAndObjectKey(hash, objectKey);
        assertEquals(1.0, registry.counter("vedioai.tts.cache", "result", "miss").count());
    }
}
