package com.vedioai.server.common.async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

class WorkerRunnerTest {

    @Test
    void skipsOverlappingRunsAndRecordsMetrics() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        WorkerRunner runner = new WorkerRunner(registry);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread first = new Thread(() -> runner.run("demo", true, () -> {
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return true;
        }));
        first.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        release.countDown();
        first.join(5000);

        assertEquals(0.0, registry.counter(
                "vedioai.worker.runs", "worker", "demo", "outcome", "skipped").count());
        double processed = registry.get("vedioai.worker.runs")
                .tag("worker", "demo")
                .tag("outcome", "processed")
                .counter()
                .count();
        assertEquals(1.0, processed);
        assertEquals(1, registry.get("vedioai.worker.duration")
                .tag("worker", "demo")
                .timer()
                .count());

        assertThrows(IllegalStateException.class, () -> runner.run("demo", true, () -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(1.0, registry.get("vedioai.worker.runs")
                .tag("worker", "demo")
                .tag("outcome", "error")
                .counter()
                .count());
    }

    @Test
    void recordsSkippedWhenGuardIsHeld() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        WorkerRunner runner = new WorkerRunner(registry);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread first = new Thread(() -> runner.run("demo", true, () -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return true;
        }));
        first.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        runner.run("demo", true, () -> true);
        release.countDown();
        first.join(5000);

        assertEquals(1.0, registry.get("vedioai.worker.runs")
                .tag("worker", "demo")
                .tag("outcome", "skipped")
                .counter()
                .count());
    }
}