package com.vedioai.server.study.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.repository.StudyIndexRepository.VerifiedChunkRow;
import com.vedioai.server.study.repository.StudyThreadRepository;
import com.vedioai.server.study.repository.StudyThreadRepository.MediaAccessState;

import org.springframework.stereotype.Component;

/**
 * Parses model-cited [ev_N] markers, re-verifies every candidate against MySQL membership,
 * READY status, active index version, and media duration bounds before persistence, and
 * re-evaluates clickability on historical reads.
 */
@Component
public class StudyCitationVerifier {

    private static final Pattern EVIDENCE_REF = Pattern.compile("\\[(ev_\\d+)]");
    private static final int MAX_QUOTE_CHARS = 240;

    private final StudyIndexRepository indexRepository;
    private final StudyThreadRepository threadRepository;

    public StudyCitationVerifier(
            StudyIndexRepository indexRepository,
            StudyThreadRepository threadRepository) {

        this.indexRepository = indexRepository;
        this.threadRepository = threadRepository;
    }

    public List<String> extractEvidenceIds(String answerText) {
        if (answerText == null || answerText.isBlank()) {
            return List.of();
        }
        Set<String> ordered = new LinkedHashSet<>();
        Matcher matcher = EVIDENCE_REF.matcher(answerText);
        while (matcher.find()) {
            ordered.add(matcher.group(1));
        }
        return List.copyOf(ordered);
    }

    public VerificationResult verifyForPersistence(
            String ownerId,
            long workspaceId,
            String answerText,
            Map<String, StudyEvidenceCandidate> candidates,
            Set<String> allowedMediaUids) {

        List<String> referencedIds = extractEvidenceIds(answerText);
        if (referencedIds.isEmpty() || candidates == null || candidates.isEmpty()) {
            return new VerificationResult("INSUFFICIENT", List.of());
        }

        List<StudyEvidenceCandidate> matchedCandidates = new ArrayList<>();
        Set<String> chunkUids = new LinkedHashSet<>();
        for (String evId : referencedIds) {
            StudyEvidenceCandidate candidate = candidates.get(evId);
            if (candidate == null) {
                continue;
            }
            if (allowedMediaUids != null && !allowedMediaUids.isEmpty()
                    && !allowedMediaUids.contains(candidate.mediaUid())) {
                continue;
            }
            matchedCandidates.add(candidate);
            chunkUids.add(candidate.chunkUid());
        }
        if (matchedCandidates.isEmpty()) {
            return new VerificationResult("INSUFFICIENT", List.of());
        }

        Map<String, VerifiedChunkRow> liveByUid = new LinkedHashMap<>();
        for (VerifiedChunkRow row : indexRepository.findVerifiedChunksByUids(
                ownerId, workspaceId, chunkUids)) {
            liveByUid.put(row.chunkUid(), row);
        }

        List<CitationView> verified = new ArrayList<>();
        Set<String> seenChunks = new LinkedHashSet<>();
        for (StudyEvidenceCandidate candidate : matchedCandidates) {
            VerifiedChunkRow live = liveByUid.get(candidate.chunkUid());
            if (live == null) {
                continue;
            }
            if (live.indexVersion() != candidate.indexVersion()) {
                continue;
            }
            if (!Objects.equals(live.transcriptVersion(), candidate.transcriptVersion())) {
                continue;
            }
            if (!validTimeBounds(live.startMs(), live.endMs(), live.durationMs())) {
                continue;
            }
            if (!seenChunks.add(live.chunkUid())) {
                continue;
            }
            verified.add(new CitationView(
                    candidate.evidenceId(),
                    live.chunkUid(),
                    live.mediaUid(),
                    live.displayName(),
                    live.indexVersion(),
                    live.transcriptVersion(),
                    live.startMs(),
                    live.endMs(),
                    excerpt(live.chunkText()),
                    "TRANSCRIPT",
                    live.granularity(),
                    true,
                    null));
        }

        String evidenceStatus = verified.isEmpty() ? "INSUFFICIENT" : "VERIFIED";
        return new VerificationResult(evidenceStatus, List.copyOf(verified));
    }

    public List<CitationView> refreshClickability(
            String ownerId,
            long workspaceId,
            List<CitationView> storedCitations) {

        if (storedCitations == null || storedCitations.isEmpty()) {
            return List.of();
        }
        Set<String> mediaUids = new LinkedHashSet<>();
        for (CitationView citation : storedCitations) {
            if (citation != null && citation.mediaId() != null) {
                mediaUids.add(citation.mediaId());
            }
        }
        Map<String, MediaAccessState> states = threadRepository.findMediaAccessStates(
                ownerId, workspaceId, mediaUids);

        List<CitationView> refreshed = new ArrayList<>(storedCitations.size());
        for (CitationView c : storedCitations) {
            if (c == null) {
                continue;
            }
            MediaAccessState state = states.get(c.mediaId());
            boolean clickable;
            String reason;
            if (state == null || state.status() == null || "DELETED".equals(state.status())) {
                clickable = false;
                reason = "MEDIA_DELETED";
            } else if (!state.inWorkspace()) {
                clickable = false;
                reason = "REMOVED_FROM_WORKSPACE";
            } else if (!"READY".equals(state.status())) {
                clickable = false;
                reason = "MEDIA_NOT_READY";
            } else {
                clickable = true;
                reason = null;
            }
            refreshed.add(new CitationView(
                    c.citationId(),
                    c.chunkUid(),
                    c.mediaId(),
                    c.mediaTitle(),
                    c.indexVersion(),
                    c.transcriptVersion(),
                    c.startMs(),
                    c.endMs(),
                    c.quote(),
                    c.sourceType(),
                    c.granularity(),
                    clickable,
                    reason));
        }
        return List.copyOf(refreshed);
    }

    private static boolean validTimeBounds(long startMs, long endMs, long durationMs) {
        if (startMs < 0 || endMs < startMs) {
            return false;
        }
        return durationMs <= 0 || endMs <= durationMs;
    }

    private static String excerpt(String text) {
        if (text == null) {
            return "";
        }
        String collapsed = text.replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= MAX_QUOTE_CHARS) {
            return collapsed;
        }
        return collapsed.substring(0, MAX_QUOTE_CHARS - 1) + "…";
    }

    public record VerificationResult(String evidenceStatus, List<CitationView> citations) {
    }
}
