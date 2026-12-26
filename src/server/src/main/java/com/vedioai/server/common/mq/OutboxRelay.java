package com.vedioai.server.common.mq;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.mq.MqOutboxRepository.OutboxEvent;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final MqOutboxRepository repository;
    private final RabbitTemplate rabbit;
    private final MqProperties properties;
    private final MqJobLifecycle lifecycle;
    private final Executor executor;
    private final MeterRegistry metrics;
    private final AtomicBoolean scanning = new AtomicBoolean();

    public OutboxRelay(MqOutboxRepository repository, RabbitTemplate rabbit, MqProperties properties,
            MqJobLifecycle lifecycle, @Qualifier("mqDispatchExecutor") Executor executor,
            MeterRegistry metrics) {
        this.repository = repository;
        this.rabbit = rabbit;
        this.properties = properties;
        this.lifecycle = lifecycle;
        this.executor = executor;
        this.metrics = metrics;
    }

    @Scheduled(scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.mq.outbox-relay-interval-ms:5000}", initialDelay = 1000)
    public void scheduledRun() {
        if (!properties.isEnabled() || !scanning.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    for (OutboxEvent event : repository.findDue(properties.getOutboxBatchSize())) {
                        dispatch(event);
                    }
                } finally {
                    scanning.set(false);
                }
            });
        } catch (RejectedExecutionException rejected) {
            scanning.set(false);
        }
    }

    @TransactionalEventListener
    public void onReady(OutboxService.Ready ready) {
        try {
            executor.execute(() -> repository.findByEventUid(ready.eventUid()).ifPresent(this::dispatch));
        } catch (RejectedExecutionException rejected) {
            log.debug("outbox_fast_dispatch_delayed eventUid={}", ready.eventUid());
        }
    }

    boolean dispatch(OutboxEvent event) {
        if (!repository.claim(event, Math.max(30_000, properties.getConfirmTimeoutMs() * 2))) {
            return false;
        }
        String reason;
        try {
            var message = MessageBuilder.withBody(event.payloadJson().getBytes(StandardCharsets.UTF_8))
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setMessageId(event.eventUid())
                    .setHeader(MqRoutes.HEADER_EVENT_ID, event.eventUid())
                    .build();
            var correlation = new CorrelationData(event.eventUid() + ":" + (event.claimToken() + 1));
            rabbit.send(event.exchangeName(), event.routingKey(), message, correlation);
            var confirm = correlation.getFuture().get(properties.getConfirmTimeoutMs(), TimeUnit.MILLISECONDS);
            var returned = correlation.getReturned();
            if (returned == null && confirm.ack()) {
                boolean sent = repository.markSent(event);
                metrics.counter("vedioai.mq.outbox", "result", sent ? "sent" : "lease_lost").increment();
                return sent;
            }
            reason = returned == null ? "NACK" : "RETURN_" + returned.getReplyCode();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception failure) {
            reason = failure.getClass().getSimpleName();
        }
        int attempt = event.attemptNo() + 1;
        boolean terminal = attempt >= properties.getOutboxMaxAttempts();
        int delay = (int) Math.min(300L, 5L * (1L << Math.min(attempt, 6)));
        lifecycle.publicationFailed(event, reason, delay, terminal);
        metrics.counter("vedioai.mq.outbox", "result", terminal ? "dead" : "retry").increment();
        log.warn("outbox_publish_failed eventUid={} route={} reason={} terminal={}",
                event.eventUid(), event.routingKey(), reason, terminal);
        return false;
    }
}
