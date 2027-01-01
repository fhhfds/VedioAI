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
    private final TencentFlashAsr tencent;

    public AudioTranscriptionService(
            AnalysisProperties properties,
            FileStore fileStore,
            ObjectMapper objectMapper,
            ExternalHttpClient httpClient,
            ProcessRunner processRunner,
            TencentFlashAsr tencent) {

        this.properties = properties;
        this.fileStore = fileStore;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.processRunner = processRunner;
        this.tencent = tencent;
    }

    @Override
    public boolean isEnabled() {
        return properties.isAsrEnabled() && (usesTencent() ? tencent.isConfigured()
                : properties.getApiKey() != null && !properties.getApiKey().isBlank());
    }

    @Override
    public String providerName() {
        return properties.getAsrProvider();
    }

    @Override
    public String modelName() {
        return usesTencent() ? TencentFlashAsr.MODEL : properties.getAsrModel();
    }

    private boolean usesTencent() {
        return TencentFlashAsr.PROVIDER.equals(providerName());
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

        if (usesTencent()) {
            try {
                long length = durationMs == null ? 600_000L : durationMs;
                return transcribeWindow(objectKey, 0, length, UUID.randomUUID().toString(), () -> { }).payload();
            } catch (WindowFailure failure) {
                if (failure.retryAfterSeconds() != null) ModelRateLimitException.check(429);
                throw new AnalysisProviderException("语音转写失败 (" + failure.code() + ")", failure);
            }
        }

        Path audio = null;
        try {
            audio = Files.createTempFile("vedioai-asr-", ".mp3");
            if (!extract(objectKey, audio, 0, null)) {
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

    @Override
    public WindowResult transcribeWindow(String objectKey, long startMs, long durationMs,
            String requestId, Runnable beforeSend) {
        if (!isEnabled()) throw new WindowFailure("ASR_NOT_CONFIGURED", null, null);
        if (startMs < 0 || durationMs <= 0 || durationMs > 3_600_000L) {
            throw new WindowFailure("ASR_INPUT_LIMIT", null, null);
        }
        Path audio = null;
        boolean sending = false;
        try {
            audio = Files.createTempFile("vedioai-asr-part-", ".mp3");
            if (!extract(objectKey, audio, startMs, durationMs) || Files.size(audio) == 0) {
                throw new WindowFailure("AUDIO_EXTRACT_FAILED", 10, null);
            }
            if (Files.size(audio) > 50_000_000L) throw new WindowFailure("ASR_INPUT_LIMIT", null, null);
            beforeSend.run();
            sending = true;
            if (usesTencent()) return tencent.transcribe(audio);
            var response = sendAsrRequest(audio, true, requestId);
            String trace = response.headers().firstValue("x-siliconcloud-trace-id").orElse(null);
            int status = response.statusCode();
            if (status < 200 || status >= 300) logRejection(response, requestId, trace);
            if (status == 429 || (status == 503 && response.headers().firstValue("Retry-After").isPresent())) {
                int delay = response.headers().firstValue("Retry-After").map(AudioTranscriptionService::retrySeconds).orElse(15);
                throw new WindowFailure("ASR_TEMPORARILY_UNAVAILABLE", delay, trace);
            }
            if (status < 200 || status >= 300) {
                String code = switch (status) {
                    case 401, 403 -> "ASR_UNAUTHORIZED";
                    case 402 -> "ASR_PAYMENT_REQUIRED";
                    case 413 -> "ASR_INPUT_LIMIT";
                    default -> status >= 500 || status == 408 ? "ASR_OUTCOME_UNKNOWN" : "ASR_REQUEST_REJECTED";
                };
                if (status >= 400 && status < 500 && balanceRejection(response.body())) code = "ASR_PAYMENT_REQUIRED";
                throw new WindowFailure(code, null, trace);
            }
            JsonNode body = objectMapper.readTree(response.body());
            if (!body.path("text").isTextual() && !body.path("segments").isArray()) {
                throw new WindowFailure("ASR_INVALID_RESPONSE", null, trace);
            }
            for (JsonNode segment : body.path("segments")) {
                if (!segment.path("text").asText("").isBlank()
                        && (!segment.path("start").isNumber() || !segment.path("end").isNumber())) {
                    throw new WindowFailure("ASR_TIMESTAMPS_MISSING", null, trace);
                }
            }
            double billedSeconds = body.path("usage").path("seconds").asDouble(-1);
            Long billedMs = Double.isFinite(billedSeconds) && billedSeconds >= 0 ? Math.round(billedSeconds * 1000) : null;
            return new WindowResult(parseTranscript(body, null), trace, billedMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new WindowFailure(sending ? "ASR_OUTCOME_UNKNOWN" : "AUDIO_EXTRACT_FAILED", sending ? null : 10, null);
        } catch (IOException exception) {
            throw new WindowFailure(sending ? "ASR_OUTCOME_UNKNOWN" : "AUDIO_EXTRACT_FAILED", sending ? null : 10, null);
        } finally {
            if (audio != null) {
                try { Files.deleteIfExists(audio); } catch (IOException ignored) { }
            }
        }
    }

    private boolean extract(String objectKey, Path audio, long startMs, Long durationMs)
            throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y"));
        if (startMs > 0) command.addAll(List.of("-ss", seconds(startMs)));
        command.addAll(List.of("-i", fileStore.readableSource(objectKey)));
        if (durationMs != null) command.addAll(List.of("-t", seconds(durationMs)));
        command.addAll(List.of("-vn", "-ac", "1", "-ar", "16000", "-b:a", "64k", "-f", "mp3", audio.toString()));
        return processRunner.runMedia("ffmpeg-asr-extract", command, Duration.ofMinutes(durationMs == null ? 10 : 2)).succeeded();
    }

    private static String seconds(long millis) {
        return java.math.BigDecimal.valueOf(millis, 3).toPlainString();
    }

    private void logRejection(HttpResponse<String> response, String requestId, String trace) {
        String providerCode = "unknown";
        try {
            JsonNode error = objectMapper.readTree(response.body());
            if (error != null) {
                String value = error.path("error").path("code").asText(error.path("code").asText(""));
                if (value.matches("[A-Za-z0-9_.-]{1,48}")) providerCode = value;
            }
        } catch (IOException ignored) {
            // Some gateway errors use plain text or HTML.
        }
        log.warn("asr_http_rejected status={} providerCode={} balanceRejection={} requestId={} providerTrace={}",
                response.statusCode(), providerCode, balanceRejection(response.body()), requestId, trace);
    }

    private static boolean balanceRejection(String body) {
        String text = body.toLowerCase(java.util.Locale.ROOT);
        return text.contains("insufficient balance") || text.contains("insufficient account balance")
                || text.contains("balance is not enough") || text.contains("balance is insufficient")
                || text.contains("余额不足") || text.contains("欠费");
    }

    private static int retrySeconds(String value) {
        try {
            return Math.clamp(Integer.parseInt(value), 1, 900);
        } catch (NumberFormatException exception) {
            try {
                var date = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
                return (int) Math.clamp(Duration.between(java.time.Instant.now(), date.toInstant()).toSeconds(), 1, 900);
            } catch (java.time.format.DateTimeParseException invalid) {
                return 15;
            }
        }
    }

    private TranscriptPayload request(Path audio, Long durationMs) throws IOException {
        HttpResponse<String> response = requestShort(audio, true);
        if (response.statusCode() == 400 || response.statusCode() == 422) {
            log.info("asr_verbose_json_rejected status={} falling_back_to_plain_json",
                    response.statusCode());
            response = requestShort(audio, false);
        }
        ModelRateLimitException.check(response.statusCode());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AnalysisProviderException("ASR 服务返回 HTTP " + response.statusCode());
        }
        return parseTranscriptJson(response.body(), durationMs, objectMapper);
    }

    private HttpResponse<String> requestShort(Path audio, boolean verbose) throws IOException {
        try {
            return sendAsrRequest(audio, verbose, null);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AnalysisProviderException("ASR 请求被中断", exception);
        }
    }

    private HttpResponse<String> sendAsrRequest(Path audio, boolean requestVerboseSegments, String requestId)
            throws IOException, InterruptedException {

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
        var request = HttpRequest.newBuilder(URI.create(properties.getAsrUrl()))
                .timeout(properties.getTimeout().multipliedBy(3))
                .header("Authorization", "Bearer " + properties.getApiKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body);
        if (requestId != null) request.header("X-Trace-Id", requestId);
        return httpClient.send("asr", request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static TranscriptPayload parseTranscriptJson(
            String responseBody,
            Long durationMs,
            ObjectMapper objectMapper) throws IOException {

        return parseTranscript(objectMapper.readTree(responseBody), durationMs);
    }

    private static TranscriptPayload parseTranscript(JsonNode root, Long durationMs) {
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
