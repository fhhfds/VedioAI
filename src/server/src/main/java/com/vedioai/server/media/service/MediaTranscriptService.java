package com.vedioai.server.media.service;

import java.util.List;
import java.util.Optional;

import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Manages reusable timestamped ASR transcripts per media asset. Subsequent analysis, highlight,
 * and narration runs read directly from {@code media_transcript} with zero FFmpeg/ASR calls.
 */
@Service
public class MediaTranscriptService {

    private static final Logger log = LoggerFactory.getLogger(MediaTranscriptService.class);

    private final MediaTranscriptRepository repository;
    private final AsrTranscriptionPort asrPort;
    private final MeterRegistry meterRegistry;

    public MediaTranscriptService(
            MediaTranscriptRepository repository,
            AsrTranscriptionPort asrPort,
            MeterRegistry meterRegistry) {

        this.repository = repository;
        this.asrPort = asrPort;
        this.meterRegistry = meterRegistry;
    }

    public Optional<MediaTranscript> findReady(String ownerId, long mediaId) {
        return repository.findReady(ownerId, mediaId);
    }

    public Optional<String> findReadyText(String ownerId, long mediaId) {
        return repository.findReadyText(ownerId, mediaId);
    }

    public Optional<MediaTranscript> getOrTranscribe(
            String ownerId,
            long mediaId,
            String objectKey,
            Long durationMs) {

        String asrModel = asrPort.modelName();
        Optional<MediaTranscript> cached = repository.findReady(ownerId, mediaId)
                .filter(transcript -> asrModel.equals(transcript.asrModel()));
        if (cached.isPresent()) {
            meterRegistry.counter("vedioai.asr.cache", "result", "hit").increment();
            log.info("media_transcript_cache_hit mediaId={} segments={}",
                    mediaId, cached.get().segments().size());
            return cached;
        }

        if (!asrPort.isEnabled()) {
            return Optional.empty();
        }

        boolean claimed = repository.tryClaimRunning(
                mediaId, ownerId, asrModel, durationMs);
        if (!claimed) {
            Optional<MediaTranscript> readyAfterRace = waitForConcurrentTranscript(
                    ownerId, mediaId, asrModel);
            if (readyAfterRace.isPresent()) {
                meterRegistry.counter("vedioai.asr.cache", "result", "hit").increment();
                return readyAfterRace;
            }
            throw new IllegalStateException("字幕正在生成，请稍后重试");
        }

        meterRegistry.counter("vedioai.asr.cache", "result", "miss").increment();
        try {
            TranscriptPayload payload = asrPort.transcribeDetailed(objectKey, durationMs);
            if (payload == null || payload.fullText() == null || payload.fullText().isBlank()) {
                if (claimed) {
                    repository.releaseEmptyClaim(mediaId);
                }
                return Optional.empty();
            }
            List<TranscriptSegment> segments = payload.segments() == null
                    ? List.of()
                    : payload.segments();
            repository.saveReady(
                    mediaId,
                    ownerId,
                    asrPort.modelName(),
                    payload.language(),
                    payload.fullText(),
                    durationMs,
                    segments);
            log.info("media_transcript_saved mediaId={} segments={} chars={}",
                    mediaId, segments.size(), payload.fullText().length());
            return Optional.of(new MediaTranscript(
                    mediaId,
                    ownerId,
                    asrPort.modelName(),
                    payload.language(),
                    "READY",
                    payload.fullText(),
                    segments,
                    durationMs));
        } catch (RuntimeException exception) {
            if (claimed) {
                repository.markFailed(mediaId, exception.getMessage());
            }
            throw exception;
        }
    }

    private Optional<MediaTranscript> waitForConcurrentTranscript(
            String ownerId,
            long mediaId,
            String asrModel) {

        for (int attempt = 0; attempt < 25; attempt++) {
            Optional<MediaTranscript> ready = repository.findReady(ownerId, mediaId)
                    .filter(transcript -> asrModel.equals(transcript.asrModel()));
            if (ready.isPresent()) {
                return ready;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return repository.findReady(ownerId, mediaId)
                .filter(transcript -> asrModel.equals(transcript.asrModel()));
    }
}
