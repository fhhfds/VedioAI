package com.vedioai.server.media.storage;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

public interface FileStore {

    StoredObject storePart(
            String uploadUid,
            int partNo,
            InputStream input,
            long expectedBytes,
            String expectedSha256) throws IOException;

    StoredObject storeOriginal(
            String uploadUid,
            List<String> partKeys,
            long expectedBytes) throws IOException;

    /**
     * Assembles uploaded parts into the original asset, optionally accepting already-verified
     * per-part SHA-256 digests so object storage backends can compose server-side without pulling
     * bytes back through the JVM.
     */
    default StoredObject storeOriginal(
            String uploadUid,
            List<String> partKeys,
            List<String> partSha256s,
            long expectedBytes) throws IOException {

        return storeOriginal(uploadUid, partKeys, expectedBytes);
    }

    /**
     * A local path or short-lived URL the worker can pass to ffprobe.
     * Never return this value from a browser API.
     */
    String readableSource(String objectKey) throws IOException;

    /**
     * Returns a short-lived browser-playable presigned GET URL when the backing storage supports
     * direct client playback (e.g. MinIO/S3). Local disk storage returns {@link Optional#empty()}.
     */
    default Optional<String> presignedPlaybackUrl(String objectKey, Duration ttl) throws IOException {
        return Optional.empty();
    }

    StoredObject storeExport(
            String objectKey,
            InputStream input,
            long expectedBytes,
            String contentType) throws IOException;

    InputStream openRange(String objectKey, long offset, long length) throws IOException;

    boolean delete(String objectKey);

    String storageProfile();

    record StoredObject(String objectKey, long sizeBytes, String sha256) {
    }
}