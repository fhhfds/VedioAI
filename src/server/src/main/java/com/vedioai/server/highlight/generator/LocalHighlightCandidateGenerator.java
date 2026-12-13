package com.vedioai.server.highlight.generator;

import java.util.ArrayList;
import java.util.List;

import com.vedioai.server.highlight.domain.HighlightCandidate;
import com.vedioai.server.highlight.domain.HighlightCandidateInput;

/**
 * Deterministic fallback when no text-model key is configured.
 * It selects real transcript windows and never invents content.
 */
public class LocalHighlightCandidateGenerator implements HighlightCandidateGenerator {

    @Override
    public List<HighlightCandidate> generate(HighlightCandidateInput input) {
        String transcript = input.transcript() == null ? "" : input.transcript().trim();
        if (transcript.isEmpty()) {
            throw new IllegalStateException("没有可用的字幕");
        }
        List<String> sentences = splitSentences(transcript);
        int count = Math.min(input.requestedCount(), sentences.size());
        if (count <= 0) {
            throw new IllegalStateException("没有足够字幕生成候选");
        }
        long durationMs = input.durationMs() > 0 ? input.durationMs() : 60_000;
        long totalChars = sentences.stream().mapToLong(String::length).sum();
        long targetChars = Math.max(1, totalChars / count);

        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            if (current.length() > 0
                    && current.length() + sentence.length() > targetChars
                    && chunks.size() < count - 1) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            current.append(sentence);
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }

        List<HighlightCandidate> candidates = new ArrayList<>();
        long consumed = 0;
        for (String chunk : chunks) {
            long startMs = totalChars == 0 ? 0 : durationMs * consumed / totalChars;
            consumed += chunk.length();
            long endMs = totalChars == 0 ? durationMs : durationMs * consumed / totalChars;
            if (endMs <= startMs) {
                endMs = Math.min(durationMs, startMs + 1000);
            }
            if (endMs <= startMs) {
                continue;
            }
            String title = chunk.length() > 24 ? chunk.substring(0, 24) : chunk;
            String reason = chunk.length() > 200 ? chunk.substring(0, 200) : chunk;
            candidates.add(new HighlightCandidate(
                    "",
                    startMs,
                    endMs,
                    title,
                    reason,
                    List.of()));
        }
        return candidates;
    }

    @Override
    public String source() {
        return "TRANSCRIPT";
    }

    private static List<String> splitSentences(String text) {
        List<String> sentences = new ArrayList<>();
        for (String sentence : text.split("(?<=[。！？!?\\n])")) {
            String trimmed = sentence.trim();
            if (!trimmed.isEmpty()) {
                sentences.add(trimmed);
            }
        }
        if (sentences.isEmpty()) {
            sentences.add(text);
        }
        return sentences;
    }
}