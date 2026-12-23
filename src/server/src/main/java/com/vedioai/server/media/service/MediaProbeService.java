package com.vedioai.server.media.service;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.vedioai.server.common.media.ProcessRunner;
import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.domain.MediaProbeResult;
import com.vedioai.server.media.exception.MediaProbeException;

import org.springframework.stereotype.Service;

@Service
public class MediaProbeService {

    private final MediaProperties properties;
    private final ProcessRunner processRunner;

    public MediaProbeService(MediaProperties properties, ProcessRunner processRunner) {
        this.properties = properties;
        this.processRunner = processRunner;
    }

    public MediaProbeResult probe(String source) {
        ProcessRunner.ProcessResult result;
        try {
            result = processRunner.runProbe(
                    "ffprobe",
                    List.of(
                            "ffprobe",
                            "-v", "error",
                            "-show_entries",
                            "format=format_name,duration:stream=index,codec_name,codec_type,width,height",
                            "-of", "flat",
                            source),
                    Duration.ofSeconds(30));
        } catch (IOException exception) {
            throw new MediaProbeException("PROBE_UNAVAILABLE", "视频探测工具不可用");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new MediaProbeException("PROBE_INTERRUPTED", "视频探测被中断");
        }

        if (result.timedOut()) {
            throw new MediaProbeException("PROBE_TIMEOUT", "视频探测超时");
        }
        if (result.exitCode() != 0) {
            throw new MediaProbeException("PROBE_FAILED", "无法读取视频信息");
        }

        Map<String, String> values = parse(result.stdout());
        String format = values.get("format.format_name");
        String duration = values.get("format.duration");
        if (format == null || duration == null || !format.contains("mp4")) {
            throw new MediaProbeException("UNSUPPORTED_CONTAINER", "仅支持 MP4 视频");
        }

        long durationMs;
        try {
            durationMs = Math.round(Double.parseDouble(duration) * 1000);
        } catch (NumberFormatException exception) {
            throw new MediaProbeException("PROBE_FAILED", "无法读取视频时长");
        }
        if (durationMs <= 0 || durationMs > properties.getMaxVideoDurationMs()) {
            throw new MediaProbeException("DURATION_NOT_ALLOWED", "视频时长不符合要求");
        }

        String videoCodec = null;
        String audioCodec = null;
        Integer width = null;
        Integer height = null;
        for (int index = 0; ; index++) {
            String type = values.get("streams.stream." + index + ".codec_type");
            if (type == null) {
                break;
            }
            if ("video".equals(type) && videoCodec == null) {
                videoCodec = values.get("streams.stream." + index + ".codec_name");
                width = integer(values.get("streams.stream." + index + ".width"));
                height = integer(values.get("streams.stream." + index + ".height"));
            } else if ("audio".equals(type) && audioCodec == null) {
                audioCodec = values.get("streams.stream." + index + ".codec_name");
            }
        }

        if (videoCodec == null
                || !properties.getAllowedVideoCodecs().contains(videoCodec.toLowerCase())) {
            throw new MediaProbeException("VIDEO_CODEC_NOT_ALLOWED", "视频编码不符合要求");
        }
        if (audioCodec != null
                && !properties.getAllowedAudioCodecs().contains(audioCodec.toLowerCase())) {
            throw new MediaProbeException("AUDIO_CODEC_NOT_ALLOWED", "音频编码不符合要求");
        }
        if (width == null || height == null || width <= 0 || height <= 0) {
            throw new MediaProbeException("PROBE_FAILED", "无法读取视频分辨率");
        }

        return new MediaProbeResult(
                durationMs,
                "mp4",
                videoCodec.toLowerCase(),
                audioCodec == null ? null : audioCodec.toLowerCase(),
                width,
                height);
    }

    private Map<String, String> parse(String output) {
        Map<String, String> values = new HashMap<>();
        for (String line : output.split("\\R")) {
            int separator = line.indexOf('=');
            if (separator <= 0) {
                continue;
            }
            String key = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(key, value);
        }
        return values;
    }

    private Integer integer(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}