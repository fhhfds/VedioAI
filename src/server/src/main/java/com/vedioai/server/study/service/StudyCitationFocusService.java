package com.vedioai.server.study.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowFailure;
import com.vedioai.server.study.domain.StudyEvidenceCandidate;
import com.vedioai.server.study.dto.StudyDtos.CitationFocus;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.repository.StudyIndexRepository;
import com.vedioai.server.study.service.ModelGovernanceService.UsageReservation;

import org.springframework.stereotype.Service;

@Service
public class StudyCitationFocusService {
    private static final Pattern QUOTED_EVIDENCE = Pattern.compile("[「“\"]([^「」“”\"\\r\\n]{4,100})[」”\"]\\h*\\[(ev_\\d+)]");
    private static final Pattern NON_SPOKEN = Pattern.compile("[^\\p{L}\\p{N}]");
    private static final long CLIP_MS = 5_200;
    private static final int MAX_FOCUSES = 4;
    private static final int MAX_PROBES = 5;
    private static final ExecutorService PROBES = Executors.newVirtualThreadPerTaskExecutor();

    private final StudyIndexRepository indexes;
    private final AsrTranscriptionPort asr;
    private final ModelGovernanceService governance;

    public StudyCitationFocusService(StudyIndexRepository indexes, AsrTranscriptionPort asr, ModelGovernanceService governance) {
        this.indexes = indexes;
        this.asr = asr;
        this.governance = governance;
    }

    public List<CitationView> refine(String owner, long workspace, String turnUid, String answer,
            List<CitationView> citations, Map<String, StudyEvidenceCandidate> candidates, long turnDeadlineNanos,
            BooleanSupplier cancelled, String traceId) {
        List<CitationView> updated = new ArrayList<>(citations);
        Map<String, List<String>> quotations = new HashMap<>();
        var matcher = QUOTED_EVIDENCE.matcher(answer);
        while (matcher.find()) {
            quotations.computeIfAbsent(matcher.group(2), ignored -> new ArrayList<>()).add(matcher.group(1).strip());
        }

        List<Target> targets = new ArrayList<>();
        Map<String, Integer> mediaRanks = new HashMap<>();
        for (int index = 0; index < citations.size(); index++) {
            CitationView citation = citations.get(index);
            StudyEvidenceCandidate candidate = candidates.get(citation.citationId());
            if (candidate == null || citation.segmentSeq() == null) continue;
            String source = normalized(candidate.text());
            List<Anchor> anchors = new ArrayList<>();
            for (String quote : quotations.getOrDefault(citation.citationId(), List.of()).stream().distinct().toList()) {
                String phrase = normalized(quote);
                int offset = source.indexOf(phrase);
                if (phrase.length() < 6 || offset < 0 || offset != source.lastIndexOf(phrase)) continue;
                if (offset == 0) {
                    if (updated.get(index).focus() == null) {
                        updated.set(index, citation.withFocus(new CitationFocus(citation.startMs(), quote)));
                    }
                } else if (citation.endMs() - citation.startMs() > 2_000) {
                    anchors.add(new Anchor(phrase, quote, offset));
                }
            }
            if (!anchors.isEmpty()) {
                int rank = mediaRanks.merge(citation.mediaId(), 1, Integer::sum);
                targets.add(new Target(index, citation, source, List.copyOf(anchors), rank));
            }
        }

        if (targets.isEmpty() || !asr.isEnabled()) return updated;
        targets.sort(Comparator.comparingInt(Target::mediaRank));
        long deadline = Math.min(turnDeadlineNanos - TimeUnit.MILLISECONDS.toNanos(300),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(22));
        for (Target target : targets.stream().limit(MAX_FOCUSES).toList()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || cancelled.getAsBoolean()) break;
            var gate = new ProbeGate();
            var future = PROBES.submit(() -> locateForTurn(owner, workspace, turnUid, target, gate, cancelled, traceId));
            try {
                CitationFocus focus = future.get(Math.min(remaining, TimeUnit.SECONDS.toNanos(10)), TimeUnit.NANOSECONDS);
                if (focus != null) {
                    updated.set(target.index(), target.citation().withFocus(focus));
                }
            } catch (TimeoutException timeout) {
                future.cancel(true);
            } catch (InterruptedException interrupted) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException unavailable) {
                // Keep the original verified subtitle when audio or capacity is unavailable.
            } finally {
                UsageReservation outstanding = gate.close();
                if (outstanding != null) settleFailure(outstanding, "ASR_OUTCOME_UNKNOWN");
            }
        }
        return updated;
    }

    private CitationFocus locateForTurn(String owner, long workspace, String turnUid, Target target, ProbeGate gate,
            BooleanSupplier cancelled, String traceId) {
        CitationView citation = target.citation();
        String objectKey = audioKey(owner, workspace, citation);
        if (objectKey == null) return null;
        for (Anchor anchor : target.anchors().stream().limit(2).toList()) {
            Long startMs = locate(citation.startMs(), citation.endMs(), target.source(), anchor.phrase(), anchor.offset(),
                    clip -> probe(owner, workspace, turnUid, citation, objectKey, clip, gate, cancelled, traceId));
            if (startMs != null && objectKey.equals(audioKey(owner, workspace, citation))) {
                return new CitationFocus(startMs, anchor.quote());
            }
        }
        return null;
    }

    private String audioKey(String owner, long workspace, CitationView citation) {
        return indexes.findCitationAudioKey(owner, workspace, citation.chunkUid(), citation.indexVersion(), citation.transcriptVersion())
                .orElse(null);
    }

    private List<TranscriptSegment> probe(String owner, long workspace, String turnUid, CitationView citation, String objectKey,
            long start, ProbeGate gate, BooleanSupplier cancelled, String traceId) {
        var usage = new AtomicReference<UsageReservation>();
        try {
            var result = asr.transcribeWindow(objectKey, start, Math.min(CLIP_MS, citation.endMs() - start),
                    UUID.randomUUID().toString(), () -> {
                        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()
                                || !objectKey.equals(audioKey(owner, workspace, citation))) {
                            throw new WindowFailure("ASR_SOURCE_CHANGED", null, null);
                        }
                        usage.set(gate.reserve(() -> governance.reserveAsr(owner, "STUDY_TURN", turnUid,
                                asr.providerName(), asr.modelName(), 128, traceId)));
                    });
            var payload = result.payload();
            int estimated = ModelGovernanceService.estimateTokens(payload == null ? "" : payload.fullText());
            governance.settleSucceeded(usage.get(), estimated, 0, estimated, "ESTIMATED");
            gate.settled(usage.get());
            return payload == null ? List.of() : payload.segments();
        } catch (WindowFailure failure) {
            settleFailure(usage.get(), failure.code());
            gate.settled(usage.get());
            throw failure;
        } catch (RuntimeException failure) {
            settleFailure(usage.get(), "ASR_OUTCOME_UNKNOWN");
            gate.settled(usage.get());
            throw failure;
        }
    }

    private void settleFailure(UsageReservation usage, String code) {
        boolean interrupted = Thread.interrupted();
        try {
            if ("ASR_OUTCOME_UNKNOWN".equals(code)) governance.settleUnknown(usage, code);
            else governance.settleFailed(usage, code);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static Long locate(long start, long end, String source, String phrase, int offset,
            LongFunction<List<TranscriptSegment>> recognize) {
        String prefix = phrase.substring(0, Math.min(9, phrase.length()));
        if (source.indexOf(prefix) != offset || source.lastIndexOf(prefix) != offset) return null;
        // Text proportions only choose where to extract audio. The result always uses a returned timestamp.
        long estimated = start + (end - start) * offset / source.length();
        long clip = Math.max(start, Math.min(estimated - 1_400, end - 1_500));
        long earliest = start;
        long latest = end - 1_200;
        for (int attempt = 0; attempt < MAX_PROBES && earliest <= latest; attempt++) {
            long clipDuration = Math.min(CLIP_MS, end - clip);
            List<TranscriptSegment> segments = recognize.apply(clip).stream()
                    .filter(segment -> segment.startMs() >= 0 && segment.endMs() > segment.startMs()
                            && segment.startMs() < clipDuration && segment.endMs() <= clipDuration + 300)
                    .toList();
            ProbeMatch match = matchPrefix(segments, prefix);
            long next;
            if (match != null) {
                if (match.leading() <= 2) return clip + match.segment().startMs();
                earliest = clip + 220;
                long guess = clip + match.segment().startMs()
                        + (match.segment().endMs() - match.segment().startMs()) * match.leading() / match.textLength();
                next = guess - 180;
            } else {
                int firstOffset = firstSourceOffset(segments, source);
                if (firstOffset >= offset || (firstOffset < 0 && clip >= estimated)) {
                    latest = clip - 220;
                    next = clip - 1_200;
                } else {
                    earliest = clip + 220;
                    next = clip + 2_200;
                }
            }
            clip = Math.max(earliest, Math.min(next, latest));
        }
        return null;
    }

    private static ProbeMatch matchPrefix(List<TranscriptSegment> segments, String prefix) {
        for (int index = 0; index < segments.size(); index++) {
            TranscriptSegment segment = segments.get(index);
            String text = normalized(segment.text());
            String linked = text;
            if (index + 1 < segments.size() && segments.get(index + 1).startMs() - segment.endMs() <= 500) {
                linked += normalized(segments.get(index + 1).text());
            }
            int exact = linked.indexOf(prefix);
            if (exact >= 0 && exact < text.length()) return new ProbeMatch(segment, exact, text.length());
        }
        return null;
    }

    private static int firstSourceOffset(List<TranscriptSegment> segments, String source) {
        for (var segment : segments) {
            String spoken = normalized(segment.text());
            for (int offset = 0; offset + 6 <= spoken.length(); offset++) {
                String words = spoken.substring(offset, offset + 6);
                int match = source.indexOf(words);
                if (match >= 0 && match == source.lastIndexOf(words)) return match - offset;
            }
        }
        return -1;
    }

    static String normalized(String text) {
        return NON_SPOKEN.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT))
                .replaceAll("").replace('零', '0').replace('〇', '0').replace('一', '1').replace('二', '2')
                .replace('三', '3').replace('四', '4').replace('五', '5').replace('六', '6')
                .replace('七', '7').replace('八', '8').replace('九', '9');
    }

    private record Anchor(String phrase, String quote, int offset) { }

    private record Target(int index, CitationView citation, String source, List<Anchor> anchors, int mediaRank) { }

    private record ProbeMatch(TranscriptSegment segment, int leading, int textLength) { }

    private static final class ProbeGate {
        private boolean closed;
        private UsageReservation outstanding;

        synchronized UsageReservation reserve(Supplier<UsageReservation> reserve) {
            if (closed || Thread.currentThread().isInterrupted()) {
                throw new WindowFailure("ASR_FOCUS_CANCELLED", null, null);
            }
            outstanding = reserve.get();
            return outstanding;
        }

        synchronized void settled(UsageReservation reservation) {
            if (outstanding == reservation) outstanding = null;
        }

        synchronized UsageReservation close() {
            closed = true;
            return outstanding;
        }
    }
}
