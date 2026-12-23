package com.vedioai.server.media.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.vedioai.server.media.config.MediaProperties;
import com.vedioai.server.media.exception.MediaApiException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
        name = "vedioai.media.storage-type",
        havingValue = "local",
        matchIfMissing = true)
public class LocalFileStore implements FileStore {

    private static final String STORAGE_PROFILE = "local";
    private static final int BUFFER_SIZE = 64 * 1024;

    private final Path root;

    public LocalFileStore(MediaProperties properties) {
        this.root = Path.of(properties.getStorageRoot()).toAbsolutePath().normalize();
    }

    @Override
    public StoredObject storePart(
            String uploadUid,
            int partNo,
            InputStream input,
            long expectedBytes,
            String expectedSha256) throws IOException {

        String token = UUID.randomUUID().toString();
        Path staging = root.resolve("staging")
                .resolve(uploadUid)
                .resolve("part-" + partNo + "-" + token + ".tmp");
        String objectKey = "uploads/" + uploadUid + "/part-" + partNo + "-" + token;
        Path target = resolve(objectKey);

        Files.createDirectories(staging.getParent());
        Files.createDirectories(target.getParent());

        MessageDigest digest = sha256();
        long count = 0;
        try {
            try (OutputStream output = Files.newOutputStream(staging)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    count += read;
                    if (count > expectedBytes) {
                        throw new MediaApiException(
                                HttpStatus.BAD_REQUEST,
                                "PART_SIZE_INVALID",
                                "分片实际字节超过会话声明的长度",
                                java.util.Map.of("expected", expectedBytes, "actualAtLeast", count));
                    }
                    digest.update(buffer, 0, read);
                    output.write(buffer, 0, read);
                }
            }

            if (count != expectedBytes) {
                throw new MediaApiException(
                        HttpStatus.BAD_REQUEST,
                        "PART_SIZE_INVALID",
                        "分片实际字节与会话声明不一致",
                        java.util.Map.of("expected", expectedBytes, "actual", count));
            }

            String actualSha = HexFormat.of().formatHex(digest.digest());
            if (!actualSha.equals(expectedSha256)) {
                throw new MediaApiException(
                        HttpStatus.BAD_REQUEST,
                        "CHECKSUM_MISMATCH",
                        "分片 SHA-256 与请求头不一致");
            }

            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            return new StoredObject(objectKey, count, actualSha);
        } catch (RuntimeException | IOException exception) {
            Files.deleteIfExists(staging);
            throw exception;
        }
    }

    @Override
    public StoredObject storeOriginal(
            String uploadUid,
            List<String> partKeys,
            long expectedBytes) throws IOException {

        String objectKey = "uploads/" + uploadUid + "/original-" + UUID.randomUUID();
        Path staging = root.resolve("staging")
                .resolve(uploadUid)
                .resolve("original-" + UUID.randomUUID() + ".tmp");
        Path target = resolve(objectKey);
        Files.createDirectories(staging.getParent());
        Files.createDirectories(target.getParent());

        MessageDigest digest = sha256();
        long count = 0;
        try {
            try (OutputStream fileOutput = Files.newOutputStream(staging);
                 DigestOutputStream digestOutput = new DigestOutputStream(fileOutput, digest)) {
                for (String partKey : partKeys) {
                    count += Files.copy(resolve(partKey), digestOutput);
                }
            }
            if (count != expectedBytes) {
                throw new IOException("assembled size mismatch");
            }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            return new StoredObject(objectKey, count, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | RuntimeException exception) {
            Files.deleteIfExists(staging);
            throw exception;
        }
    }

    @Override
    public StoredObject storeExport(
            String objectKey,
            InputStream input,
            long expectedBytes,
            String contentType) throws IOException {

        Path target = resolve(objectKey);
        Files.createDirectories(target.getParent());
        Path staging = target.resolveSibling(
                target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        MessageDigest digest = sha256();
        long count = 0;
        try {
            try (DigestOutputStream output = new DigestOutputStream(
                    Files.newOutputStream(staging), digest)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    count += read;
                    if (count > expectedBytes) {
                        throw new IOException("export exceeds declared size");
                    }
                    output.write(buffer, 0, read);
                }
            }
            if (count != expectedBytes) {
                throw new IOException("export size mismatch");
            }
            Files.move(
                    staging,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return new StoredObject(objectKey, count, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | RuntimeException exception) {
            Files.deleteIfExists(staging);
            throw exception;
        }
    }

    @Override
    public String readableSource(String objectKey) {
        return resolve(objectKey).toAbsolutePath().toString();
    }

    @Override
    public InputStream openRange(String objectKey, long offset, long length) throws IOException {
        InputStream input = Files.newInputStream(resolve(objectKey));
        try {
            if (offset > 0) {
                input.skipNBytes(offset);
            }
            if (length >= 0) {
                return new BoundedInputStream(input, length);
            }
            return input;
        } catch (IOException exception) {
            input.close();
            throw exception;
        }
    }

    private static final class BoundedInputStream extends InputStream {

        private final InputStream delegate;
        private long remaining;

        private BoundedInputStream(InputStream delegate, long length) {
            this.delegate = delegate;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = delegate.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (remaining <= 0) {
                return -1;
            }
            int capped = (int) Math.min(len, remaining);
            int read = delegate.read(buffer, off, capped);
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0 || remaining <= 0) {
                return 0;
            }
            long skipped = delegate.skip(Math.min(n, remaining));
            if (skipped > 0) {
                remaining -= skipped;
            }
            return skipped;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(delegate.available(), remaining);
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    @Override
    public boolean delete(String objectKey) {
        try {
            Files.deleteIfExists(resolve(objectKey));
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    @Override
    public String storageProfile() {
        return STORAGE_PROFILE;
    }

    private Path resolve(String objectKey) {
        Path target = root.resolve(objectKey).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("invalid object key");
        }
        return target;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}