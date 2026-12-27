package com.vedioai.server.study.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.study.domain.StudyCitationVerifier.VerificationResult;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.repository.StudyIndexRepository.VerifiedChunkRow;
import com.vedioai.server.study.repository.StudyThreadRepository;
import com.vedioai.server.study.repository.StudyThreadRepository.MediaAccessState;

import org.junit.jupiter.api.Test;

class StudyCitationVerifierTest {

    private final StudyIndexRepository indexRepository = mock(StudyIndexRepository.class);
    private final StudyThreadRepository threadRepository = mock(StudyThreadRepository.class);
    private final StudyCitationVerifier verifier =
            new StudyCitationVerifier(indexRepository, threadRepository);

    @Test
    void verifiesOnlyRealInScopeActiveCitationsAndDropsHallucinatedOrStaleRefs() {
        StudyEvidenceCandidate valid = new StudyEvidenceCandidate(
                "ev_1", "chk_10_2_0", 10L, "med_1", "第一讲", 2, "tv_1", 0, 3,
                32_000L, 40_000L, "SEGMENT", "梯度下降沿着负梯度方向更新参数。");
        StudyEvidenceCandidate otherSentence = new StudyEvidenceCandidate(
                "ev_5", "chk_10_2_0", 10L, "med_1", "第一讲", 2, "tv_1", 0, 4,
                42_000L, 48_000L, "SEGMENT", "学习率控制步长。");
        StudyEvidenceCandidate staleVersion = new StudyEvidenceCandidate(
                "ev_2", "chk_11_1_0", 11L, "med_2", "第二讲", 1, "tv_1", 0, 0,
                5_000L, 25_000L, "SEGMENT", "旧版本内容");
        StudyEvidenceCandidate outOfBounds = new StudyEvidenceCandidate(
                "ev_3", "chk_12_1_0", 12L, "med_3", "第三讲", 1, "tv_1", 0, 0,
                10_000L, 999_000L, "SEGMENT", "超出视频时长");
        StudyEvidenceCandidate outOfScope = new StudyEvidenceCandidate(
                "ev_4", "chk_13_1_0", 13L, "med_4", "第四讲", 1, "tv_1", 0, 0,
                0L, 15_000L, "SEGMENT", "不在缩小范围中");
        StudyEvidenceCandidate replacedSubtitle = new StudyEvidenceCandidate(
                "ev_6", "chk_10_2_0", 10L, "med_1", "第一讲", 2, "tv_1", 0, 5,
                52_000L, 59_000L, "SEGMENT", "已经被替换的字幕");

        when(indexRepository.findVerifiedChunksByUids(eq("usr_a"), eq(100L), anyCollection()))
                .thenReturn(List.of(
                        new VerifiedChunkRow("chk_10_2_0", 10L, "med_1", "第一讲", 120_000L,
                                2, "tv_1", 0, 10_000L, 65_000L, "SEGMENT", "背景和多个句段"),
                        new VerifiedChunkRow("chk_11_1_0", 11L, "med_2", "第二讲", 120_000L,
                                2, "tv_1", 0, 5_000L, 25_000L, "SEGMENT", "新版本已切换"),
                        new VerifiedChunkRow("chk_12_1_0", 12L, "med_3", "第三讲", 60_000L,
                                1, "tv_1", 0, 10_000L, 999_000L, "SEGMENT", "超出视频时长")));
        when(indexRepository.findVerifiedSubtitles(eq("usr_a"), eq(100L), anyCollection()))
                .thenReturn(Map.of(
                        "chk_10_2_0", List.of(new TranscriptSegment(3, 32_000L, 40_000L, valid.text()),
                                new TranscriptSegment(4, 42_000L, 48_000L, otherSentence.text()),
                                new TranscriptSegment(5, 52_000L, 59_000L, "后来更新的字幕")),
                        "chk_11_1_0", List.of(new TranscriptSegment(0, 5_000L, 25_000L, staleVersion.text())),
                        "chk_12_1_0", List.of(new TranscriptSegment(0, 10_000L, 999_000L, outOfBounds.text()))));

        String answer = "根据[ev_1]和[ev_5]，并参考[ev_2]、[ev_3]、[ev_4]、[ev_6]、[ev_99]与重复的[ev_1]。";
        VerificationResult result = verifier.verifyForPersistence(
                "usr_a",
                100L,
                answer,
                Map.of("ev_1", valid, "ev_2", staleVersion, "ev_3", outOfBounds, "ev_4", outOfScope,
                        "ev_5", otherSentence, "ev_6", replacedSubtitle),
                Set.of("med_1", "med_2", "med_3"));

        assertEquals("VERIFIED", result.evidenceStatus());
        assertEquals(2, result.citations().size());
        CitationView citation = result.citations().get(0);
        assertEquals("ev_1", citation.citationId());
        assertEquals("chk_10_2_0", citation.chunkUid());
        assertEquals("med_1", citation.mediaId());
        assertEquals(32_000L, citation.startMs());
        assertEquals(40_000L, citation.endMs());
        assertEquals(3, citation.segmentSeq());
        assertEquals(valid.text(), citation.quote());
        assertEquals(42_000L, result.citations().get(1).startMs());
        assertTrue(citation.clickable());
        assertNull(citation.unavailableReason());
    }

    @Test
    void marksInsufficientWhenNoValidEvidenceIsCited() {
        VerificationResult result = verifier.verifyForPersistence(
                "usr_a", 100L, "当前课程视频未提及此主题。", Map.of(), Set.of("med_1"));
        assertEquals("INSUFFICIENT", result.evidenceStatus());
        assertTrue(result.citations().isEmpty());
    }

    @Test
    void keepsAnExplicitlyCoarseSourceWithoutClaimingAnExactSubtitle() {
        StudyEvidenceCandidate coarse = new StudyEvidenceCandidate(
                "ev_1", "chk_10_1_0", 10L, "med_1", "第一讲", 1, "tv_1", 0, null,
                0L, 120_000L, "COARSE", "只有整段转写。");
        when(indexRepository.findVerifiedChunksByUids(eq("usr_a"), eq(100L), anyCollection()))
                .thenReturn(List.of(new VerifiedChunkRow("chk_10_1_0", 10L, "med_1", "第一讲", 120_000L,
                        1, "tv_1", 0, 0L, 120_000L, "COARSE", "只有整段转写。")));

        CitationView citation = verifier.verifyForPersistence("usr_a", 100L, "参考[ev_1]。",
                Map.of("ev_1", coarse), Set.of("med_1")).citations().getFirst();
        assertEquals("COARSE", citation.granularity());
        assertEquals(0L, citation.startMs());
        assertNull(citation.segmentSeq());
    }

    @Test
    void refreshesHistoricalClickabilityForRemovedDeletedAndNotReadySources() {
        List<CitationView> stored = List.of(
                sample("ev_1", "med_ok"),
                sample("ev_2", "med_removed"),
                sample("ev_3", "med_deleted"),
                sample("ev_4", "med_pending"));
        when(threadRepository.findMediaAccessStates(eq("usr_a"), eq(100L), anyCollection()))
                .thenReturn(Map.of(
                        "med_ok", new MediaAccessState("READY", true),
                        "med_removed", new MediaAccessState("READY", false),
                        "med_deleted", new MediaAccessState("DELETED", true),
                        "med_pending", new MediaAccessState("PROBE_PENDING", true)));

        List<CitationView> refreshed = verifier.refreshClickability("usr_a", 100L, stored);

        assertEquals(4, refreshed.size());
        assertTrue(refreshed.get(0).clickable());
        assertNull(refreshed.get(0).unavailableReason());
        assertEquals("CHUNK", refreshed.get(0).granularity());

        assertFalse(refreshed.get(1).clickable());
        assertEquals("REMOVED_FROM_WORKSPACE", refreshed.get(1).unavailableReason());
        assertEquals("标题-med_removed", refreshed.get(1).mediaTitle());

        assertFalse(refreshed.get(2).clickable());
        assertEquals("MEDIA_DELETED", refreshed.get(2).unavailableReason());

        assertFalse(refreshed.get(3).clickable());
        assertEquals("MEDIA_NOT_READY", refreshed.get(3).unavailableReason());
    }

    private static CitationView sample(String evId, String mediaId) {
        return new CitationView(
                evId, "chk_" + mediaId, mediaId, "标题-" + mediaId, 1, "tv_1",
                1000L, 5000L, "原文摘录", "TRANSCRIPT", "SEGMENT", null, true, null);
    }
}
