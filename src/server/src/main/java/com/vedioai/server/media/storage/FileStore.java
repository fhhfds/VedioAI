package com.vedioai.server.media.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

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
     * A local path or short-lived URL the worker can pass to ffprobe.
     * Never return this value from a browser API.
     */
    String readableSource(String objectKey) throws IOException;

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