package com.vedioai.server.analysis.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.common.http.ExternalHttpClient;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowFailure;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowResult;

import org.springframework.stereotype.Component;

@Component
class TencentFlashAsr {
    static final String PROVIDER = "tencent";
    static final String MODEL = "16k_zh";
    private static final String HOST = "asr.cloud.tencent.com";

    private final ExternalHttpClient http;
    private final ObjectMapper json;
    private final Credentials credentials;

    TencentFlashAsr(AnalysisProperties properties, ExternalHttpClient http, ObjectMapper json) {
        this.http = http;
        this.json = json;
        this.credentials = PROVIDER.equals(properties.getAsrProvider()) ? load(properties.getTencentAsrCredentialsFile()) : null;
    }

    boolean isConfigured() { return credentials != null; }

    WindowResult transcribe(Path mp3) throws IOException, InterruptedException {
        if (credentials == null) throw new WindowFailure("ASR_NOT_CONFIGURED", null, null);
        // Flash API signs the resource and its ASCII query parameters in lexical order.
        String resource = HOST + "/asr/flash/v1/" + credentials.appid + "?engine_type=" + MODEL
                + "&first_channel_only=1&secretid=" + credentials.secretId
                + "&sentence_max_length=36&speaker_diarization=0&timestamp=" + Instant.now().getEpochSecond()
                + "&voice_format=mp3&word_info=3";
        var request = HttpRequest.newBuilder(URI.create("https://" + resource))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", sign("POST" + resource, credentials.secretKey))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofFile(mp3)).build();
        var response = http.send("tencent-asr", request, HttpResponse.BodyHandlers.ofString());
        JsonNode body;
        try {
            body = json.readTree(response.body());
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            body = null;
        }
        return parse(response.statusCode(), body);
    }

    static WindowResult parse(int status, JsonNode body) {
        String trace = body == null ? null : body.path("request_id").asText(null);
        if (status == 429) throw new WindowFailure("ASR_TEMPORARILY_UNAVAILABLE", 15, trace);
        if (status == 401 || status == 403) throw new WindowFailure("ASR_UNAUTHORIZED", null, trace);
        if (status == 402) throw new WindowFailure("ASR_PAYMENT_REQUIRED", null, trace);
        int code = body == null ? -1 : body.path("code").asInt(-1);
        if (code == 4004 || code == 4005) throw new WindowFailure("ASR_PAYMENT_REQUIRED", null, trace);
        if (code == 4006 || code == 5001) throw new WindowFailure("ASR_TEMPORARILY_UNAVAILABLE", 15, trace);
        if (status >= 500 || status == 408) throw new WindowFailure("ASR_OUTCOME_UNKNOWN", null, trace);
        if (status < 200 || status >= 300) throw new WindowFailure("ASR_REQUEST_REJECTED", null, trace);
        if (body == null || !body.path("code").isIntegralNumber()) throw new WindowFailure("ASR_INVALID_RESPONSE", null, trace);
        switch (body.path("code").intValue()) {
            case 0 -> { }
            case 4002, 4003 -> throw new WindowFailure("ASR_UNAUTHORIZED", null, trace);
            case 4008, 4009, 5003 -> throw new WindowFailure("ASR_OUTCOME_UNKNOWN", null, trace);
            case 4011 -> throw new WindowFailure("ASR_INPUT_LIMIT", null, trace);
            default -> throw new WindowFailure("ASR_REQUEST_REJECTED", null, trace);
        }
        JsonNode channels = body.path("flash_result");
        if (!channels.isArray()) throw new WindowFailure("ASR_INVALID_RESPONSE", null, trace);
        List<TranscriptSegment> segments = new ArrayList<>();
        for (JsonNode channel : channels) {
            int first = segments.size();
            for (JsonNode sentence : channel.path("sentence_list")) {
                String text = sentence.path("text").asText("").strip();
                if (text.isEmpty()) continue;
                long start = sentence.path("start_time").asLong(-1);
                long end = sentence.path("end_time").asLong(-1);
                if (start < 0 || end <= start) throw new WindowFailure("ASR_TIMESTAMPS_MISSING", null, trace);
                segments.add(new TranscriptSegment(segments.size(), start, end, text));
            }
            if (first == segments.size() && !channel.path("text").asText("").isBlank()) {
                throw new WindowFailure("ASR_TIMESTAMPS_MISSING", null, trace);
            }
        }
        long duration = body.path("audio_duration").asLong(-1);
        var text = String.join("\n", segments.stream().map(TranscriptSegment::text).toList());
        return new WindowResult(segments.isEmpty() ? null : new TranscriptPayload(text, "zh", List.copyOf(segments)),
                trace, duration < 0 ? null : duration);
    }

    private static String sign(String value, String secretKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            return Base64.getEncoder().encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Tencent ASR request signing unavailable", exception);
        }
    }

    private static Credentials load(String file) {
        if (file == null || file.isBlank() || !Files.isRegularFile(Path.of(file))) return null;
        Properties values = new Properties();
        try (var input = Files.newBufferedReader(Path.of(file), StandardCharsets.UTF_8)) {
            values.load(input);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot read Tencent ASR credentials file", exception);
        }
        String appid = values.getProperty("appid", "").strip();
        String secretId = values.getProperty("secretId", "").strip();
        String secretKey = values.getProperty("secretKey", "").strip();
        if (!appid.matches("[0-9]{1,18}") || !secretId.matches("[A-Za-z0-9_-]+") || secretKey.isBlank()) {
            throw new IllegalStateException("Tencent ASR credentials file must contain appid, secretId and secretKey");
        }
        return new Credentials(appid, secretId, secretKey);
    }

    private static final class Credentials {
        private final String appid;
        private final String secretId;
        private final String secretKey;

        private Credentials(String appid, String secretId, String secretKey) {
            this.appid = appid;
            this.secretId = secretId;
            this.secretKey = secretKey;
        }
    }
}
