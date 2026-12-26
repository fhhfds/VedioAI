package com.vedioai.server.common.mq;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OutboxService {

    private final MqOutboxRepository repository;
    private final MqJobState jobs;
    private final MqProperties properties;
    private final ObjectMapper mapper;
    private final ApplicationEventPublisher events;

    public OutboxService(MqOutboxRepository repository, MqJobState jobs, MqProperties properties,
            ObjectMapper mapper, ApplicationEventPublisher events) {
        this.repository = repository;
        this.jobs = jobs;
        this.properties = properties;
        this.mapper = mapper;
        this.events = events;
    }

    @Transactional
    public void enqueue(String route, String jobType, String jobId) {
        if (!properties.isEnabled()) {
            return;
        }
        var type = MqJobState.Type.find(jobType);
        String eventId = "evt_" + UUID.randomUUID();
        LocalDateTime due = jobs.now();
        jobs.bind(type, jobId, eventId, due, properties.getRetryDelays().size() + 1);
        store(route, new MqJobMessage(eventId, jobType, jobId), 0, due, true);
    }

    void store(String route, MqJobMessage message, int attempt, LocalDateTime due, boolean immediate) {
        try {
            String payload = mapper.writeValueAsString(Map.of(
                    "eventId", message.eventId(), "jobType", message.jobType(),
                    "jobId", message.jobId(), "attempt", attempt));
            repository.insert(message.eventId(), properties.getExchange(), route, payload, due);
            if (immediate) {
                events.publishEvent(new Ready(message.eventId()));
            }
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize job event", exception);
        }
    }

    record Ready(String eventUid) {
    }
}
