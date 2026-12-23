package com.vedioai.server.analysis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;

import org.junit.jupiter.api.Test;

class AudioTranscriptionServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void parsesVerboseJsonSegmentsWithTimestamps() throws Exception {
        String json = """
                {
                  "language": "zh",
                  "text": "第一句知识点。第二句例题推导。",
                  "segments": [
                    {"id": 0, "start": 0.5, "end": 4.25, "text": " 第一句知识点。 "},
                    {"id": 1, "start": 4.25, "end": 12.8, "text": "第二句例题推导。"}
                  ]
                }
                """;

        TranscriptPayload payload = AudioTranscriptionService.parseTranscriptJson(
                json, 15_000L, objectMapper);

        assertNotNull(payload);
        assertEquals("zh", payload.language());
        assertEquals("第一句知识点。第二句例题推导。", payload.fullText());
        assertEquals(2, payload.segments().size());
        assertEquals(0, payload.segments().get(0).seqNo());
        assertEquals(500L, payload.segments().get(0).startMs());
        assertEquals(4250L, payload.segments().get(0).endMs());
        assertEquals("第一句知识点。", payload.segments().get(0).text());
        assertEquals(4250L, payload.segments().get(1).startMs());
        assertEquals(12800L, payload.segments().get(1).endMs());
    }

    @Test
    void degradesGracefullyToSingleSegmentWhenOnlyFlatTextReturned() throws Exception {
        String json = """
                {
                  "text": "这是一段没有分段时间戳的纯文本转写"
                }
                """;

        TranscriptPayload payload = AudioTranscriptionService.parseTranscriptJson(
                json, 60_000L, objectMapper);

        assertNotNull(payload);
        assertNull(payload.language());
        assertEquals("这是一段没有分段时间戳的纯文本转写", payload.fullText());
        assertEquals(1, payload.segments().size());
        assertEquals(0L, payload.segments().get(0).startMs());
        assertEquals(60_000L, payload.segments().get(0).endMs());
    }
}
