package com.vedioai.server.common.async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.vedioai.server.common.web.TraceIdFilter;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

class ExecutorIsolationTest {

    @Test
    void fastSchedulerRemainsResponsiveWhenFfmpegPoolIsSaturated() throws Exception {
        ExecutorConfig config = new ExecutorConfig();
        ThreadPoolTaskScheduler fastScheduler = config.fastTaskScheduler(2);
        ThreadPoolTaskExecutor ffmpegExecutor = config.ffmpegExecutor(2, 2, 16);
        try {
            CountDownLatch ffmpegBusy = new CountDownLatch(2);
            CountDownLatch releaseFfmpeg = new CountDownLatch(1);

            for (int i = 0; i < 2; i++) {
                ffmpegExecutor.execute(() -> {
                    ffmpegBusy.countDown();
                    try {
                        releaseFfmpeg.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(ffmpegBusy.await(3, TimeUnit.SECONDS));

            CountDownLatch fastRan = new CountDownLatch(1);
            long started = System.nanoTime();
            fastScheduler.schedule(fastRan::countDown, Instant.now());

            assertTrue(fastRan.await(1, TimeUnit.SECONDS),
                    "fastTaskScheduler must not be blocked by saturated ffmpegExecutor");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(elapsedMs < 1_000);

            releaseFfmpeg.countDown();
        } finally {
            ffmpegExecutor.shutdown();
            fastScheduler.shutdown();
        }
    }

    @Test
    void workerRunnerDispatchPropagatesMdcAndEnforcesInFlightGuard() throws Exception {
        ExecutorConfig config = new ExecutorConfig();
        ThreadPoolTaskExecutor aiExecutor = config.aiIoExecutor(2, 2, 8);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        WorkerRunner runner = new WorkerRunner(registry);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<String> seenTraceId = new AtomicReference<>();

            runner.dispatch("analysis", true, aiExecutor, () -> {
                seenTraceId.set(MDC.get(TraceIdFilter.MDC_KEY));
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                } finally {
                    finished.countDown();
                }
                return true;
            });

            assertTrue(entered.await(3, TimeUnit.SECONDS));
            // Overlapping tick must be skipped immediately without queuing another run.
            runner.dispatch("analysis", true, aiExecutor, () -> true);
            release.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));

            // Allow finally block in WorkerRunner to complete.
            long deadline = System.currentTimeMillis() + 2_000;
            while (registry.counter("vedioai.worker.runs", "worker", "analysis", "outcome", "processed").count() < 1.0
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertNotNull(seenTraceId.get());
            assertTrue(seenTraceId.get().startsWith("analysis-"));
            assertEquals(1.0, registry.counter(
                    "vedioai.worker.runs", "worker", "analysis", "outcome", "processed").count());
            assertEquals(1.0, registry.counter(
                    "vedioai.worker.runs", "worker", "analysis", "outcome", "skipped").count());
        } finally {
            aiExecutor.shutdown();
        }
    }

    @Test
    void mdcTaskDecoratorPropagatesAndCleansUpContext() throws Exception {
        ExecutorConfig config = new ExecutorConfig();
        ThreadPoolTaskExecutor aiExecutor = config.aiIoExecutor(1, 1, 4);
        try {
            AtomicReference<String> observed = new AtomicReference<>();
            AtomicReference<String> afterClean = new AtomicReference<>("unset");
            CountDownLatch first = new CountDownLatch(1);
            CountDownLatch second = new CountDownLatch(1);

            MDC.put(TraceIdFilter.MDC_KEY, "req-12345");
            try {
                aiExecutor.execute(() -> {
                    observed.set(MDC.get(TraceIdFilter.MDC_KEY));
                    first.countDown();
                });
            } finally {
                MDC.remove(TraceIdFilter.MDC_KEY);
            }

            assertTrue(first.await(3, TimeUnit.SECONDS));
            assertEquals("req-12345", observed.get());

            aiExecutor.execute(() -> {
                afterClean.set(MDC.get(TraceIdFilter.MDC_KEY));
                second.countDown();
            });
            assertTrue(second.await(3, TimeUnit.SECONDS));
            assertNull(afterClean.get());
        } finally {
            aiExecutor.shutdown();
        }
    }
}
