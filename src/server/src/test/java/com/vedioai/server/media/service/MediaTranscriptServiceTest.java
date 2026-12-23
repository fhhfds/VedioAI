package com.vedioai.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

class MediaTranscriptServiceTest {

    @Test
    void returnsCachedTranscriptWithoutCallingAsr() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        MediaTranscript existing = new MediaTranscript(
                42L, "usr_1", "asr-v3", "zh", "READY", "缓存字幕",
                List.of(new TranscriptSegment(0, 0, 5000, "缓存字幕")), 5000L);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.findReady("usr_1", 42L)).thenReturn(Optional.of(existing));

        MediaTranscriptService service = new MediaTranscriptService(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 42L, "uploads/obj", 5000L);

        assertTrue(result.isPresent());
        assertEquals("缓存字幕", result.get().fullText());
        verify(asrPort, never()).transcribeDetailed(anyString(), any());
        assertEquals(1.0, registry.counter("vedioai.asr.cache", "result", "hit").count());
    }

    @Test
    void transcribesAndPersistsSegmentsOnCacheMiss() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        when(repo.findReady("usr_1", 99L)).thenReturn(Optional.empty());
        when(asrPort.isEnabled()).thenReturn(true);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.tryClaimRunning(99L, "usr_1", "asr-v3", 10_000L)).thenReturn(true);

        List<TranscriptSegment> segments = List.of(
                new TranscriptSegment(0, 0, 5000, "第一段"),
                new TranscriptSegment(1, 5000, 10000, "第二段"));
        when(asrPort.transcribeDetailed("uploads/obj", 10_000L))
                .thenReturn(new TranscriptPayload("第一段 第二段", "zh", segments));

        MediaTranscriptService service = new MediaTranscriptService(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 99L, "uploads/obj", 10_000L);

        assertTrue(result.isPresent());
        assertEquals(2, result.get().segments().size());
        verify(repo).saveReady(
                eq(99L), eq("usr_1"), eq("asr-v3"), eq("zh"),
                eq("第一段 第二段"), eq(10_000L), eq(segments));
        assertEquals(1.0, registry.counter("vedioai.asr.cache", "result", "miss").count());
    }

    @Test
    void returnsEmptyWhenAsrDisabledAndNotCached() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        when(repo.findReady("usr_1", 7L)).thenReturn(Optional.empty());
        when(asrPort.isEnabled()).thenReturn(false);

        MediaTranscriptService service = new MediaTranscriptService(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 7L, "uploads/obj", 5000L);

        assertTrue(result.isEmpty());
        verify(repo, never()).tryClaimRunning(anyLong(), anyString(), anyString(), any());
    }
}
