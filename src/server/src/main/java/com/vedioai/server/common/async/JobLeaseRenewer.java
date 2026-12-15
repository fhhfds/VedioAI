package com.vedioai.server.common.async;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Renews database job leases while a long-running worker is still executing.
 */
@Component
public class JobLeaseRenewer {

    private static final Logger log = LoggerFactory.getLogger(JobLeaseRenewer.class);

    private final ScheduledExecutorService scheduler;
    private final long intervalMs;

    public JobLeaseRenewer(
            @Value("${vedioai.worker.lease-renew-interval-ms:60000}") long intervalMs) {

        this.intervalMs = Math.max(100, intervalMs);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "lease-renewer");
            thread.setDaemon(true);
            return thread;
        });
    }

    public LeaseHandle register(String key, BooleanSupplier renew) {
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                () -> {
                    try {
                        if (!renew.getAsBoolean()) {
                            log.warn("worker_lease_renew_rejected key={}", key);
                        }
                    } catch (RuntimeException exception) {
                        log.warn("worker_lease_renew_failed key={} type={}",
                                key, exception.getClass().getSimpleName());
                    }
                },
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    public interface LeaseHandle extends AutoCloseable {
        @Override
        void close();
    }
}