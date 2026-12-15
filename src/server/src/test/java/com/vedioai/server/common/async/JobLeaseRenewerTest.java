package com.vedioai.server.common.async;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class JobLeaseRenewerTest {

    @Test
    void renewsUntilHandleIsClosed() throws Exception {
        JobLeaseRenewer renewer = new JobLeaseRenewer(100);
        AtomicInteger renewals = new AtomicInteger();
        try (JobLeaseRenewer.LeaseHandle ignored = renewer.register(
                "test:1", () -> {
                    renewals.incrementAndGet();
                    return true;
                })) {
            Thread.sleep(350);
            assertTrue(renewals.get() >= 2, "expected at least two renewals");
        }
        int atClose = renewals.get();
        Thread.sleep(150);
        assertTrue(renewals.get() <= atClose + 1, "renewal should stop after close");
        renewer.shutdown();
    }
}