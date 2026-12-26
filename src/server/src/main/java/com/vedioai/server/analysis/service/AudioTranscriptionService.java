package com.vedioai.server.analysis.service;

import com.vedioai.server.common.http.ModelRateLimitException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.provider.AnalysisProviderException;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.common.media.ProcessRunner;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort;
import com.vedioai.server.media.storage.FileStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AudioTranscriptionService implements AsrTranscriptionPort {

    private static final Logger log = LoggerFactory.getLogger(AudioTranscriptionService.class);

    private final AnalysisProperties properties;
    private final FileStore fileStore;
    private final ObjectMapper objectMapper;
    private final ExternalHttpClient httpClient;
    private final ProcessRunner processRunner;

    public AudioTranscriptionService(
            AnalysisProperties properties,
            FileStore fileStore,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient,
            ProcessRunner processRunner) {

        this.properties = properties;
        this.fileStore = fileStore;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.processRunner = processRunner;
    }

    @Override
    public boolean isEnabled() {
        return properties.isAsrEnabled()
                && properties.getApiKey() != null
                && !properties.getApiKey().isBlank();
    }

    @Override
    public String modelName() {
        return properties.getAsrModel();
    }

    public String transcribe(String objectKey) {
        TranscriptPayload payload = transcribeDetailed(objectKey, null);
        return payload == null ? null : payload.fullText();
    }

    @Override
    public TranscriptPayload transcribeDetailed(String objectKey, Long durationMs) {
        if (!isEnabled()) {
            return null;
        }

        Path audio = null;
        try {
            audio = Files.createTempFile("vedioai-asr-", ".mp3");
            ProcessRunner.ProcessResult result = processRunner.runMedia(
                    "ffmpeg-asr-extract",
                    List.of(
                            "ffmpeg", "-y",
                            "-i", fileStore.readableSource(objectKey),
                            "-vn", "-ac", "1", "-ar", "16000", "-b:a", "64k",
                            "-f", "mp3",
                            audio.toString()),
                    Duration.ofMinutes(10));
            if (!result.succeeded()) {
                throw new AnalysisProviderException("ASR 音频提取失败");
            }
            return request(audio, durationMs);
        } catch (IOException exception) {
            throw new AnalysisProviderException("ASR 音频处理失败", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AnalysisProviderException("ASR 音频处理被中断", exception);
        } finally {
            if (audio != null) {
                try {
                    Files.deleteIfExists(audio);
                } catch (IOException ignored) {
                    // Temporary ASR audio is best-effort cleanup.
                }
            }
        }
    }

    private TranscriptPayload request(Path audio, Long durationMs) throws IOException {
        HttpResponse<String> response = sendAsrRequest(audio, true);
        if (response.statusCode() == 400 || response.statusCode() == 422) {
            log.info("asr_verbose_json_rejected status={} falling_back_to_plain_json",
                    response.statusCode());
            response = sendAsrRequest(audio, false);
        }
        ModelRateLimitException.check(response.statusCode());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AnalysisProviderException("ASR 服务返回 HTTP " + response.statusCode());
        }
        return parseTranscriptJson(response.body(), durationMs, objectMapper);
    }

    private HttpResponse<String> sendAsrRequest(Path audio, boolean requestVerboseSegments)
            throws IOException {

        String boundary = "----VedioAI" + UUID.randomUUID();
        ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        writeField(prefix, boundary, "model", properties.getAsrModel());
        if (requestVerboseSegments) {
            writeField(prefix, boundary, "response_format", "verbose_json");
            writeField(prefix, boundary, "timestamp_granularities[]", "segment");
        }
        write(prefix, "--" + boundary + "\r\n");
        write(prefix, "Content-Disposition: form-data; name=\"file\"; filename=\"audio.mp3\"\r\n");
        write(prefix, "Content-Type: audio/mpeg\r\n\r\n");
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(prefix.toByteArray()),
                HttpRequest.BodyPublishers.ofFile(audio),
                HttpRequest.BodyPublishers.ofByteArray(suffix));
        HttpRequest request = HttpRequest.newBuilder(URI.create(properties.getAsrUrl()))
                .timeout(properties.getTimeout().multipliedBy(3))
                .header("Authorization", "Bearer " + properties.getApiKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(body)
                .build();
        try {
            return httpClient.send("asr", request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AnalysisProviderException("ASR 请求被中断", exception);
        }
    }

    static TranscriptPayload parseTranscriptJson(
            String responseBody,
            Long durationMs,
            ObjectMapper objectMapper) throws IOException {

        JsonNode root = objectMapper.readTree(responseBody);
        String language = blankToNull(root.path("language").asText(null));
        List<TranscriptSegment> segments = new ArrayList<>();
        JsonNode segmentsNode = root.path("segments");
        if (segmentsNode.isArray()) {
            int seq = 0;
            for (JsonNode item : segmentsNode) {
                String segText = item.path("text").asText("").trim();
                if (segText.isEmpty()) {
                    continue;
                }
                long startMs = toMillis(item.path("start"));
                long endMs = Math.max(startMs, toMillis(item.path("end")));
                segments.add(new TranscriptSegment(seq++, startMs, endMs, segText));
            }
        }

        String fullText = root.path("text").asText("").trim();
        if (fullText.isEmpty() && !segments.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (TranscriptSegment segment : segments) {
                if (!joined.isEmpty()) {
                    joined.append('\n');
                }
                joined.append(segment.text());
            }
            fullText = joined.toString();
        }
        if (fullText.isEmpty()) {
            return null;
        }
        if (segments.isEmpty()) {
            long fallbackEnd = durationMs != null && durationMs > 0 ? durationMs : 0L;
            segments = List.of(new TranscriptSegment(0, 0L, fallbackEnd, fullText));
        }
        return new TranscriptPayload(fullText, language, List.copyOf(segments));
    }

    private static long toMillis(JsonNode secondsNode) {
        if (secondsNode == null || secondsNode.isMissingNode() || secondsNode.isNull()) {
            return 0L;
        }
        double seconds = secondsNode.asDouble(0.0);
        if (!Double.isFinite(seconds) || seconds <= 0.0) {
            return 0L;
        }
        return Math.round(seconds * 1000.0);
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() > 24 ? trimmed.substring(0, 24) : trimmed;
    }

    private static void writeField(
            ByteArrayOutputStream body,
            String boundary,
            String name,
            String value) throws IOException {

        write(body, "--" + boundary + "\r\n");
        write(body, "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
        write(body, value + "\r\n");
    }

    private static void write(ByteArrayOutputStream output, String value) throws IOException {
        output.write(value.getBytes(StandardCharsets.UTF_8));
    }
}