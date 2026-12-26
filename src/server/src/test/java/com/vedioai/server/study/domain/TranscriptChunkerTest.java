package com.vedioai.server.study.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import com.vedioai.server.media.domain.MediaTranscript;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.study.domain.TranscriptChunker.ChunkingResult;
import com.vedioai.server.study.domain.TranscriptChunker.TranscriptChunk;

import org.junit.jupiter.api.Test;

class TranscriptChunkerTest {

    @Test
    void aggregatesTimestampedSegmentsIntoBoundedOverlappingWindowsWithDeterministicIds() {
        List<TranscriptSegment> segments = new ArrayList<>();
        // 18 segments x 15s = 270s total
        for (int i = 0; i < 18; i++) {
            long start = i * 15_000L;
            long end = (i + 1) * 15_000L;
            segments.add(new TranscriptSegment(i, start, end, "第" + i + "段讲解内容：核心推导与示例。"));
        }
        MediaTranscript transcript = new MediaTranscript(
                42L, "usr_1", "asr-v1", "zh", "READY", "full", segments, 270_000L);

        ChunkingResult result = TranscriptChunker.chunk(42L, 2, transcript, 270_000L, 45, 90, 15);

        assertEquals(TranscriptChunker.GRANULARITY_SEGMENT, result.granularity());
        assertTrue(result.chunks().size() >= 3, "expected multiple overlapping chunks");

        for (int i = 0; i < result.chunks().size(); i++) {
            TranscriptChunk chunk = result.chunks().get(i);
            assertEquals("chk_42_2_" + i, chunk.chunkUid());
            assertEquals(i, chunk.chunkNo());
            assertEquals(TranscriptChunker.GRANULARITY_SEGMENT, chunk.granularity());
            assertTrue(chunk.endMs() - chunk.startMs() <= 90_000L,
                    "chunk span should stay within 90s: " + chunk);
            assertTrue(chunk.startMs() >= 0 && chunk.endMs() <= 270_000L);
            if (i < result.chunks().size() - 1) {
                assertTrue(chunk.endMs() - chunk.startMs() >= 45_000L,
                        "non-final chunk should meet min window 45s: " + chunk);
                TranscriptChunk next = result.chunks().get(i + 1);
                assertTrue(next.startMs() < chunk.endMs(),
                        "adjacent chunks should overlap: " + chunk + " vs " + next);
                long overlap = chunk.endMs() - next.startMs();
                assertTrue(overlap >= 15_000L && overlap <= 30_000L,
                        "overlap should be around 15s: " + overlap);
            }
        }
        assertEquals(17, result.chunks().get(result.chunks().size() - 1).segmentEndSeq());
    }

    @Test
    void handlesCoarseSingleBlockTranscriptWithoutFabricatingTimestamps() {
        String longText = "这是一段没有句级时间戳的粗粒度转写文本。".repeat(80);
        MediaTranscript singleBlock = new MediaTranscript(
                7L, "usr_1", "asr-v1", "zh", "READY",
                longText,
                List.of(new TranscriptSegment(0, 0L, 180_000L, longText)),
                180_000L);

        ChunkingResult result = TranscriptChunker.chunk(7L, 1, singleBlock, 180_000L, 45, 90, 15);

        assertEquals(TranscriptChunker.GRANULARITY_COARSE, result.granularity());
        assertTrue(result.chunks().size() >= 2);
        for (int i = 0; i < result.chunks().size(); i++) {
            TranscriptChunk chunk = result.chunks().get(i);
            assertEquals("chk_7_1_" + i, chunk.chunkUid());
            assertEquals(TranscriptChunker.GRANULARITY_COARSE, chunk.granularity());
            assertEquals(0L, chunk.startMs());
            assertEquals(180_000L, chunk.endMs());
            assertFalse(chunk.text().isBlank());
        }
    }

    @Test
    void handlesEmptySegmentsWithFullTextAsCoarseAndEmptyTranscriptAsNoChunks() {
        MediaTranscript noSegments = new MediaTranscript(
                9L, "usr_1", "asr-v1", "zh", "READY", "仅有全文的字幕", List.of(), 60_000L);
        ChunkingResult coarse = TranscriptChunker.chunk(9L, 1, noSegments, 60_000L, 45, 90, 15);
        assertEquals(TranscriptChunker.GRANULARITY_COARSE, coarse.granularity());
        assertEquals(1, coarse.chunks().size());
        assertEquals("chk_9_1_0", coarse.chunks().get(0).chunkUid());
        assertEquals(0L, coarse.chunks().get(0).startMs());
        assertEquals(60_000L, coarse.chunks().get(0).endMs());

        ChunkingResult empty = TranscriptChunker.chunk(9L, 1, null, 60_000L, 45, 90, 15);
        assertTrue(empty.chunks().isEmpty());
    }
}
