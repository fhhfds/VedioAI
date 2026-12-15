package com.vedioai.server.common.async;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * Runs one scheduled worker tick with an in-flight guard and Micrometer metrics.
 */
@Component
public class WorkerRunner {

    private final MeterRegistry meterRegistry;
    private final ConcurrentHashMap<String, AtomicBoolean> inFlight = new ConcurrentHashMap<>();

    public WorkerRunner(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void run(String worker, boolean enabled, BooleanSupplier action) {
        if (!enabled) {
            return;
        }
        AtomicBoolean guard = inFlight.computeIfAbsent(worker, key -> new AtomicBoolean());
        if (!guard.compareAndSet(false, true)) {
            meterRegistry.counter("vedioai.worker.runs", "worker", worker, "outcome", "skipped")
                    .increment();
            return;
        }

        long startedNanos = System.nanoTime();
        try {
            boolean processed = action.getAsBoolean();
            String outcome = processed ? "processed" : "idle";
            meterRegistry.counter("vedioai.worker.runs", "worker", worker, "outcome", outcome)
                    .increment();
            if (processed) {
                meterRegistry.timer("vedioai.worker.duration", "worker", worker)
                        .record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
            }
        } catch (RuntimeException exception) {
            meterRegistry.counter("vedioai.worker.runs", "worker", worker, "outcome", "error")
                    .increment();
            meterRegistry.timer("vedioai.worker.duration", "worker", worker)
                    .record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
            throw exception;
        } finally {
            guard.set(false);
        }
    }

    public void recordQueueWait(String worker, long waitMillis) {
        meterRegistry.timer("vedioai.worker.queue.wait", "worker", worker)
                .record(Duration.ofMillis(Math.max(0, waitMillis)));
    }
}