package com.vedioai.server.media.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.exception.MediaApiException;

import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.http.Method;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "vedioai.media.storage-type", havingValue = "minio")
public class MinioFileStore implements FileStore {

    public static final long MIN_COMPOSE_PART_BYTES = 5L * 1024 * 1024;
    private static final String STORAGE_PROFILE = "minio";
    private static final String VIDEO_CONTENT_TYPE = "video/mp4";
    private static final int MAX_PRESIGNED_EXPIRY_SECONDS = 7 * 24 * 3600;
    private static final Logger log = LoggerFactory.getLogger(MinioFileStore.class);

    private final MinioClient client;
    private final String bucket;

    @Autowired
    public MinioFileStore(MediaProperties properties) {
        MediaProperties.Minio minio = properties.getMinio();
        if (minio.getAccessKey() == null || minio.getAccessKey().isBlank()
                || minio.getSecretKey() == null || minio.getSecretKey().isBlank()) {
            throw new IllegalStateException(
                    "MinIO access-key and secret-key are required when storage-type=minio");
        }
        this.bucket = minio.getBucket();
        this.client = MinioClient.builder()
                .endpoint(minio.getEndpoint())
                .credentials(minio.getAccessKey(), minio.getSecretKey())
                .build();
        ensureBucket();
    }

    MinioFileStore(MinioClient client, String bucket) {
        this.client = client;
        this.bucket = bucket;
    }

    @Override
    public StoredObject storePart(
            String uploadUid,
            int partNo,
            InputStream input,
            long expectedBytes,
            String expectedSha256) throws IOException {

        String objectKey = "uploads/" + uploadUid + "/part-" + partNo + "-" + UUID.randomUUID();
        MessageDigest digest = sha256();
        try (DigestInputStream digestInput = new DigestInputStream(input, digest)) {
            put(objectKey, digestInput, expectedBytes);
            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (!actualSha.equals(expectedSha256)) {
                delete(objectKey);
                throw new MediaApiException(
                        HttpStatus.BAD_REQUEST,
                        "CHECKSUM_MISMATCH",
                        "分片 SHA-256 与请求头不一致");
            }
            return new StoredObject(objectKey, expectedBytes, actualSha);
        } catch (RuntimeException | IOException exception) {
            delete(objectKey);
            throw exception;
        }
    }

    @Override
    public StoredObject storeOriginal(
            String uploadUid,
            List<String> partKeys,
            long expectedBytes) throws IOException {

        return storeOriginal(uploadUid, partKeys, List.of(), expectedBytes);
    }

    @Override
    public StoredObject storeOriginal(
            String uploadUid,
            List<String> partKeys,
            List<String> partSha256s,
            long expectedBytes) throws IOException {

        if (partKeys == null || partKeys.isEmpty()) {
            throw new IOException("part keys must not be empty");
        }

        String objectKey = "uploads/" + uploadUid + "/original-" + UUID.randomUUID();
        List<StatObjectResponse> stats = new ArrayList<>(partKeys.size());
        long totalSize = 0;
        boolean canComposeServerSide = true;

        for (int i = 0; i < partKeys.size(); i++) {
            StatObjectResponse stat = stat(partKeys.get(i));
            stats.add(stat);
            totalSize += stat.size();
            boolean isNonFinalPart = i < partKeys.size() - 1;
            if (isNonFinalPart && stat.size() < MIN_COMPOSE_PART_BYTES) {
                canComposeServerSide = false;
            }
        }

        if (totalSize != expectedBytes) {
            throw new IOException("assembled object size mismatch");
        }

        if (canComposeServerSide) {
            return composeServerSide(objectKey, partKeys, partSha256s, stats, expectedBytes);
        }

        log.info("minio_compose_fallback_streaming uploadUid={} parts={} reason=part_below_5mib",
                uploadUid, partKeys.size());
        return storeOriginalStreaming(objectKey, partKeys, expectedBytes);
    }

    private StoredObject composeServerSide(
            String objectKey,
            List<String> partKeys,
            List<String> partSha256s,
            List<StatObjectResponse> stats,
            long expectedBytes) throws IOException {

        List<ComposeSource> sources = partKeys.stream()
                .map(key -> ComposeSource.builder()
                        .bucket(bucket)
                        .object(key)
                        .build())
                .toList();

        try {
            client.composeObject(ComposeObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .sources(sources)
                    .headers(Map.of("Content-Type", VIDEO_CONTENT_TYPE))
                    .build());
            long actualSize = statSize(objectKey);
            if (actualSize != expectedBytes) {
                delete(objectKey);
                throw new IOException("assembled object size mismatch");
            }
            String compositeSha256 = computeCompositeSha256(partSha256s, stats);
            log.info("minio_compose_succeeded objectKey={} parts={} bytes={}",
                    objectKey, partKeys.size(), actualSize);
            return new StoredObject(objectKey, actualSize, compositeSha256);
        } catch (IOException exception) {
            delete(objectKey);
            throw exception;
        } catch (Exception exception) {
            delete(objectKey);
            throw new IOException("unable to compose media object on MinIO", exception);
        }
    }

    private StoredObject storeOriginalStreaming(
            String objectKey,
            List<String> partKeys,
            long expectedBytes) throws IOException {

        MessageDigest digest = sha256();
        Enumeration<InputStream> streams = new Enumeration<>() {
            private int index;

            @Override
            public boolean hasMoreElements() {
                return index < partKeys.size();
            }

            @Override
            public InputStream nextElement() {
                return open(partKeys.get(index++));
            }
        };

        try (SequenceInputStream sequence = new SequenceInputStream(streams);
             DigestInputStream digestInput = new DigestInputStream(sequence, digest)) {
            put(objectKey, digestInput, expectedBytes, VIDEO_CONTENT_TYPE);
            long actualSize = statSize(objectKey);
            if (actualSize != expectedBytes) {
                delete(objectKey);
                throw new IOException("assembled object size mismatch");
            }
            return new StoredObject(
                    objectKey,
                    actualSize,
                    HexFormat.of().formatHex(digest.digest()));
        } catch (RuntimeException | IOException exception) {
            delete(objectKey);
            throw exception;
        }
    }

    private static String computeCompositeSha256(
            List<String> partSha256s,
            List<StatObjectResponse> stats) {

        if (partSha256s != null && partSha256s.size() == stats.size() && !partSha256s.isEmpty()) {
            boolean allValid = partSha256s.stream()
                    .allMatch(hash -> hash != null && hash.length() == 64);
            if (allValid) {
                if (partSha256s.size() == 1) {
                    return partSha256s.get(0).toLowerCase();
                }
                MessageDigest digest = sha256();
                for (String partHash : partSha256s) {
                    digest.update(partHash.toLowerCase().getBytes(StandardCharsets.US_ASCII));
                    digest.update((byte) ':');
                }
                return HexFormat.of().formatHex(digest.digest());
            }
        }

        MessageDigest digest = sha256();
        for (StatObjectResponse stat : stats) {
            String etag = stat.etag() == null ? "" : stat.etag();
            digest.update(etag.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) ':');
            digest.update(Long.toString(stat.size()).getBytes(StandardCharsets.US_ASCII));
            digest.update((byte) ';');
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @Override
    public StoredObject storeExport(
            String objectKey,
            InputStream input,
            long expectedBytes,
            String contentType) throws IOException {

        MessageDigest digest = sha256();
        try (DigestInputStream digestInput = new DigestInputStream(input, digest)) {
            put(objectKey, digestInput, expectedBytes, contentType);
            long actualSize = statSize(objectKey);
            if (actualSize != expectedBytes) {
                delete(objectKey);
                throw new IOException("export object size mismatch");
            }
            return new StoredObject(
                    objectKey,
                    actualSize,
                    HexFormat.of().formatHex(digest.digest()));
        } catch (RuntimeException | IOException exception) {
            delete(objectKey);
            throw exception;
        }
    }

    @Override
    public String readableSource(String objectKey) throws IOException {
        try {
            return client.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(bucket)
                            .object(objectKey)
                            .expiry(10, TimeUnit.MINUTES)
                            .build());
        } catch (Exception exception) {
            throw new IOException("unable to create readable object url", exception);
        }
    }

    @Override
    public Optional<String> presignedPlaybackUrl(String objectKey, Duration ttl) throws IOException {
        long seconds = ttl == null ? 180L : ttl.toSeconds();
        int boundedSeconds = (int) Math.max(1L, Math.min(MAX_PRESIGNED_EXPIRY_SECONDS, seconds));
        try {
            String url = client.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(bucket)
                            .object(objectKey)
                            .expiry(boundedSeconds, TimeUnit.SECONDS)
                            .extraQueryParams(Map.of("response-content-type", VIDEO_CONTENT_TYPE))
                            .build());
            return Optional.of(url);
        } catch (Exception exception) {
            throw new IOException("unable to create presigned playback url", exception);
        }
    }

    @Override
    public InputStream openRange(String objectKey, long offset, long length) throws IOException {
        try {
            return client.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .offset(offset)
                    .length(length)
                    .build());
        } catch (Exception exception) {
            throw new IOException("unable to open media range", exception);
        }
    }

    @Override
    public boolean delete(String objectKey) {
        try {
            client.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    @Override
    public String storageProfile() {
        return STORAGE_PROFILE;
    }

    private void put(String objectKey, InputStream input, long size) throws IOException {
        put(objectKey, input, size, "application/octet-stream");
    }

    private void put(String objectKey, InputStream input, long size, String contentType)
            throws IOException {

        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(input, size, -1)
                    .contentType(contentType)
                    .build());
        } catch (Exception exception) {
            throw new IOException("unable to store media object", exception);
        }
    }

    private InputStream open(String objectKey) {
        try {
            return client.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (Exception exception) {
            throw new IllegalStateException("unable to open media object", exception);
        }
    }

    private StatObjectResponse stat(String objectKey) throws IOException {
        try {
            return client.statObject(StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (Exception exception) {
            throw new IOException("unable to stat media object", exception);
        }
    }

    private long statSize(String objectKey) throws IOException {
        return stat(objectKey).size();
    }

    private void ensureBucket() {
        try {
            boolean exists = client.bucketExists(BucketExistsArgs.builder()
                    .bucket(bucket)
                    .build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (Exception exception) {
            throw new IllegalStateException("unable to initialize MinIO bucket", exception);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}