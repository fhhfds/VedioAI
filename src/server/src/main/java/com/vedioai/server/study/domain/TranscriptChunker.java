package com.vedioai.server.study.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;

/**
 * Aggregates timestamped ASR segments into 45–90s overlapping chunks (~15s overlap)
 * and supports COARSE single-block transcripts without fabricating timestamps.
 */
public final class TranscriptChunker {

    public static final String GRANULARITY_SEGMENT = "SEGMENT";
    public static final String GRANULARITY_COARSE = "COARSE";

    private static final int MAX_CHUNK_CHARS = 2400;
    private static final int COARSE_CHUNK_CHARS = 900;
    private static final int COARSE_OVERLAP_CHARS = 150;

    private TranscriptChunker() {
    }

    public static String chunkUid(long mediaId, int indexVersion, int chunkNo) {
        return "chk_" + mediaId + "_" + indexVersion + "_" + chunkNo;
    }

    public static ChunkingResult chunk(
            long mediaId,
            int indexVersion,
            MediaTranscript transcript,
            Long mediaDurationMs,
            int minSeconds,
            int maxSeconds,
            int overlapSeconds) {

        if (transcript == null) {
            return new ChunkingResult(GRANULARITY_COARSE, List.of());
        }
        long durationMs = mediaDurationMs != null && mediaDurationMs > 0
                ? mediaDurationMs
                : (transcript.durationMs() != null && transcript.durationMs() > 0
                        ? transcript.durationMs()
                        : 0L);
        long minMs = Math.max(5, minSeconds) * 1000L;
        long maxMs = Math.max(minMs, Math.max(10, maxSeconds) * 1000L);
        long overlapMs = Math.min(Math.max(0, overlapSeconds) * 1000L, maxMs / 2);

        List<TranscriptSegment> validSegments = transcript.segments() == null
                ? List.of()
                : transcript.segments().stream()
                        .filter(seg -> seg != null && seg.text() != null && !seg.text().isBlank())
                        .sorted(Comparator.comparingInt(TranscriptSegment::seqNo))
                        .map(seg -> normalizeSegment(seg, durationMs))
                        .toList();

        if (isCoarseTranscript(validSegments, durationMs, maxMs)) {
            String fullText = transcript.fullText() != null && !transcript.fullText().isBlank()
                    ? transcript.fullText().trim()
                    : (validSegments.isEmpty() ? "" : validSegments.get(0).text());
            if (fullText.isBlank()) {
                return new ChunkingResult(GRANULARITY_COARSE, List.of());
            }
            long coarseEndMs = durationMs > 0
                    ? durationMs
                    : (validSegments.isEmpty() ? 0L : validSegments.get(0).endMs());
            List<TranscriptChunk> coarseChunks = chunkCoarseText(
                    mediaId, indexVersion, fullText, coarseEndMs);
            return new ChunkingResult(GRANULARITY_COARSE, coarseChunks);
        }

        List<TranscriptChunk> chunks = new ArrayList<>();
        int startIdx = 0;
        int chunkNo = 0;
        while (startIdx < validSegments.size()) {
            TranscriptSegment first = validSegments.get(startIdx);
            long windowStart = first.startMs();
            long windowEnd = first.endMs();
            int endIdx = startIdx;
            StringBuilder text = new StringBuilder(first.text());

            while (endIdx + 1 < validSegments.size()) {
                TranscriptSegment next = validSegments.get(endIdx + 1);
                long candidateEnd = Math.max(windowEnd, next.endMs());
                long candidateSpan = candidateEnd - windowStart;
                long currentSpan = windowEnd - windowStart;
                int candidateChars = text.length() + 1 + next.text().length();

                if (candidateChars > MAX_CHUNK_CHARS) {
                    break;
                }
                if (candidateSpan > maxMs && currentSpan >= minMs) {
                    break;
                }
                if (candidateSpan > maxMs && endIdx > startIdx) {
                    break;
                }
                endIdx++;
                windowEnd = candidateEnd;
                text.append('\n').append(next.text());
            }

            TranscriptSegment last = validSegments.get(endIdx);
            chunks.add(new TranscriptChunk(
                    chunkUid(mediaId, indexVersion, chunkNo),
                    chunkNo,
                    windowStart,
                    Math.max(windowStart, windowEnd),
                    first.seqNo(),
                    last.seqNo(),
                    GRANULARITY_SEGMENT,
                    text.toString()));
            chunkNo++;

            if (endIdx + 1 >= validSegments.size()) {
                break;
            }
            long targetNextStart = Math.max(windowStart + 1, windowEnd - overlapMs);
            int nextStartIdx = endIdx + 1;
            for (int probe = startIdx + 1; probe <= endIdx; probe++) {
                if (validSegments.get(probe).startMs() >= targetNextStart) {
                    nextStartIdx = probe;
                    break;
                }
            }
            startIdx = Math.max(startIdx + 1, nextStartIdx);
        }

        return new ChunkingResult(GRANULARITY_SEGMENT, List.copyOf(chunks));
    }

    private static boolean isCoarseTranscript(
            List<TranscriptSegment> segments,
            long durationMs,
            long maxMs) {

        if (segments.isEmpty()) {
            return true;
        }
        if (segments.size() == 1) {
            TranscriptSegment only = segments.get(0);
            if (only.startMs() == 0 && only.endMs() == 0) {
                return true;
            }
            if (only.startMs() == 0 && only.endMs() > maxMs) {
                return true;
            }
            if (only.startMs() == 0 && durationMs > maxMs && only.endMs() >= durationMs - 1000L) {
                return true;
            }
            return only.text().length() > MAX_CHUNK_CHARS;
        }
        return false;
    }

    private static List<TranscriptChunk> chunkCoarseText(
            long mediaId,
            int indexVersion,
            String fullText,
            long endMs) {

        List<TranscriptChunk> chunks = new ArrayList<>();
        int length = fullText.length();
        int offset = 0;
        int chunkNo = 0;
        while (offset < length) {
            int limit = Math.min(length, offset + COARSE_CHUNK_CHARS);
            if (limit < length) {
                int split = findNiceSplit(fullText, offset + (COARSE_CHUNK_CHARS / 2), limit);
                if (split > offset) {
                    limit = split;
                }
            }
            String piece = fullText.substring(offset, limit).trim();
            if (!piece.isEmpty()) {
                chunks.add(new TranscriptChunk(
                        chunkUid(mediaId, indexVersion, chunkNo),
                        chunkNo,
                        0L,
                        Math.max(0L, endMs),
                        0,
                        0,
                        GRANULARITY_COARSE,
                        piece));
                chunkNo++;
            }
            if (limit >= length) {
                break;
            }
            offset = Math.max(offset + 1, limit - COARSE_OVERLAP_CHARS);
        }
        return List.copyOf(chunks);
    }

    private static int findNiceSplit(String text, int minPos, int maxPos) {
        for (int i = maxPos; i > minPos; i--) {
            char ch = text.charAt(i - 1);
            if (ch == '\n' || ch == '。' || ch == '！' || ch == '？'
                    || ch == '.' || ch == '!' || ch == '?' || ch == '；' || ch == ';') {
                return i;
            }
        }
        return maxPos;
    }

    private static TranscriptSegment normalizeSegment(TranscriptSegment seg, long durationMs) {
        long start = Math.max(0L, seg.startMs());
        long end = Math.max(start, seg.endMs());
        if (durationMs > 0) {
            end = Math.min(end, durationMs);
            start = Math.min(start, end);
        }
        return new TranscriptSegment(seg.seqNo(), start, end, seg.text().trim());
    }

    public record ChunkingResult(String granularity, List<TranscriptChunk> chunks) {
    }

    public record TranscriptChunk(
            String chunkUid,
            int chunkNo,
            long startMs,
            long endMs,
            int segmentStartSeq,
            int segmentEndSeq,
            String granularity,
            String text) {
    }
}
