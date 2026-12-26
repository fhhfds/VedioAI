package com.vedioai.server.narration.worker;

import com.vedioai.server.common.http.ModelRateLimitException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.narration.service.NarrationService;
import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.media.ProcessRunner;
import com.vedioai.server.common.mq.RetryableJobException;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.domain.NarrationSegment;
import com.vedioai.server.narration.domain.NarrationVoice;
import com.vedioai.server.narration.repository.NarrationRepository;
import com.vedioai.server.narration.repository.NarrationRepository.RenderJob;
import com.vedioai.server.narration.tts.NarrationTts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class NarrationRenderWorker {

    private static final Logger log = LoggerFactory.getLogger(NarrationRenderWorker.class);

    private final NarrationRepository repository;
    private final NarrationTts tts;
    private final NarrationProperties properties;
    private final FileStore fileStore;
    private final NarrationService narrationService;
    private final ObjectMapper objectMapper;
    private final ProcessRunner processRunner;
    private final boolean workerEnabled;
    private final WorkerRunner workerRunner;
    private final JobLeaseRenewer leaseRenewer;
    private final Executor ffmpegExecutor;
    private final Executor aiIoExecutor;

    @Value("${vedioai.mq.enabled:false}")
    private boolean mqEnabled;

    public NarrationRenderWorker(
            NarrationRepository repository,
            NarrationTts tts,
            NarrationProperties properties,
            FileStore fileStore,
            NarrationService narrationService,
            ObjectMapper objectMapper,
            ProcessRunner processRunner,
            @Value("${vedioai.narration.worker-enabled:true}") boolean workerEnabled,
            WorkerRunner workerRunner,
            JobLeaseRenewer leaseRenewer,
            @Qualifier(ExecutorConfig.FFMPEG_EXECUTOR) Executor ffmpegExecutor,
            @Qualifier(ExecutorConfig.AI_IO_EXECUTOR) Executor aiIoExecutor) {

        this.repository = repository;
        this.tts = tts;
        this.properties = properties;
        this.fileStore = fileStore;
        this.narrationService = narrationService;
        this.objectMapper = objectMapper;
        this.processRunner = processRunner;
        this.workerEnabled = workerEnabled;
        this.workerRunner = workerRunner;
        this.leaseRenewer = leaseRenewer;
        this.ffmpegExecutor = ffmpegExecutor;
        this.aiIoExecutor = aiIoExecutor;
    }

    @Scheduled(
            scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.narration.worker-interval-ms:3000}",
            initialDelayString = "3000")
    public void scheduledRun() {
        workerRunner.dispatch(
                "narration-render", workerEnabled && !mqEnabled, ffmpegExecutor, this::runOnce);
    }

    public boolean runOnce() {
        RenderJob job = repository.claimRender().orElse(null);
        if (job == null) {
            return false;
        }
        return process(job, false);
    }

    public void runJob(String renderUid, String eventUid) {
        RenderJob job = repository.claimRenderByUid(renderUid, eventUid).orElse(null);
        if (job == null) {
            return;
        }
        process(job, true);
    }

    private boolean process(RenderJob job, boolean mqMode) {
        workerRunner.recordQueueWait("narration-render", job.queueWaitMs());

        try (JobLeaseRenewer.LeaseHandle ignored = leaseRenewer.register(
                "narration-render:" + job.id(),
                () -> repository.renewRenderLease(job.id(), job.fenceToken(), 900))) {
            if (!"READY".equals(job.mediaStatus()) || job.objectKey() == null) {
                repository.failRender(job, "MEDIA_NOT_READY", "素材尚未就绪");
                return true;
            }

            Path workDir = null;
            try {
                Snapshot snapshot = objectMapper.readValue(job.snapshotJson(), Snapshot.class);
                if (snapshot.segments() == null || snapshot.segments().isEmpty()) {
                    throw new IllegalStateException("解说脚本不能为空");
                }
                workDir = Files.createTempDirectory("vedioai-narration-");
                String source = fileStore.readableSource(job.objectKey());
                repository.updateRenderStage(job, "TTS");
                List<Path> voices = synthesize(snapshot, workDir);
                repository.updateRenderStage(job, "MIXING");
                Path output = workDir.resolve("narration.mp4");
                mix(source, voices, snapshot, job.audioCodec(), output);

                String objectKey = "exports/narration/" + job.renderUid() + "-" + job.fenceToken() + ".mp4";
                String fileName = "narration-" + job.mediaUid() + ".mp4";
                try (var input = Files.newInputStream(output)) {
                    FileStore.StoredObject stored = fileStore.storeExport(
                            objectKey, input, Files.size(output), "video/mp4");
                    if (!narrationService.completeRenderedArtifact(job, stored, fileName)) {
                        fileStore.delete(stored.objectKey());
                        return false;
                    }
                }
                log.info("narration_render_succeeded renderId={} segments={}",
                        job.renderUid(), snapshot.segments().size());
                return true;
            } catch (RetryableJobException exception) {
                throw exception;
            } catch (Exception exception) {
                if (mqMode && isRetryable(exception)) {
                    throw new RetryableJobException("解说渲染暂时失败", exception, job.fenceToken());
                }
                repository.failRender(job, "RENDER_FAILED", failureMessage(exception));
                log.warn("narration_render_failed renderId={} type={}",
                        job.renderUid(), exception.getClass().getSimpleName());
                return true;
            } finally {
                if (workDir != null) {
                    deleteQuietly(workDir);
                }
            }
        }
    }

    private static boolean isRetryable(Exception exception) {
        return exception instanceof IOException || ModelRateLimitException.isRateLimit(exception);
    }

    List<Path> synthesize(Snapshot snapshot, Path workDir) {
        List<NarrationSegment> segments = snapshot.segments();
        String voice = NarrationVoice.providerVoice(
                snapshot.voice(), properties.getTtsModel());
        int parallelism = Math.max(1, properties.getTtsParallelism());
        Path[] files = new Path[segments.size()];

        if (segments.size() == 1 || parallelism == 1) {
            for (int i = 0; i < segments.size(); i++) {
                files[i] = synthesizeOne(segments.get(i), i, voice, snapshot.speed(), workDir);
            }
            return Arrays.asList(files);
        }

        Semaphore permits = new Semaphore(parallelism);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Object startLock = new Object();
        List<CompletableFuture<Void>> started = new ArrayList<>(segments.size());
        List<CompletableFuture<Void>> futures = new ArrayList<>(segments.size());

        try {
            for (int i = 0; i < segments.size(); i++) {
                final int index = i;
                final NarrationSegment segment = segments.get(i);
                CompletableFuture<Void> future = new CompletableFuture<>();
                aiIoExecutor.execute(() -> {
                    synchronized (startLock) {
                        if (cancelled.get()) {
                            future.complete(null);
                            return;
                        }
                        started.add(future);
                    }
                    try {
                        boolean acquired = false;
                        try {
                            permits.acquire();
                            acquired = true;
                            if (!cancelled.get()) {
                                files[index] = synthesizeOne(
                                        segment, index, voice, snapshot.speed(), workDir);
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            cancelled.set(true);
                            throw new IllegalStateException("TTS 合成被中断", exception);
                        } catch (RuntimeException exception) {
                            cancelled.set(true);
                            throw exception;
                        } finally {
                            if (acquired) {
                                permits.release();
                            }
                        }
                        future.complete(null);
                    } catch (Throwable throwable) {
                        future.completeExceptionally(throwable);
                    }
                });
                futures.add(future);
            }
            CompletableFuture<Void> all = CompletableFuture.allOf(
                    futures.toArray(CompletableFuture[]::new));
            while (!all.isDone()) {
                try {
                    all.get(200, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Keep polling so shutdown interrupts are observed by join() otherwise ignoring them.
                } catch (ExecutionException ignored) {
                    break;
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("TTS 合成被中断", exception);
                }
            }
            all.join();
        } catch (RuntimeException exception) {
            List<CompletableFuture<Void>> inFlight;
            synchronized (startLock) {
                cancelled.set(true);
                inFlight = List.copyOf(started);
            }
            // Queued tasks that have not started observe cancelled and never touch workDir.
            if (!inFlight.isEmpty()) {
                CompletableFuture.allOf(inFlight.toArray(CompletableFuture[]::new))
                        .exceptionally(ignored -> null)
                        .join();
            }
            Throwable cause = exception instanceof CompletionException && exception.getCause() != null
                    ? exception.getCause()
                    : exception;
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("TTS 并行合成失败", cause);
        }
        return Arrays.asList(files);
    }

    private Path synthesizeOne(
            NarrationSegment segment,
            int index,
            String voice,
            double speed,
            Path workDir) {

        Path output = workDir.resolve(String.format(Locale.ROOT, "tts-%03d.mp3", index + 1));
        tts.synthesize(segment.text(), voice, speed, output);
        if (!Files.isRegularFile(output) || sizeQuietly(output) == 0) {
            throw new IllegalStateException("TTS 返回空音频");
        }
        return output;
    }

    private void mix(
            String source,
            List<Path> voices,
            Snapshot snapshot,
            String audioCodec,
            Path output) throws Exception {

        List<String> command = new ArrayList<>();
        command.add("ffmpeg");
        command.add("-y");
        command.add("-i");
        command.add(source);
        for (Path voice : voices) {
            command.add("-i");
            command.add(voice.toString());
        }

        List<String> filters = new ArrayList<>();
        for (int i = 0; i < voices.size(); i++) {
            long startMs = Math.max(0, snapshot.segments().get(i).startMs());
            filters.add(String.format(
                    Locale.ROOT,
                    "[%d:a]adelay=%d:all=1[a%d]",
                    i + 1,
                    startMs,
                    i + 1));
        }

        String narrationInput;
        if (voices.size() == 1) {
            narrationInput = "[a1]";
        } else {
            StringBuilder mix = new StringBuilder();
            for (int i = 1; i <= voices.size(); i++) {
                mix.append("[a").append(i).append(']');
            }
            mix.append("amix=inputs=").append(voices.size())
                    .append(":duration=longest:normalize=0[narr]");
            filters.add(mix.toString());
            narrationInput = "[narr]";
        }

        String outputLabel = "[aout]";
        if (audioCodec != null && !audioCodec.isBlank()) {
            filters.add(String.format(
                    Locale.ROOT,
                    "[0:a]volume=%ddB[orig]",
                    snapshot.duckingDb()));
            filters.add("[orig]" + narrationInput
                    + "amix=inputs=2:duration=first:normalize=0" + outputLabel);
        } else {
            outputLabel = narrationInput;
        }

        command.add("-filter_complex");
        command.add(String.join(";", filters));
        command.add("-map");
        command.add("0:v:0");
        command.add("-map");
        command.add(outputLabel);
        command.add("-c:v");
        command.add("copy");
        command.add("-c:a");
        command.add("aac");
        command.add("-b:a");
        command.add("192k");
        command.add("-movflags");
        command.add("+faststart");
        command.add("-shortest");
        command.add(output.toString());

        ProcessRunner.ProcessResult result = processRunner.runMedia(
                "ffmpeg-narration-mix", command, Duration.ofMinutes(20));
        if (!result.succeeded()) {
            throw new IllegalStateException("成片合成失败");
        }
    }

    private static long sizeQuietly(Path path) {
        try {
            return Files.size(path);
        } catch (IOException exception) {
            return 0;
        }
    }

    private static String failureMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return "解说成片生成失败";
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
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

    public record Snapshot(
            String voice,
            double speed,
            int duckingDb,
            List<NarrationSegment> segments) {
    }
}