package com.vedioai.server.media.config;

import java.time.Duration;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "vedioai.media")
public class MediaProperties {

    @NotBlank
    private String policyVersion = "media-policy-v1";

    @Min(1)
    private long maxFileBytes = 2L * 1024 * 1024 * 1024;

    @Min(1)
    private long maxVideoDurationMs = 7_200_000L;

    @Min(1)
    private int chunkSizeBytes = 5 * 1024 * 1024;

    @Min(1)
    private int maxConcurrentParts = 3;

    @Min(1)
    private int maxActiveUploads = 2;

    @NotNull
    private Duration sessionTtl = Duration.ofHours(24);

    @NotNull
    private Duration playbackTicketTtl = Duration.ofMinutes(5);

    @NotBlank
    private String playbackMode = "auto";

    @NotNull
    private Duration presignedPlaybackTtl = Duration.ofMinutes(3);

    @NotEmpty
    private List<String> allowedExtensions = List.of("mp4");

    @NotEmpty
    private List<String> allowedVideoCodecs = List.of("h264");

    @NotEmpty
    private List<String> allowedAudioCodecs = List.of("aac");

    @NotBlank
    private String storageType = "local";

    @NotBlank
    private String storageRoot = "./runtime/media-store";

    private boolean workerEnabled = true;

    private boolean cleanupEnabled = true;

    @Valid
    private Minio minio = new Minio();

    @Valid
    private Ticket ticket = new Ticket();

    public String getPolicyVersion() {
        return policyVersion;
    }

    public void setPolicyVersion(String policyVersion) {
        this.policyVersion = policyVersion;
    }

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void setMaxFileBytes(long maxFileBytes) {
        this.maxFileBytes = maxFileBytes;
    }

    public long getMaxVideoDurationMs() {
        return maxVideoDurationMs;
    }

    public void setMaxVideoDurationMs(long maxVideoDurationMs) {
        this.maxVideoDurationMs = maxVideoDurationMs;
    }

    public int getChunkSizeBytes() {
        return chunkSizeBytes;
    }

    public void setChunkSizeBytes(int chunkSizeBytes) {
        this.chunkSizeBytes = chunkSizeBytes;
    }

    public int getMaxConcurrentParts() {
        return maxConcurrentParts;
    }

    public void setMaxConcurrentParts(int maxConcurrentParts) {
        this.maxConcurrentParts = maxConcurrentParts;
    }

    public int getMaxActiveUploads() {
        return maxActiveUploads;
    }

    public void setMaxActiveUploads(int maxActiveUploads) {
        this.maxActiveUploads = maxActiveUploads;
    }

    public Duration getSessionTtl() {
        return sessionTtl;
    }

    public void setSessionTtl(Duration sessionTtl) {
        this.sessionTtl = sessionTtl;
    }

    public Duration getPlaybackTicketTtl() {
        return playbackTicketTtl;
    }

    public void setPlaybackTicketTtl(Duration playbackTicketTtl) {
        this.playbackTicketTtl = playbackTicketTtl;
    }

    public String getPlaybackMode() {
        return playbackMode;
    }

    public void setPlaybackMode(String playbackMode) {
        this.playbackMode = playbackMode;
    }

    public Duration getPresignedPlaybackTtl() {
        return presignedPlaybackTtl;
    }

    public void setPresignedPlaybackTtl(Duration presignedPlaybackTtl) {
        this.presignedPlaybackTtl = presignedPlaybackTtl;
    }

    public List<String> getAllowedExtensions() {
        return allowedExtensions;
    }

    public void setAllowedExtensions(List<String> allowedExtensions) {
        this.allowedExtensions = allowedExtensions;
    }

    public List<String> getAllowedVideoCodecs() {
        return allowedVideoCodecs;
    }

    public void setAllowedVideoCodecs(List<String> allowedVideoCodecs) {
        this.allowedVideoCodecs = allowedVideoCodecs;
    }

    public List<String> getAllowedAudioCodecs() {
        return allowedAudioCodecs;
    }

    public void setAllowedAudioCodecs(List<String> allowedAudioCodecs) {
        this.allowedAudioCodecs = allowedAudioCodecs;
    }

    public String getStorageType() {
        return storageType;
    }

    public void setStorageType(String storageType) {
        this.storageType = storageType;
    }

    public String getStorageRoot() {
        return storageRoot;
    }

    public void setStorageRoot(String storageRoot) {
        this.storageRoot = storageRoot;
    }

    public boolean isWorkerEnabled() {
        return workerEnabled;
    }

    public void setWorkerEnabled(boolean workerEnabled) {
        this.workerEnabled = workerEnabled;
    }

    public boolean isCleanupEnabled() {
        return cleanupEnabled;
    }

    public void setCleanupEnabled(boolean cleanupEnabled) {
        this.cleanupEnabled = cleanupEnabled;
    }

    public Minio getMinio() {
        return minio;
    }

    public void setMinio(Minio minio) {
        this.minio = minio;
    }

    public Ticket getTicket() {
        return ticket;
    }

    public void setTicket(Ticket ticket) {
        this.ticket = ticket;
    }

    public static class Ticket {

        @NotBlank
        private String keyId;

        @NotBlank
        private String keyBase64;

        public String getKeyId() {
            return keyId;
        }

        public void setKeyId(String keyId) {
            this.keyId = keyId;
        }

        public String getKeyBase64() {
            return keyBase64;
        }

        public void setKeyBase64(String keyBase64) {
            this.keyBase64 = keyBase64;
        }
    }

    public static class Minio {

        @NotBlank
        private String endpoint = "http://127.0.0.1:9000";

        private String accessKey;

        private String secretKey;

        @NotBlank
        private String bucket = "vedioai-media";

        private boolean secure = false;

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getAccessKey() {
            return accessKey;
        }

        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        public String getBucket() {
            return bucket;
        }

        public void setBucket(String bucket) {
            this.bucket = bucket;
        }

        public boolean isSecure() {
            return secure;
        }

        public void setSecure(boolean secure) {
            this.secure = secure;
        }
    }
}