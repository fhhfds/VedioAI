package com.vedioai.server.common.mq;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.vedioai.server.common.mq.MqOutboxRepository.OutboxEvent;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

class OutboxRelayTest {

    private final MqOutboxRepository repository = mock(MqOutboxRepository.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final MqJobLifecycle lifecycle = mock(MqJobLifecycle.class);
    private final MqProperties properties = new MqProperties();
    private final OutboxEvent event = new OutboxEvent(1, "evt", "test.exchange",
            "jobs.test", "{}", 0, "PENDING", 0);
    private final OutboxRelay relay = new OutboxRelay(repository, rabbit, properties,
            lifecycle, Runnable::run, new SimpleMeterRegistry());

    @Test
    void nackDoesNotMarkEventSent() {
        when(repository.claim(eq(event), anyLong())).thenReturn(true);
        doAnswer(invocation -> {
            CorrelationData data = invocation.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(false, "test"));
            return null;
        }).when(rabbit).send(eq(event.exchangeName()), eq(event.routingKey()),
                any(Message.class), any(CorrelationData.class));

        assertFalse(relay.dispatch(event));
        verify(repository, never()).markSent(event);
        verify(lifecycle).publicationFailed(event, "NACK", 10, false);
    }

    @Test
    void timeoutKeepsTheEventRecoverable() {
        properties.setConfirmTimeoutMs(5);
        when(repository.claim(eq(event), anyLong())).thenReturn(true);

        assertFalse(relay.dispatch(event));
        verify(repository, never()).markSent(event);
        verify(lifecycle).publicationFailed(event, "TimeoutException", 10, false);
    }

    @Test
    void relayWithoutTheDatabaseClaimDoesNotPublish() {
        assertFalse(relay.dispatch(event));
        verify(rabbit, never()).send(eq(event.exchangeName()), eq(event.routingKey()),
                any(Message.class), any(CorrelationData.class));
    }
}
