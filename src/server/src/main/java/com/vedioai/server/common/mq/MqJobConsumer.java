package com.vedioai.server.common.mq;

import java.io.IOException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "vedioai.mq", name = "enabled", havingValue = "true")
public class MqJobConsumer {

    private static final Logger log = LoggerFactory.getLogger(MqJobConsumer.class);

    private final ObjectMapper objectMapper;
    private final MqJobLifecycle lifecycle;
    private final MqJobRouter router;

    public MqJobConsumer(
            ObjectMapper objectMapper,
            MqJobLifecycle lifecycle,
            MqJobRouter router) {

        this.objectMapper = objectMapper;
        this.lifecycle = lifecycle;
        this.router = router;
    }

    @RabbitListener(
            id = "mediaIngestConsumer",
            queues = MqRoutes.QUEUE_MEDIA_INGEST,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "1-2")
    public void onMediaIngest(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.MEDIA_INGEST);
    }

    @RabbitListener(
            id = "aiAnalysisConsumer",
            queues = MqRoutes.QUEUE_AI_ANALYSIS,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "2-4")
    public void onAiAnalysis(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.AI_ANALYSIS);
    }

    @RabbitListener(
            id = "aiGenerateConsumer",
            queues = MqRoutes.QUEUE_AI_GENERATE,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "2-4")
    public void onAiGenerate(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.AI_GENERATE);
    }

    @RabbitListener(
            id = "mediaExportConsumer",
            queues = MqRoutes.QUEUE_MEDIA_EXPORT,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "1-2")
    public void onMediaExport(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.MEDIA_EXPORT);
    }

    @RabbitListener(
            id = "publishBatchConsumer",
            queues = MqRoutes.QUEUE_PUBLISH_BATCH,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "1-2")
    public void onPublishBatch(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.PUBLISH_BATCH);
    }

    @RabbitListener(
            id = "studyIndexConsumer",
            queues = MqRoutes.QUEUE_STUDY_INDEX,
            autoStartup = "${vedioai.mq.enabled:false}",
            concurrency = "1-2")
    public void onStudyIndex(Channel channel, Message message) throws IOException {
        consume(channel, message, MqRoutes.STUDY_INDEX);
    }

    private void consume(Channel channel, Message message, String routingKey) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        MqJobMessage job;
        int attempt;
        try {
            JsonNode payload = objectMapper.readTree(message.getBody());
            job = new MqJobMessage(payload.path("eventId").asText(), payload.path("jobType").asText(),
                    payload.path("jobId").asText());
            var type = MqJobState.Type.find(job.jobType());
            if (type == null || !type.route.equals(routingKey) || job.eventId().isBlank() || job.jobId().isBlank()) {
                log.warn("mq_job_ignored type={} messageId={}", job.jobType(),
                        message.getMessageProperties().getMessageId());
                channel.basicAck(tag, false);
                return;
            }
            Object legacy = message.getMessageProperties().getHeader(MqRoutes.HEADER_ATTEMPT);
            attempt = Math.max(0, payload.path("attempt").asInt(legacy instanceof Number number ? number.intValue() : 0));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            log.warn("mq_invalid_delivery messageId={}", message.getMessageProperties().getMessageId());
            channel.basicAck(tag, false);
            return;
        }

        try {
            try {
                router.handle(job, attempt);
            } catch (RetryableJobException retryable) {
                lifecycle.retry(job, attempt, retryable.fenceToken());
            }
        } catch (RuntimeException failure) {
            log.warn("mq_delivery_handoff_failed jobType={} jobId={} reason={}",
                    job.jobType(), job.jobId(), failure.getClass().getSimpleName());
            channel.basicNack(tag, false, true);
            return;
        }
        channel.basicAck(tag, false);
    }
}
