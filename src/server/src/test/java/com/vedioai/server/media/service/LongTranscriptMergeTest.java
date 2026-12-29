package com.vedioai.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;
import com.vedioai.server.media.service.LongTranscriptService.Window;
import org.junit.jupiter.api.Test;

class LongTranscriptMergeTest {
    @Test
    void keepsAnUtteranceWhenBothDecodersShiftItsMidpointAcrossTheCut() {
        var text = "这句讲解横跨了切点";
        var left = new Window(0, 600_000, 0, 602_000,
                new TranscriptPayload(text, "zh", List.of(new TranscriptSegment(0, 599_000, 601_000, text + "。"))));
        var right = new Window(600_000, 720_000, 598_000, 720_000,
                new TranscriptPayload(text, "zh", List.of(new TranscriptSegment(0, 700, 2_900, text),
                        new TranscriptSegment(1, 63_000, 64_000, "接着看例题。"))));
        var merged = LongTranscriptService.merge(List.of(left, right));
        assertEquals(2, merged.segments().size());
        assertEquals(text, merged.segments().getFirst().text());
        assertEquals(598_700, merged.segments().getFirst().startMs());
        assertEquals(661_000, merged.segments().getLast().startMs());
    }
}
