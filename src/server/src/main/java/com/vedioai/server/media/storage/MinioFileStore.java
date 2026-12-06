package com.vedioai.server.media.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.exception.MediaApiException;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.http.Method;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "vedioai.media.storage-type", havingValue = "minio")
public class MinioFileStore implements FileStore {

    private static final String STORAGE_PROFILE = "minio";

    private final MinioClient client;
    private final String bucket;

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

        String objectKey = "uploads/" + uploadUid + "/original-" + UUID.randomUUID();
        MessageDigest digest = sha256();
        List<InputStream> streams;
        try {
            streams = partKeys.stream()
                    .map(this::open)
                    .toList();
        } catch (RuntimeException exception) {
            throw exception;
        }

        try (SequenceInputStream sequence = new SequenceInputStream(
                Collections.enumeration(streams));
             DigestInputStream digestInput = new DigestInputStream(sequence, digest)) {
            put(objectKey, digestInput, expectedBytes);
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

    private long statSize(String objectKey) throws IOException {
        try {
            return client.statObject(StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build()).size();
        } catch (Exception exception) {
            throw new IOException("unable to stat media object", exception);
        }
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