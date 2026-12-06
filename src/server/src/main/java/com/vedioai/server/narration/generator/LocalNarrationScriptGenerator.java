package com.vedioai.server.narration.generator;

import java.util.ArrayList;
import java.util.List;

import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.domain.NarrationScriptInput;
import com.vedioai.server.narration.domain.NarrationSegment;

/**
 * Deterministic fallback used when no text-model key is configured.
 * It only groups the existing transcript; it does not invent commentary.
 */
public class LocalNarrationScriptGenerator implements NarrationScriptGenerator {

    private final NarrationProperties properties;

    public LocalNarrationScriptGenerator(NarrationProperties properties) {
        this.properties = properties;
    }

    @Override
    public List<NarrationSegment> generate(NarrationScriptInput input) {
        String transcript = input.transcript() == null ? "" : input.transcript().trim();
        if (transcript.isEmpty()) {
            throw new IllegalStateException("没有可用的字幕");
        }
        List<String> sentences = splitSentences(transcript);
        int targetSegments = Math.min(
                properties.getMaxSegments(),
                Math.max(1, (int) Math.ceil(transcript.length() / 80.0)));
        List<String> chunks = groupSentences(sentences, targetSegments);
        long durationMs = input.durationMs() > 0 ? input.durationMs() : 60_000;
        long totalChars = chunks.stream().mapToLong(String::length).sum();

        List<NarrationSegment> segments = new ArrayList<>(chunks.size());
        long consumedChars = 0;
        for (int i = 0; i < chunks.size(); i++) {
            String text = chunks.get(i);
            long startMs = totalChars == 0
                    ? durationMs * i / chunks.size()
                    : durationMs * consumedChars / totalChars;
            consumedChars += text.length();
            long endMs = totalChars == 0
                    ? durationMs * (i + 1) / chunks.size()
                    : durationMs * consumedChars / totalChars;
            if (endMs <= startMs) {
                endMs = Math.min(durationMs, startMs + 500);
            }
            segments.add(new NarrationSegment("", startMs, endMs, text));
        }
        return segments;
    }

    @Override
    public String source() {
        return "TRANSCRIPT";
    }

    @Override
    public String note() {
        return "未配置 AI Key，已按现有字幕自动分段";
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

    private static List<String> groupSentences(List<String> sentences, int target) {
        if (sentences.size() <= target) {
            return sentences;
        }
        long total = sentences.stream().mapToLong(String::length).sum();
        long targetChars = Math.max(1, total / target);
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            if (current.length() > 0
                    && current.length() + sentence.length() > targetChars
                    && chunks.size() < target - 1) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            current.append(sentence);
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }
}