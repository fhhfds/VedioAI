package com.vedioai.server.common.mq;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "vedioai.mq")
public class MqProperties {

    private boolean enabled = false;
    private String exchange = MqRoutes.EXCHANGE;
    private List<Duration> retryDelays = List.of(
            Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofSeconds(300));
    private long outboxRelayIntervalMs = 5000;
    private int outboxBatchSize = 50;
    private int outboxMaxAttempts = 10;
    private long leaseSweepIntervalMs = 300000;
    private long confirmTimeoutMs = 5000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getExchange() {
        return exchange;
    }

    public void setExchange(String exchange) {
        this.exchange = exchange;
    }

    public List<Duration> getRetryDelays() {
        return retryDelays;
    }

    public void setRetryDelays(List<Duration> retryDelays) {
        this.retryDelays = retryDelays;
    }

    public long getOutboxRelayIntervalMs() {
        return outboxRelayIntervalMs;
    }

    public void setOutboxRelayIntervalMs(long outboxRelayIntervalMs) {
        this.outboxRelayIntervalMs = outboxRelayIntervalMs;
    }

    public int getOutboxBatchSize() {
        return outboxBatchSize;
    }

    public void setOutboxBatchSize(int outboxBatchSize) {
        this.outboxBatchSize = outboxBatchSize;
    }

    public int getOutboxMaxAttempts() {
        return outboxMaxAttempts;
    }

    public void setOutboxMaxAttempts(int outboxMaxAttempts) {
        this.outboxMaxAttempts = outboxMaxAttempts;
    }

    public long getLeaseSweepIntervalMs() {
        return leaseSweepIntervalMs;
    }

    public void setLeaseSweepIntervalMs(long leaseSweepIntervalMs) {
        this.leaseSweepIntervalMs = leaseSweepIntervalMs;
    }

    public long getConfirmTimeoutMs() {
        return confirmTimeoutMs;
    }

    public void setConfirmTimeoutMs(long confirmTimeoutMs) {
        this.confirmTimeoutMs = confirmTimeoutMs;
    }
}