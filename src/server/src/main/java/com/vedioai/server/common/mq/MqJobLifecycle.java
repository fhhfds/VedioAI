package com.vedioai.server.common.mq;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.mq.MqJobState.Job;
import com.vedioai.server.common.mq.MqJobState.Type;
import com.vedioai.server.common.mq.MqOutboxRepository.OutboxEvent;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MqJobLifecycle {

    private final MqJobState jobs;
    private final MqOutboxRepository repository;
    private final OutboxService outbox;
    private final MqDeadLetterService deadLetters;
    private final MqProperties properties;
    private final ObjectMapper mapper;

    public MqJobLifecycle(MqJobState jobs, MqOutboxRepository repository, OutboxService outbox,
            MqDeadLetterService deadLetters, MqProperties properties, ObjectMapper mapper) {
        this.jobs = jobs;
        this.repository = repository;
        this.outbox = outbox;
        this.deadLetters = deadLetters;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Transactional
    public void retry(MqJobMessage message, int attempt, Long fence) {
        Type type = Type.find(message.jobType());
        Job job = jobs.lock(type, message.jobId());
        if (!current(job, message.eventId())) {
            return;
        }
        boolean ownsAttempt = fence == null ? job.queued() && job.due()
                : type.running.equals(job.status()) && job.fence() == fence && !job.expired();
        if (ownsAttempt) {
            schedule(type, message, attempt, job);
        }
    }

    private void schedule(Type type, MqJobMessage message, int attempt, Job job) {
        var now = jobs.now();
        if (attempt >= properties.getRetryDelays().size() || job.attempts() >= job.maxAttempts()) {
            deadLetters.markFailed(message);
            outbox.store(MqRoutes.JOBS_DLQ, successor(message, "dead"), attempt + 1, now, true);
            return;
        }
        MqJobMessage retry = successor(message, "retry");
        var due = now.plus(properties.getRetryDelays().get(attempt));
        jobs.release(type, message.jobId(), retry.eventId(), due);
        outbox.store(type.route, retry, attempt + 1, due, false);
    }

    @Transactional
    public void publicationFailed(OutboxEvent event, String reason, int delay, boolean terminal) {
        if (!terminal || MqRoutes.JOBS_DLQ.equals(event.routingKey())) {
            repository.markFailed(event, reason, delay, terminal);
            return;
        }
        MqJobMessage message = decode(event);
        Type type = Type.find(message.jobType());
        Job job = type == null ? null : jobs.lock(type, message.jobId());
        if (repository.markFailed(event, reason, delay, true)
                && current(job, event.eventUid()) && job.queued() && job.due()) {
            deadLetters.markPublishFailed(message);
        }
    }

    @Transactional
    public void recover(Type type, String uid) {
        Job job = jobs.lock(type, uid);
        if (job == null) {
            return;
        }
        OutboxEvent event = job.eventUid() == null ? null : repository.findByEventUid(job.eventUid()).orElse(null);
        if (type.running.equals(job.status()) && job.expired()) {
            MqJobMessage message = event == null
                    ? new MqJobMessage("legacy-" + uid + "-" + job.fence(), type.jobType, uid)
                    : decode(event);
            int attempt = event == null ? 0 : attempt(event);
            if (type.canCallModel()) {
                deadLetters.markExecutionUnknown(message);
                outbox.store(MqRoutes.JOBS_DLQ, successor(message, "unknown"), attempt, jobs.now(), true);
            } else {
                schedule(type, message, attempt, job);
            }
        } else if (properties.isEnabled() && job.queued() && job.due()) {
            if (event == null) {
                outbox.enqueue(type.route, type.jobType, uid);
            } else if ("SENT".equals(event.status())) {
                repository.replaySent(event.eventUid());
            } else if ("DEAD".equals(event.status())) {
                deadLetters.markPublishFailed(decode(event));
            }
        }
    }

    private static boolean current(Job job, String eventUid) {
        return job != null && (job.eventUid() == null || job.eventUid().equals(eventUid));
    }

    private static MqJobMessage successor(MqJobMessage message, String action) {
        String eventId = "evt_" + UUID.nameUUIDFromBytes(
                (message.eventId() + ":" + action).getBytes(StandardCharsets.UTF_8));
        return new MqJobMessage(eventId, message.jobType(), message.jobId());
    }

    private MqJobMessage decode(OutboxEvent event) {
        try {
            var json = mapper.readTree(event.payloadJson());
            return new MqJobMessage(event.eventUid(), json.path("jobType").asText(), json.path("jobId").asText());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid job outbox payload", exception);
        }
    }

    private int attempt(OutboxEvent event) {
        try {
            return mapper.readTree(event.payloadJson()).path("attempt").asInt(0);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Invalid job outbox attempt", exception);
        }
    }
}
