package com.vedioai.server.study.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.study.domain.StudyEvidenceCandidate;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.repository.StudyIndexRepository;
import org.junit.jupiter.api.Test;

class StudyCitationFocusServiceTest {
    private static final String CAPTION = "现在回到刚才的例子，先找到段落的话题，C 和 D 都没有提到价格，当然就要排除。";
    private static final String PHRASE = "C 和 D 都没有提到价格";

    @Test
    void followsTheTimestampOfTheReconfirmedPhrase() {
        String source = StudyCitationFocusService.normalized(CAPTION);
        String phrase = StudyCitationFocusService.normalized(PHRASE);
        List<Long> probes = new ArrayList<>();
        Long location = StudyCitationFocusService.locate(10_000, 29_000, source, phrase, source.indexOf(phrase), clip -> {
            probes.add(clip);
            if (probes.size() == 1) {
                return List.of(new TranscriptSegment(0, 0, 4_800, "先找到段落的话题，" + PHRASE));
            }
            return List.of(new TranscriptSegment(0, 370, 4_700, PHRASE + "，当然就要排除。"));
        });
        assertEquals(2, probes.size());
        assertEquals(probes.getLast() + 370, location);
    }

    @Test
    void doesNotUseAnUnconfirmedTime() {
        String source = StudyCitationFocusService.normalized(CAPTION);
        String phrase = StudyCitationFocusService.normalized(PHRASE);
        assertNull(StudyCitationFocusService.locate(10_000, 29_000, source, phrase, source.indexOf(phrase),
                clip -> List.of(new TranscriptSegment(0, 0, 0, PHRASE))));
    }

    @Test
    void doesNotReopenAudioWhenTheCitationIsNoLongerAuthorized() {
        var indexes = mock(StudyIndexRepository.class);
        var asr = mock(AsrTranscriptionPort.class);
        var refiner = new StudyCitationFocusService(indexes, asr, mock(ModelGovernanceService.class));
        var candidate = new StudyEvidenceCandidate("ev_1", "chk_1", 5, "med_1", "课", 1, "tv_1", 1, 3,
                10_000, 29_000, "SEGMENT", CAPTION);
        var citation = new CitationView("ev_1", "chk_1", "med_1", "课", 1, "tv_1", 10_000, 29_000, CAPTION,
                "TRANSCRIPT", "SEGMENT", 3, true, null);
        when(asr.isEnabled()).thenReturn(true);
        when(indexes.findCitationAudioKey("usr_1", 7, "chk_1", 1, "tv_1")).thenReturn(Optional.empty());

        var focused = refiner.refine("usr_1", 7, "turn_1", "「" + PHRASE + "」[ev_1]。", List.of(citation),
                Map.of("ev_1", candidate), System.nanoTime() + TimeUnit.SECONDS.toNanos(3), () -> false, "trace_1");

        assertEquals(List.of(citation), focused);
        verify(indexes).findCitationAudioKey("usr_1", 7, "chk_1", 1, "tv_1");
        verify(asr).isEnabled();
        verifyNoMoreInteractions(asr);
    }

    @Test
    void timeoutReleasesTheProviderSlotEvenIfTheWorkerCannotRecordItsOutcome() {
        var indexes = mock(StudyIndexRepository.class);
        var asr = mock(AsrTranscriptionPort.class);
        var governance = mock(ModelGovernanceService.class);
        var refiner = new StudyCitationFocusService(indexes, asr, governance);
        var candidate = new StudyEvidenceCandidate("ev_1", "chk_1", 5, "med_1", "课", 1, "tv_1", 1, 3,
                10_000, 29_000, "SEGMENT", CAPTION);
        var citation = new CitationView("ev_1", "chk_1", "med_1", "课", 1, "tv_1", 10_000, 29_000, CAPTION,
                "TRANSCRIPT", "SEGMENT", 3, true, null);
        var usage = new ModelGovernanceService.UsageReservation("call_1", 128, 0);
        when(asr.isEnabled()).thenReturn(true);
        when(asr.modelName()).thenReturn("test-model");
        when(asr.providerName()).thenReturn("siliconflow");
        when(indexes.findCitationAudioKey("usr_1", 7, "chk_1", 1, "tv_1")).thenReturn(Optional.of("object_1"));
        when(governance.reserveAsr("usr_1", "STUDY_TURN", "turn_1", "siliconflow", "test-model", 128, "trace_1"))
                .thenReturn(usage);
        when(asr.transcribeWindow(anyString(), anyLong(), anyLong(), anyString(), any(Runnable.class))).thenAnswer(call -> {
            call.<Runnable>getArgument(4).run();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException interrupted) {
                throw new AssertionError("simulated worker exiting without settlement");
            }
            return null;
        });

        var focused = refiner.refine("usr_1", 7, "turn_1", "「" + PHRASE + "」[ev_1]。", List.of(citation),
                Map.of("ev_1", candidate), System.nanoTime() + TimeUnit.SECONDS.toNanos(2), () -> false, "trace_1");

        assertEquals(List.of(citation), focused);
        verify(governance).settleUnknown(usage, "ASR_OUTCOME_UNKNOWN");
    }
}
