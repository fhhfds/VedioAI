package com.vedioai.server.common.mq;

import org.springframework.stereotype.Component;

/**
 * Extension point invoked before a RabbitMQ job message is handled. Production uses the no-op
 * default; tests can supply a primary bean to inject simulated transient failures.
 */
@Component
public class MqDeliveryHook {

    public void beforeHandle(MqJobMessage message, int attempt) {
        // No-op in production.
    }
}