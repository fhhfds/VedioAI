package com.vedioai.server.common.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

class ProcessRunnerTest {

    @Test
    void retainsOnlyBoundedTailBytesAndNeverDeadlocksOnLargeOutput() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ProcessRunner runner = new ProcessRunner(2, 1024, registry);

        // Emit ~120 KB to stderr, well above OS pipe buffer (64 KB) and our 1 KB tail buffer.
        ProcessRunner.ProcessResult result = runner.runMedia(
                "tail-test",
                List.of("bash", "-c",
                        "python3 -c 'import sys; sys.stderr.write(\"A\"*120000 + \"TAIL_MARKER_END\")'"),
                Duration.ofSeconds(10));

        assertTrue(result.succeeded());
        assertFalse(result.timedOut());
        assertEquals(1024, result.stderrTail().length());
        assertTrue(result.stderrTail().endsWith("TAIL_MARKER_END"));
        assertEquals(1L, registry.get("vedioai.process.duration")
                .tag("operation", "tail-test")
                .tag("outcome", "ok")
                .timer()
                .count());
    }

    @Test
    void forciblyTerminatesProcessOnTimeout() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ProcessRunner runner = new ProcessRunner(2, 1024, registry);

        long started = System.nanoTime();
        ProcessRunner.ProcessResult result = runner.runMedia(
                "timeout-test",
                List.of("sleep", "30"),
                Duration.ofMillis(200));
        long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertTrue(result.timedOut());
        assertFalse(result.succeeded());
        assertTrue(elapsedMs < 5_000, "process should be killed promptly, elapsedMs=" + elapsedMs);
        assertEquals(1L, registry.get("vedioai.process.duration")
                .tag("operation", "timeout-test")
                .tag("outcome", "timeout")
                .timer()
                .count());
    }

    @Test
    void enforcesSemaphoreConcurrencyLimit() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ProcessRunner runner = new ProcessRunner(2, 1024, registry);

        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<ProcessRunner.ProcessResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                tasks.add(() -> runner.runMedia(
                        "limit-test",
                        List.of("bash", "-c", "sleep 0.15"),
                        Duration.ofSeconds(5)));
            }
            long started = System.nanoTime();
            List<Future<ProcessRunner.ProcessResult>> futures = pool.invokeAll(tasks);
            for (Future<ProcessRunner.ProcessResult> future : futures) {
                assertTrue(future.get().succeeded());
            }
            long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            // 4 x 150ms with maxConcurrency=2 requires at least 2 waves (~300ms).
            assertTrue(elapsedMs >= 240, "expected >= 240ms for 2 waves, actual=" + elapsedMs);
            assertEquals(4L, registry.get("vedioai.process.duration")
                    .tag("operation", "limit-test")
                    .tag("outcome", "ok")
                    .timer()
                    .count());
            assertEquals(0, active.get() + peak.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void redactsQueryStringsFromPresignedUrls() {
        String raw = "Input #0, mov from 'http://127.0.0.1:9000/bucket/obj?X-Amz-Signature=secret123&X-Amz-Expires=600': failed";
        String sanitized = ProcessRunner.sanitize(raw);
        assertFalse(sanitized.contains("secret123"));
        assertTrue(sanitized.contains("http://127.0.0.1:9000/bucket/obj?<redacted>"));
    }
}
