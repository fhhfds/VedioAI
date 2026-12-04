package com.vedioai.server.analysis.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.provider.AnalysisProviderException;
import com.vedioai.server.media.storage.FileStore;

import org.springframework.stereotype.Service;

@Service
public class AudioTranscriptionService {

    private final AnalysisProperties properties;
    private final FileStore fileStore;
    private final ObjectMapper objectMapper;
    private final HttpClient client;

    public AudioTranscriptionService(
            AnalysisProperties properties,
            FileStore fileStore,
            ObjectMapper objectMapper) {

        this.properties = properties;
        this.fileStore = fileStore;
        this.objectMapper = objectMapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public String transcribe(String objectKey) {
        if (!properties.isAsrEnabled()
                || properties.getApiKey() == null
                || properties.getApiKey().isBlank()) {
            return null;
        }

        Path audio = null;
        try {
            audio = Files.createTempFile("vedioai-asr-", ".mp3");
            Process process = new ProcessBuilder(
                    "ffmpeg", "-y",
                    "-i", fileStore.readableSource(objectKey),
                    "-vn", "-ac", "1", "-ar", "16000", "-b:a", "64k",
                    "-f", "mp3",
                    audio.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(10, TimeUnit.MINUTES) || process.exitValue() != 0) {
                process.destroyForcibly();
                throw new AnalysisProviderException("ASR 音频提取失败");
            }
            return request(audio);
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

    private String request(Path audio) throws IOException {
        String boundary = "----VedioAI" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        write(body, "--" + boundary + "\r\n");
        write(body, "Content-Disposition: form-data; name=\"model\"\r\n\r\n");
        write(body, properties.getAsrModel() + "\r\n");
        write(body, "--" + boundary + "\r\n");
        write(body, "Content-Disposition: form-data; name=\"file\"; filename=\"audio.mp3\"\r\n");
        write(body, "Content-Type: audio/mpeg\r\n\r\n");
        // shortcut: ASR request is buffered in memory; stream it if long audio becomes common.
        body.write(Files.readAllBytes(audio));
        write(body, "\r\n--" + boundary + "--\r\n");

        HttpRequest request = HttpRequest.newBuilder(URI.create(properties.getAsrUrl()))
                .timeout(properties.getTimeout().multipliedBy(3))
                .header("Authorization", "Bearer " + properties.getApiKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        try {
            HttpResponse<String> response = client.send(
                    request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AnalysisProviderException("ASR 服务返回 HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body());
            String text = root.path("text").asText("");
            return text.isBlank() ? null : text;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AnalysisProviderException("ASR 请求被中断", exception);
        }
    }

    private static void write(ByteArrayOutputStream output, String value) throws IOException {
        output.write(value.getBytes(StandardCharsets.UTF_8));
    }
}