package com.vedioai.server.common.mq;

public final class MqRoutes {

    public static final String EXCHANGE = "vedioai.jobs.exchange";

    public static final String MEDIA_INGEST = "media.ingest";
    public static final String AI_ANALYSIS = "ai.analysis";
    public static final String AI_GENERATE = "ai.generate";
    public static final String MEDIA_EXPORT = "media.export";
    public static final String PUBLISH_BATCH = "publish.batch";
    public static final String STUDY_INDEX = "study.index";
    public static final String JOBS_DLQ = "jobs.dlq";

    public static final String QUEUE_MEDIA_INGEST = "q.media.ingest";
    public static final String QUEUE_AI_ANALYSIS = "q.ai.analysis";
    public static final String QUEUE_AI_GENERATE = "q.ai.generate";
    public static final String QUEUE_MEDIA_EXPORT = "q.media.export";
    public static final String QUEUE_PUBLISH_BATCH = "q.publish.batch";
    public static final String QUEUE_STUDY_INDEX = "q.study.index";
    public static final String QUEUE_JOBS_DLQ = "q.jobs.dlq";

    public static final String HEADER_ATTEMPT = "x-vedioai-attempt";
    public static final String HEADER_EVENT_ID = "x-vedioai-event-id";

    private MqRoutes() {
    }
}