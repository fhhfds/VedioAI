package com.vedioai.server.common.mq;

import java.util.ArrayList;
import java.util.List;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(prefix = "vedioai.mq", name = "enabled", havingValue = "true")
public class MqTopologyConfig {

    @Bean
    public DirectExchange jobsExchange(MqProperties properties) {
        return new DirectExchange(properties.getExchange(), true, false);
    }

    @Bean
    public Declarables mqDeclarables(MqProperties properties) {
        DirectExchange exchange = jobsExchange(properties);
        List<org.springframework.amqp.core.Declarable> declarables = new ArrayList<>();

        addQueue(declarables, exchange, MqRoutes.QUEUE_MEDIA_INGEST, MqRoutes.MEDIA_INGEST);
        addQueue(declarables, exchange, MqRoutes.QUEUE_AI_ANALYSIS, MqRoutes.AI_ANALYSIS);
        addQueue(declarables, exchange, MqRoutes.QUEUE_AI_GENERATE, MqRoutes.AI_GENERATE);
        addQueue(declarables, exchange, MqRoutes.QUEUE_MEDIA_EXPORT, MqRoutes.MEDIA_EXPORT);
        addQueue(declarables, exchange, MqRoutes.QUEUE_PUBLISH_BATCH, MqRoutes.PUBLISH_BATCH);
        addQueue(declarables, exchange, MqRoutes.QUEUE_STUDY_INDEX, MqRoutes.STUDY_INDEX);

        Queue dlq = new Queue(MqRoutes.QUEUE_JOBS_DLQ, true, false, false);
        declarables.add(dlq);
        declarables.add(BindingBuilder.bind(dlq).to(exchange).with(MqRoutes.JOBS_DLQ));

        List<java.time.Duration> delays = properties.getRetryDelays();
        for (int index = 0; index < delays.size(); index++) {
            String stage = retryStageName(index, delays.get(index));
            TopicExchange retryExchange = new TopicExchange(
                    retryExchangeName(stage), true, false);
            Queue retryQueue = new Queue(
                    retryQueueName(stage),
                    true,
                    false,
                    false,
                    java.util.Map.of(
                            "x-dead-letter-exchange", properties.getExchange()));
            declarables.add(retryExchange);
            declarables.add(retryQueue);
            declarables.add(BindingBuilder.bind(retryQueue).to(retryExchange).with("#"));
        }
        return new Declarables(declarables);
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory) {

        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setPrefetchCount(1);
        factory.setConcurrentConsumers(1);
        factory.setMaxConcurrentConsumers(2);
        factory.setMissingQueuesFatal(false);
        return factory;
    }

    public static String retryStageName(int index, java.time.Duration delay) {
        return switch (index) {
            case 0 -> "10s";
            case 1 -> "60s";
            case 2 -> "300s";
            default -> {
                long millis = delay.toMillis();
                yield millis % 1000 == 0 ? (millis / 1000) + "s" : millis + "ms";
            }
        };
    }

    public static String retryQueueName(String stage) {
        return "q.retry." + stage;
    }

    public static String retryExchangeName(String stage) {
        return "vedioai.retry." + stage + ".exchange";
    }

    private static void addQueue(
            List<org.springframework.amqp.core.Declarable> declarables,
            DirectExchange exchange,
            String queueName,
            String routingKey) {

        Queue queue = new Queue(queueName, true, false, false);
        Binding binding = BindingBuilder.bind(queue).to(exchange).with(routingKey);
        declarables.add(queue);
        declarables.add(binding);
    }
}