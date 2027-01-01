package com.vedioai.server.analysis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowFailure;
import org.junit.jupiter.api.Test;

class TencentFlashAsrTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void readsPunctuatedSentencesInMilliseconds() throws Exception {
        var response = json.readTree("""
                {"request_id":"test-request", "code":0, "audio_duration":601999,
                 "flash_result":[{"text":"先读题。然后分析题意。", "sentence_list":[
                   {"text":"先读题。", "start_time":250, "end_time":1470},
                   {"text":"然后分析题意。", "start_time":1670, "end_time":3890}
                 ]}]}
                """);
        var result = TencentFlashAsr.parse(200, response);
        assertEquals("test-request", result.providerTraceId());
        assertEquals(601999L, result.billedMs());
        assertEquals("zh", result.payload().language());
        assertEquals("先读题。\n然后分析题意。", result.payload().fullText());
        assertEquals(List.of(new TranscriptSegment(0, 250, 1470, "先读题。"),
                new TranscriptSegment(1, 1670, 3890, "然后分析题意。")), result.payload().segments());
    }

    @Test
    void rejectsSpeechWithoutTimestampsAndAcceptsSilentAudio() throws Exception {
        var untimed = json.readTree("""
                {"code":0, "flash_result":[{"text":"课程内容", "sentence_list":[{"text":"课程内容"}]}]}
                """);
        assertEquals("ASR_TIMESTAMPS_MISSING", assertThrows(WindowFailure.class, () -> TencentFlashAsr.parse(200, untimed)).code());
        assertNull(TencentFlashAsr.parse(200, json.readTree("""
                {"code":0, "flash_result":[{"text":"", "sentence_list":[]}]}
                """)).payload());
    }

    @Test
    void distinguishesFreeQuotaExhaustionFromRetryableConcurrencyAndUnknownOutcome() throws Exception {
        var quota = json.readTree("""
                {"code":4004, "request_id":"quota"}
                """);
        var exhausted = assertThrows(WindowFailure.class, () -> TencentFlashAsr.parse(200, quota));
        assertEquals("ASR_PAYMENT_REQUIRED", exhausted.code());
        assertNull(exhausted.retryAfterSeconds());
        assertEquals("quota", exhausted.providerTraceId());

        var busy = json.readTree("{\"code\":4006}");
        assertEquals(15, assertThrows(WindowFailure.class, () -> TencentFlashAsr.parse(200, busy)).retryAfterSeconds());
        var timeout = json.readTree("{\"code\":5003}");
        assertEquals("ASR_OUTCOME_UNKNOWN", assertThrows(WindowFailure.class, () -> TencentFlashAsr.parse(200, timeout)).code());
    }
}
