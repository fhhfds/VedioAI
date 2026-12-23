package com.vedioai.server.media.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import com.vedioai.server.media.config.MediaProperties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFileStoreRangeTest {

    @TempDir
    Path tempDir;

    @Test
    void enforcesRequestedRangeLength() throws Exception {
        MediaProperties properties = new MediaProperties();
        properties.setStorageRoot(tempDir.toString());
        LocalFileStore store = new LocalFileStore(properties);

        byte[] content = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        store.storeExport("exports/sample.bin", new ByteArrayInputStream(content), content.length, "application/octet-stream");

        try (InputStream range = store.openRange("exports/sample.bin", 4, 5)) {
            assertEquals("45678", new String(range.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
