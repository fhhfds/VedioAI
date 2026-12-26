package com.vedioai.server.narration.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.narration.service.NarrationService;
import com.vedioai.server.common.async.JobLeaseRenewer;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.common.media.ProcessRunner;
import com.vedioai.server.media.storage.FileStore;
import com.vedioai.server.narration.config.NarrationProperties;
import com.vedioai.server.narration.domain.NarrationSegment;
import com.vedioai.server.narration.repository.NarrationRepository;
import com.vedioai.server.narration.tts.NarrationTts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NarrationRenderWorkerParallelTest {

    @TempDir
    Path tempDir;

    @Test
    void synthesizesSegmentsInParallelWithSemaphoreCapAndExactOrdering() throws Exception {
        NarrationProperties properties = new NarrationProperties();
        properties.setTtsParallelism(3);

        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        NarrationTts delayedTts = (text, voiceId, speed, output) -> {
            int current = active.incrementAndGet();
            peak.accumulateAndGet(current, Math::max);
            try {
                Thread.sleep(140);
                Files.writeString(output, "audio:" + text, StandardCharsets.UTF_8);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", exception);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            } finally {
                active.decrementAndGet();
            }
        };

        ExecutorService aiPool = Executors.newFixedThreadPool(6);
        try {
            NarrationRenderWorker worker = new NarrationRenderWorker(
                    mock(NarrationRepository.class),
                    delayedTts,
                    properties,
                    mock(FileStore.class),
                    mock(NarrationService.class),
                    new ObjectMapper(),
                    mock(ProcessRunner.class),
                    false,
                    mock(WorkerRunner.class),
                    mock(JobLeaseRenewer.class),
                    Runnable::run,
                    aiPool);

            List<NarrationSegment> segments = List.of(
                    new NarrationSegment("s1", 0, 1000, "第一段"),
                    new NarrationSegment("s2", 1000, 2000, "第二段"),
                    new NarrationSegment("s3", 2000, 3000, "第三段"),
                    new NarrationSegment("s4", 3000, 4000, "第四段"),
                    new NarrationSegment("s5", 4000, 5000, "第五段"),
                    new NarrationSegment("s6", 5000, 6000, "第六段"));
            NarrationRenderWorker.Snapshot snapshot =
                    new NarrationRenderWorker.Snapshot("doc", 1.0, -14, segments);

            long started = System.nanoTime();
            List<Path> files = worker.synthesize(snapshot, tempDir);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

            assertEquals(6, files.size());
            for (int i = 0; i < segments.size(); i++) {
                assertEquals(
                        "audio:" + segments.get(i).text(),
                        Files.readString(files.get(i), StandardCharsets.UTF_8));
            }
            assertTrue(peak.get() >= 2, "expected parallel execution, peak=" + peak.get());
            assertTrue(peak.get() <= 3, "semaphore cap violated, peak=" + peak.get());
            // Serial would take 6 * 140ms = 840ms; 3-way parallel should finish in ~280ms.
            assertTrue(elapsedMs < 650, "expected speedup over serial execution, elapsedMs=" + elapsedMs);
        } finally {
            aiPool.shutdownNow();
        }
    }

    @Test
    void waitsForAcceptedTasksBeforeFailingWhenExecutorRejectsSubmission() {
        NarrationProperties properties = new NarrationProperties();
        properties.setTtsParallelism(4);

        AtomicInteger calls = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        NarrationTts slowTts = (text, voiceId, speed, output) -> {
            calls.incrementAndGet();
            active.incrementAndGet();
            try {
                Thread.sleep(200);
                Files.writeString(output, "audio:" + text, StandardCharsets.UTF_8);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", exception);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            } finally {
                active.decrementAndGet();
            }
        };

        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        try {
            NarrationRenderWorker worker = new NarrationRenderWorker(
                    mock(NarrationRepository.class),
                    slowTts,
                    properties,
                    mock(FileStore.class),
                    mock(NarrationService.class),
                    new ObjectMapper(),
                    mock(ProcessRunner.class),
                    false,
                    mock(WorkerRunner.class),
                    mock(JobLeaseRenewer.class),
                    Runnable::run,
                    executor);

            List<NarrationSegment> segments = List.of(
                    new NarrationSegment("s1", 0, 1000, "一"),
                    new NarrationSegment("s2", 1000, 2000, "二"),
                    new NarrationSegment("s3", 2000, 3000, "三"),
                    new NarrationSegment("s4", 3000, 4000, "四"));
            NarrationRenderWorker.Snapshot snapshot =
                    new NarrationRenderWorker.Snapshot("doc", 1.0, -14, segments);

            assertThrows(
                    RejectedExecutionException.class,
                    () -> worker.synthesize(snapshot, tempDir));
            assertEquals(0, active.get(), "accepted TTS task must finish before synthesize returns");
            assertTrue(calls.get() <= 1, "queued canceled tasks should not call TTS");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failsFastWhenOneSegmentFails() {
        NarrationProperties properties = new NarrationProperties();
        properties.setTtsParallelism(2);

        NarrationTts failingTts = (text, voiceId, speed, output) -> {
            if ("坏段落".equals(text)) {
                throw new IllegalStateException("TTS 失败");
            }
            try {
                Thread.sleep(50);
                Files.writeString(output, "ok", StandardCharsets.UTF_8);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        };

        ExecutorService aiPool = Executors.newFixedThreadPool(4);
        try {
            NarrationRenderWorker worker = new NarrationRenderWorker(
                    mock(NarrationRepository.class),
                    failingTts,
                    properties,
                    mock(FileStore.class),
                    mock(NarrationService.class),
                    new ObjectMapper(),
                    mock(ProcessRunner.class),
                    false,
                    mock(WorkerRunner.class),
                    mock(JobLeaseRenewer.class),
                    Runnable::run,
                    aiPool);

            NarrationRenderWorker.Snapshot snapshot = new NarrationRenderWorker.Snapshot(
                    "doc",
                    1.0,
                    -14,
                    List.of(
                            new NarrationSegment("s1", 0, 1000, "正常"),
                            new NarrationSegment("s2", 1000, 2000, "坏段落"),
                            new NarrationSegment("s3", 2000, 3000, "后续")));

            IllegalStateException thrown = assertThrows(
                    IllegalStateException.class,
                    () -> worker.synthesize(snapshot, tempDir));
            assertEquals("TTS 失败", thrown.getMessage());
        } finally {
            aiPool.shutdownNow();
        }
    }
}
