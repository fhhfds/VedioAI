package com.vedioai.server.common.mq;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;

class MqJobConsumerTest {

    private static final MqJobMessage JOB = new MqJobMessage("event-fixture", MqJobTypes.ANALYSIS, "analysis-fixture");

    private final MqJobRouter router = mock(MqJobRouter.class);
    private final MqJobLifecycle lifecycle = mock(MqJobLifecycle.class);
    private final Channel channel = mock(Channel.class);
    private final MqJobConsumer consumer = new MqJobConsumer(new ObjectMapper(), lifecycle, router);

    @Test
    void acknowledgesOnlyAfterDurableRetryHandoff() throws Exception {
        doThrow(new RetryableJobException("fixture")).when(router).handle(JOB, 0);
        deliver();

        var order = inOrder(router, lifecycle, channel);
        order.verify(router).handle(JOB, 0);
        order.verify(lifecycle).retry(JOB, 0, null);
        order.verify(channel).basicAck(21, false);
    }

    @Test
    void requestsRedeliveryWhenTheHandoffTransactionFails() throws Exception {
        doThrow(new RetryableJobException("fixture")).when(router).handle(JOB, 0);
        doThrow(new IllegalStateException("handoff was rolled back")).when(lifecycle).retry(any(), eq(0), isNull());

        deliver();

        verify(channel).basicNack(21, false, true);
        verify(channel, never()).basicAck(21, false);
    }

    private void deliver() throws Exception {
        var payload = """
                {"eventId":"event-fixture","jobType":"ANALYSIS","jobId":"analysis-fixture","attempt":0}
                """;
        consumer.onAiAnalysis(channel, MessageBuilder.withBody(payload.getBytes(StandardCharsets.UTF_8))
                .setDeliveryTag(21L).build());
    }
}
