package com.vedioai.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

import com.vedioai.server.common.async.JobLeaseRenewer;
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

        MediaTranscriptService service = service(repo, asrPort, registry);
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
        when(repo.tryClaimRunning(99L, "usr_1", "asr-v3", 10_000L))
                .thenReturn(Optional.of(1L));
        when(repo.saveReady(
                eq(99L), eq("usr_1"), eq("asr-v3"), eq("zh"),
                eq("第一段 第二段"), eq(10_000L), any(), eq(1L)))
                .thenReturn(true);

        List<TranscriptSegment> segments = List.of(
                new TranscriptSegment(0, 0, 5000, "第一段"),
                new TranscriptSegment(1, 5000, 10000, "第二段"));
        when(asrPort.transcribeDetailed("uploads/obj", 10_000L))
                .thenReturn(new TranscriptPayload("第一段 第二段", "zh", segments));

        MediaTranscriptService service = service(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 99L, "uploads/obj", 10_000L);

        assertTrue(result.isPresent());
        assertEquals(2, result.get().segments().size());
        verify(repo).saveReady(
                eq(99L), eq("usr_1"), eq("asr-v3"), eq("zh"),
                eq("第一段 第二段"), eq(10_000L), eq(segments), eq(1L));
        assertEquals(1.0, registry.counter("vedioai.asr.cache", "result", "miss").count());
    }

    @Test
    void returnsConcurrentlyProducedTranscriptWhenClaimIsHeld() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        MediaTranscript ready = new MediaTranscript(
                12L, "usr_1", "asr-v3", "zh", "READY", "并发字幕",
                List.of(new TranscriptSegment(0, 0, 3000, "并发字幕")), 3000L);
        when(asrPort.isEnabled()).thenReturn(true);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.findReady("usr_1", 12L))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(ready));
        when(repo.tryClaimRunning(12L, "usr_1", "asr-v3", 3000L))
                .thenReturn(Optional.empty());

        MediaTranscriptService service = service(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 12L, "uploads/obj", 3000L);

        assertTrue(result.isPresent());
        assertEquals("并发字幕", result.get().fullText());
        verify(asrPort, never()).transcribeDetailed(anyString(), any());
        assertEquals(1.0, registry.counter("vedioai.asr.cache", "result", "hit").count());
    }

    @Test
    void retriesClaimWhenConcurrentWorkerReleasedWithoutResult() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        List<TranscriptSegment> segments = List.of(new TranscriptSegment(0, 0, 1000, "重试成功"));
        when(asrPort.isEnabled()).thenReturn(true);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.findReady("usr_1", 13L)).thenReturn(Optional.empty());
        when(repo.tryClaimRunning(13L, "usr_1", "asr-v3", 1000L))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(2L));
        when(repo.isClaimActive("usr_1", 13L)).thenReturn(false);
        when(repo.isMediaReady("usr_1", 13L)).thenReturn(true);
        when(asrPort.transcribeDetailed("uploads/obj", 1000L))
                .thenReturn(new TranscriptPayload("重试成功", "zh", segments));
        when(repo.saveReady(
                eq(13L), eq("usr_1"), eq("asr-v3"), eq("zh"),
                eq("重试成功"), eq(1000L), eq(segments), eq(2L)))
                .thenReturn(true);

        MediaTranscriptService service = service(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 13L, "uploads/obj", 1000L);

        assertTrue(result.isPresent());
        assertEquals("重试成功", result.get().fullText());
        verify(repo, org.mockito.Mockito.times(2))
                .tryClaimRunning(13L, "usr_1", "asr-v3", 1000L);
    }

    @Test
    void marksClaimFailedOnlyWithOwnFenceTokenWhenAsrFails() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        when(asrPort.isEnabled()).thenReturn(true);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.findReady("usr_1", 21L)).thenReturn(Optional.empty());
        when(repo.tryClaimRunning(21L, "usr_1", "asr-v3", 1000L)).thenReturn(Optional.of(3L));
        when(asrPort.transcribeDetailed("uploads/obj", 1000L))
                .thenThrow(new IllegalStateException("ASR 服务不可用"));

        MediaTranscriptService service = service(repo, asrPort, registry);

        assertThrows(
                IllegalStateException.class,
                () -> service.getOrTranscribe("usr_1", 21L, "uploads/obj", 1000L));
        verify(repo).markFailed(21L, "usr_1", 3L, "ASR 服务不可用");
    }

    @Test
    void throwsMediaNotReadyWhenClaimCannotFindReadyMedia() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        when(asrPort.isEnabled()).thenReturn(true);
        when(asrPort.modelName()).thenReturn("asr-v3");
        when(repo.findReady("usr_1", 31L)).thenReturn(Optional.empty());
        when(repo.tryClaimRunning(31L, "usr_1", "asr-v3", 1000L)).thenReturn(Optional.empty());
        when(repo.isClaimActive("usr_1", 31L)).thenReturn(false);
        when(repo.isMediaReady("usr_1", 31L)).thenReturn(false);

        MediaTranscriptService service = service(repo, asrPort, registry);

        assertThrows(
                MediaTranscriptService.MediaNotReadyException.class,
                () -> service.getOrTranscribe("usr_1", 31L, "uploads/obj", 1000L));
        verify(asrPort, never()).transcribeDetailed(anyString(), any());
    }

    @Test
    void returnsEmptyWhenAsrDisabledAndNotCached() {
        MediaTranscriptRepository repo = mock(MediaTranscriptRepository.class);
        AsrTranscriptionPort asrPort = mock(AsrTranscriptionPort.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        when(repo.findReady("usr_1", 7L)).thenReturn(Optional.empty());
        when(asrPort.isEnabled()).thenReturn(false);

        MediaTranscriptService service = service(repo, asrPort, registry);
        Optional<MediaTranscript> result = service.getOrTranscribe("usr_1", 7L, "uploads/obj", 5000L);

        assertTrue(result.isEmpty());
        verify(repo, never()).tryClaimRunning(anyLong(), anyString(), anyString(), any());
    }

    private static MediaTranscriptService service(
            MediaTranscriptRepository repo,
            AsrTranscriptionPort asrPort,
            SimpleMeterRegistry registry) {

        return new MediaTranscriptService(repo, asrPort, registry, mock(JobLeaseRenewer.class));
    }
}
