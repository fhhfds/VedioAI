package com.vedioai.server.study;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.media.domain.TranscriptSegment;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Shared deterministic test helpers for Phase 3A integration tests.
 */
public final class StudyTestFixtures {

    private StudyTestFixtures() {
    }

    public static long mediaInternalId(JdbcTemplate jdbcTemplate, String mediaUid) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM media WHERE media_uid = ?", Long.class, mediaUid);
        if (id == null) {
            throw new IllegalStateException("media not found: " + mediaUid);
        }
        return id;
    }

    public static void updateMediaDuration(JdbcTemplate jdbcTemplate, String mediaUid, long durationMs) {
        jdbcTemplate.update(
                "UPDATE media SET duration_ms = ? WHERE media_uid = ?", durationMs, mediaUid);
    }

    public static void seedReadyTranscript(
            JdbcTemplate jdbcTemplate,
            String ownerId,
            long mediaId,
            long durationMs,
            List<TranscriptSegment> segments) {

        StringBuilder fullText = new StringBuilder();
        for (TranscriptSegment seg : segments) {
            if (!fullText.isEmpty()) {
                fullText.append('\n');
            }
            fullText.append(seg.text());
        }
        jdbcTemplate.update("DELETE FROM media_transcript_segment WHERE media_id = ?", mediaId);
        jdbcTemplate.update("DELETE FROM media_transcript WHERE media_id = ?", mediaId);
        jdbcTemplate.update(
                """
                INSERT INTO media_transcript
                    (media_id, owner_id, asr_model, language, status, full_text,
                     segment_count, duration_ms, claim_fence_token)
                VALUES (?, ?, 'test-asr-v1', 'zh', 'READY', ?, ?, ?, 1)
                """,
                mediaId,
                ownerId,
                fullText.toString(),
                segments.size(),
                durationMs);
        for (TranscriptSegment seg : segments) {
            jdbcTemplate.update(
                    """
                    INSERT INTO media_transcript_segment (media_id, seq_no, start_ms, end_ms, text)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    mediaId,
                    seg.seqNo(),
                    seg.startMs(),
                    seg.endMs(),
                    seg.text());
        }
    }

    public static SseHttpResult postSse(
            int port,
            TestAccountClient client,
            String path,
            String body,
            Map<String, String> headers) throws Exception {

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (client.cookie() != null) {
            builder.header("Cookie", client.cookie());
        }
        if (client.csrfToken() != null) {
            builder.header("X-CSRF-TOKEN", client.csrfToken());
        }
        headers.forEach(builder::header);
        HttpResponse<String> response = httpClient.send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String accel = response.headers().firstValue("X-Accel-Buffering").orElse("");
        List<SseEvent> events = contentType.contains("text/event-stream")
                ? parseSse(response.body())
                : List.of();
        return new SseHttpResult(response.statusCode(), contentType, accel, response.body(), events);
    }

    public static List<SseEvent> parseSse(String raw) {
        List<SseEvent> events = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return events;
        }
        String normalized = raw.replace("\r\n", "\n");
        for (String block : normalized.split("\n\n")) {
            if (block.isBlank()) {
                continue;
            }
            String eventName = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring("data:".length()).trim());
                }
            }
            if (eventName != null || !data.isEmpty()) {
                events.add(new SseEvent(eventName == null ? "message" : eventName, data.toString()));
            }
        }
        return events;
    }

    /**
     * Deterministic 1024-dim character n-gram hashing embedder so real Redis Stack cosine KNN search
     * ranks semantically matching Chinese/English segments deterministically without external API calls.
     */
    public static final class DeterministicEmbeddingModel implements EmbeddingModel {

        private final int dim;
        private final AtomicLong artificialDelayMs = new AtomicLong(0);

        public DeterministicEmbeddingModel(int dim) {
            this.dim = dim;
        }

        public void setArtificialDelayMs(long delayMs) {
            this.artificialDelayMs.set(Math.max(0L, delayMs));
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
            long delay = artificialDelayMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("embedding interrupted", interrupted);
                }
            }
            List<Embedding> embeddings = new ArrayList<>(textSegments.size());
            int totalInputTokens = 0;
            for (TextSegment segment : textSegments) {
                String text = segment == null ? "" : segment.text();
                totalInputTokens += Math.max(1, text.length() / 2);
                embeddings.add(Embedding.from(vectorize(text, dim)));
            }
            return Response.from(embeddings, new TokenUsage(totalInputTokens, 0, totalInputTokens));
        }

        @Override
        public int dimension() {
            return dim;
        }

        @Override
        public String modelName() {
            return "test-bge-m3";
        }

        private static float[] vectorize(String raw, int dim) {
            float[] vec = new float[dim];
            String clean = raw == null ? "" : raw.toLowerCase().replaceAll("\\s+", "");
            if (clean.isEmpty()) {
                vec[0] = 1.0f;
                return vec;
            }
            // Add unigrams and bigrams so Chinese keyword matches score high in cosine similarity.
            for (int i = 0; i < clean.length(); i++) {
                int h1 = Math.floorMod(Character.hashCode(clean.charAt(i)) * 31 + 7, dim);
                vec[h1] += 1.0f;
                if (i + 1 < clean.length()) {
                    String bi = clean.substring(i, i + 2);
                    int h2 = Math.floorMod(bi.hashCode(), dim);
                    vec[h2] += 2.5f;
                }
                if (i + 2 < clean.length()) {
                    String tri = clean.substring(i, i + 3);
                    int h3 = Math.floorMod(tri.hashCode(), dim);
                    vec[h3] += 3.0f;
                }
            }
            double norm = 0.0;
            for (float v : vec) {
                norm += v * v;
            }
            float inv = norm > 0.0 ? (float) (1.0 / Math.sqrt(norm)) : 1.0f;
            for (int i = 0; i < dim; i++) {
                vec[i] *= inv;
            }
            return vec;
        }
    }

    public record SseEvent(String event, String data) {
    }

    public record SseHttpResult(
            int status,
            String contentType,
            String accelBuffering,
            String rawBody,
            List<SseEvent> events) {
    }
}
