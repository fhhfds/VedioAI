package com.vedioai.server.highlight.worker;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.artifact.service.ArtifactService;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.media.ProcessRunner;
import com.vedioai.server.highlight.domain.HighlightItem;
import com.vedioai.server.highlight.repository.HighlightRepository;
import com.vedioai.server.highlight.repository.HighlightRepository.ExportJob;
import com.vedioai.server.media.storage.FileStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HighlightExportWorker {

    private static final Logger log = LoggerFactory.getLogger(HighlightExportWorker.class);
    private static final int MAX_CLIP_SECONDS = 600;

    private final HighlightRepository repository;
    private final FileStore fileStore;
    private final ArtifactService artifactService;
    private final ObjectMapper objectMapper;
    private final ProcessRunner processRunner;
    private final boolean workerEnabled;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor ffmpegExecutor;

    public HighlightExportWorker(
            HighlightRepository repository,
            FileStore fileStore,
            ArtifactService artifactService,
            ObjectMapper objectMapper,
            ProcessRunner processRunner,
            @Value("${vedioai.highlight.worker-enabled:true}") boolean workerEnabled,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.FFMPEG_EXECUTOR) Executor ffmpegExecutor) {

        this.repository = repository;
        this.fileStore = fileStore;
        this.artifactService = artifactService;
        this.objectMapper = objectMapper;
        this.processRunner = processRunner;
        this.workerEnabled = workerEnabled;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.ffmpegExecutor = ffmpegExecutor;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.highlight.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "highlight-export", workerEnabled, ffmpegExecutor, this::runOnce);
    }

    public boolean runOnce() {
        ExportJob job = repository.claimNext().orElse(null);
        if (job == null) {
            return false;
        }
        workerRunner.recordQueueWait("highlight-export", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "highlight-export:" + job.id(),
                () -> repository.renewExportLease(job.id(), job.fenceToken(), 600))) {
            if (!"READY".equals(job.mediaStatus()) || job.objectKey() == null) {
                repository.fail(job, "MEDIA_NOT_READY", "素材尚未就绪");
                return true;
            }

            Path workDir = null;
            try {
                List<HighlightItem> items = objectMapper.readValue(
                        job.snapshotJson(),
                        new TypeReference<List<HighlightItem>>() { });
                workDir = Files.createTempDirectory("vedioai-highlight-");
                ExportResult result = render(job, items, workDir);
                String objectKey = "exports/highlight/" + job.exportUid() + ".zip";
                try (var input = Files.newInputStream(result.zip())) {
                    FileStore.StoredObject stored = fileStore.storeExport(
                            objectKey, input, Files.size(result.zip()), "application/zip");
                    artifactService.register(
                            job.ownerId(),
                            job.mediaId(),
                            "HIGHLIGHT_ZIP",
                            "HIGHLIGHT_EXPORT",
                            job.exportUid(),
                            stored.objectKey(),
                            "application/zip",
                            result.fileName(),
                            stored.sizeBytes());
                    repository.complete(job, stored.objectKey(), stored.sizeBytes(), result.fileName());
                }
                return true;
            } catch (Exception exception) {
                repository.fail(job, "EXPORT_FAILED", "高光片段导出失败");
                log.warn("highlight_export_failed exportId={} type={}",
                        job.exportUid(), exception.getClass().getSimpleName());
                return true;
            } finally {
                if (workDir != null) {
                    deleteQuietly(workDir);
                }
            }
        }
    }

    private ExportResult render(
            ExportJob job,
            List<HighlightItem> items,
            Path workDir) throws Exception {

        Path clipDir = Files.createDirectories(workDir.resolve("clips"));
        String source = fileStore.readableSource(job.objectKey());
        List<Map<String, Object>> manifest = new ArrayList<>(items.size());
        AtomicInteger index = new AtomicInteger(1);

        for (HighlightItem item : items) {
            long durationMs = item.endMs() - item.startMs();
            if (durationMs <= 0 || durationMs > MAX_CLIP_SECONDS * 1000L) {
                throw new IllegalStateException("highlight clip duration is invalid");
            }
            String clipName = String.format(Locale.ROOT, "%03d.mp4", index.getAndIncrement());
            Path clip = clipDir.resolve(clipName);
            renderClip(source, item, clip);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("clip", "clips/" + clipName);
            row.put("itemId", item.itemId());
            row.put("startMs", item.startMs());
            row.put("endMs", item.endMs());
            row.put("title", item.title());
            manifest.add(row);
        }

        repository.updateStage(job, "PACKAGING");
        Files.writeString(
                workDir.resolve("highlights.csv"),
                csv(manifest),
                StandardCharsets.UTF_8);
        Files.writeString(
                workDir.resolve("highlights.json"),
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                        "mediaId", job.mediaUid(),
                        "revision", job.revision(),
                        "exportedAt", Instant.now().toString(),
                        "items", manifest)),
                StandardCharsets.UTF_8);

        Path zip = workDir.resolve("highlights.zip");
        zip(workDir, zip, manifest.size());
        return new ExportResult(zip, exportFileName(job));
    }

    private void renderClip(String source, HighlightItem item, Path output) throws Exception {
        String start = String.format(Locale.ROOT, "%.3f", item.startMs() / 1000.0);
        String duration = String.format(
                Locale.ROOT, "%.3f", (item.endMs() - item.startMs()) / 1000.0);
        ProcessRunner.ProcessResult result = processRunner.runMedia(
                "ffmpeg-highlight-clip",
                List.of(
                        "ffmpeg", "-y",
                        "-ss", start,
                        "-i", source,
                        "-t", duration,
                        "-c:v", "libx264",
                        "-preset", "veryfast",
                        "-crf", "23",
                        "-c:a", "aac",
                        "-movflags", "+faststart",
                        output.toString()),
                Duration.ofMinutes(10));
        if (!result.succeeded()) {
            throw new IllegalStateException("ffmpeg failed to render highlight clip");
        }
    }

    private void zip(Path workDir, Path zip, int clipCount) throws IOException {
        try (OutputStream output = Files.newOutputStream(zip);
             ZipOutputStream zipOutput = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            add(zipOutput, workDir.resolve("highlights.csv"), "highlights.csv");
            add(zipOutput, workDir.resolve("highlights.json"), "highlights.json");
            for (int i = 1; i <= clipCount; i++) {
                String name = String.format(Locale.ROOT, "%03d.mp4", i);
                add(zipOutput, workDir.resolve("clips").resolve(name), "clips/" + name);
            }
        }
    }

    private static void add(ZipOutputStream output, Path file, String name) throws IOException {
        output.putNextEntry(new ZipEntry(name));
        Files.copy(file, output);
        output.closeEntry();
    }

    private static String csv(List<Map<String, Object>> rows) {
        StringBuilder csv = new StringBuilder("clip,item_id,start_ms,end_ms,title\n");
        for (Map<String, Object> row : rows) {
            csv.append(cell(row.get("clip").toString())).append(',')
                    .append(cell(row.get("itemId").toString())).append(',')
                    .append(row.get("startMs")).append(',')
                    .append(row.get("endMs")).append(',')
                    .append(cell(row.get("title").toString())).append('\n');
        }
        return csv.toString();
    }

    private static String cell(String value) {
        String safe = value == null ? "" : value;
        if (!safe.isEmpty() && "=+-@".indexOf(safe.charAt(0)) >= 0) {
            safe = "'" + safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private static String exportFileName(ExportJob job) {
        return "highlights-" + job.mediaUid() + "-" + job.exportUid() + ".zip";
    }

    private static void deleteQuietly(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort temporary directory cleanup.
                }
            });
        } catch (IOException ignored) {
            // Best-effort temporary directory cleanup.
        }
    }

    private record ExportResult(Path zip, String fileName) {
    }
}