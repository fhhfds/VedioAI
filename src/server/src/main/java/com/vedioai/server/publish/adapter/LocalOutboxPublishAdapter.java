package com.vedioai.server.publish.adapter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.publish.config.PublishProperties;
import com.vedioai.server.publish.domain.PublishAdapter;
import com.vedioai.server.publish.domain.PublishPayload;
import com.vedioai.server.publish.domain.PublishResult;

import org.springframework.stereotype.Component;

/**
 * Local outbox adapter: copies the artifact into a server-owned directory
 * and writes a per-row receipt. It is a real delivery target, not a mock.
 */
@Component
public class LocalOutboxPublishAdapter implements PublishAdapter {

    private static final Pattern SAFE = Pattern.compile("[^A-Za-z0-9._-]");

    private final PublishProperties properties;
    private final FileStore fileStore;
    private final ObjectMapper objectMapper;
    private final Path root;

    public LocalOutboxPublishAdapter(
            PublishProperties properties,
            FileStore fileStore,
            ObjectMapper objectMapper) {

        this.properties = properties;
        this.fileStore = fileStore;
        this.objectMapper = objectMapper;
        this.root = Path.of(properties.getLocalRoot()).toAbsolutePath().normalize();
    }

    @Override
    public PublishResult publish(PublishPayload payload) {
        try {
            Path directory = directory(payload);
            Files.createDirectories(directory);
            String safeName = SAFE.matcher(payload.fileName()).replaceAll("_");
            String fileName = payload.rowKey() + "-" + safeName;
            Path target = directory.resolve(fileName).normalize();
            if (!target.startsWith(root)) {
                return PublishResult.failed("目标路径无效");
            }

            Path staging = directory.resolve(fileName + ".tmp");
            try (InputStream input = fileStore.openRange(
                    payload.objectKey(), 0, payload.sizeBytes())) {
                Files.copy(input, staging, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);

            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("artifactId", payload.artifactId());
            receipt.put("fileName", payload.fileName());
            receipt.put("relativePath", root.relativize(target).toString());
            receipt.put("sizeBytes", payload.sizeBytes());
            receipt.put("publishedAt", Instant.now().toString());
            Path receiptFile = directory.resolve(payload.rowKey() + ".receipt.json");
            Files.writeString(
                    receiptFile,
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(receipt));
            return PublishResult.sent(
                    root.relativize(target).toString(),
                    objectMapper.writeValueAsString(receipt));
        } catch (Exception exception) {
            return PublishResult.failed("本地发布失败");
        }
    }

    @Override
    public PublishResult reconcile(PublishPayload payload) {
        Path directory = directory(payload);
        Path receiptFile = directory.resolve(payload.rowKey() + ".receipt.json");
        if (!Files.isRegularFile(receiptFile)) {
            return PublishResult.unknown("尚未找到本地回执");
        }
        try {
            String receipt = Files.readString(receiptFile);
            return PublishResult.sent(
                    "reconciled/" + payload.rowKey(),
                    receipt);
        } catch (IOException exception) {
            return PublishResult.unknown("回执读取失败");
        }
    }

    private Path directory(PublishPayload payload) {
        return root.resolve(payload.ownerId())
                .resolve(payload.batchUid())
                .normalize();
    }
}