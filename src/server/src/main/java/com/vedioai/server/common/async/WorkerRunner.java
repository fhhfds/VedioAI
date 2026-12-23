package com.vedioai.server.common.async;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.vedioai.server.common.web.TraceIdFilter;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Runs one scheduled worker tick with an in-flight guard, MDC traceId context,
 * isolated executor dispatch, and Micrometer metrics.
 */
@Component
public class WorkerRunner {

    private static final Logger log = LoggerFactory.getLogger(WorkerRunner.class);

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

        executeGuarded(worker, guard, action, true);
    }

    /**
     * Dispatches a worker tick onto an isolated executor so lightweight scheduling threads
     * never block on CPU-heavy FFmpeg or slow external AI I/O work.
     */
    public void dispatch(
            String worker,
            boolean enabled,
            Executor executor,
            BooleanSupplier action) {

        if (!enabled) {
            return;
        }
        AtomicBoolean guard = inFlight.computeIfAbsent(worker, key -> new AtomicBoolean());
        if (!guard.compareAndSet(false, true)) {
            meterRegistry.counter("vedioai.worker.runs", "worker", worker, "outcome", "skipped")
                    .increment();
            return;
        }

        try {
            executor.execute(() -> executeGuarded(worker, guard, action, false));
        } catch (RejectedExecutionException exception) {
            guard.set(false);
            meterRegistry.counter("vedioai.worker.runs", "worker", worker, "outcome", "rejected")
                    .increment();
            log.warn("worker_dispatch_rejected worker={}", worker);
        }
    }

    private void executeGuarded(
            String worker,
            AtomicBoolean guard,
            BooleanSupplier action,
            boolean rethrow) {

        long startedNanos = System.nanoTime();
        String previousTraceId = MDC.get(TraceIdFilter.MDC_KEY);
        String workerTraceId = worker + "-" + UUID.randomUUID().toString().substring(0, 8);
        MDC.put(TraceIdFilter.MDC_KEY, workerTraceId);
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
            if (rethrow) {
                throw exception;
            }
            log.warn("worker_execution_failed worker={} type={}",
                    worker, exception.getClass().getSimpleName(), exception);
        } finally {
            if (previousTraceId != null) {
                MDC.put(TraceIdFilter.MDC_KEY, previousTraceId);
            } else {
                MDC.remove(TraceIdFilter.MDC_KEY);
            }
            guard.set(false);
        }
    }

    public void recordQueueWait(String worker, long waitMillis) {
        meterRegistry.timer("vedioai.worker.queue.wait", "worker", worker)
                .record(Duration.ofMillis(Math.max(0, waitMillis)));
    }
}