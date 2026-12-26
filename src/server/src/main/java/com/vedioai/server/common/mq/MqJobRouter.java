package com.vedioai.server.common.mq;

import com.vedioai.server.analysis.worker.AnalysisWorker;
import com.vedioai.server.media.worker.MediaIngestWorker;
import com.vedioai.server.narration.worker.NarrationRenderWorker;
import com.vedioai.server.narration.worker.NarrationScriptWorker;
import com.vedioai.server.publish.worker.PublishWorker;
import com.vedioai.server.study.worker.StudyIndexWorker;

import org.springframework.stereotype.Component;

@Component
public class MqJobRouter {

    private final MqDeliveryHook deliveryHook;
    private final MediaIngestWorker mediaIngestWorker;
    private final AnalysisWorker analysisWorker;
    private final NarrationScriptWorker narrationScriptWorker;
    private final NarrationRenderWorker narrationRenderWorker;
    private final PublishWorker publishWorker;
    private final StudyIndexWorker studyIndexWorker;

    public MqJobRouter(
            MqDeliveryHook deliveryHook,
            MediaIngestWorker mediaIngestWorker,
            AnalysisWorker analysisWorker,
            NarrationScriptWorker narrationScriptWorker,
            NarrationRenderWorker narrationRenderWorker,
            PublishWorker publishWorker,
            StudyIndexWorker studyIndexWorker) {

        this.deliveryHook = deliveryHook;
        this.mediaIngestWorker = mediaIngestWorker;
        this.analysisWorker = analysisWorker;
        this.narrationScriptWorker = narrationScriptWorker;
        this.narrationRenderWorker = narrationRenderWorker;
        this.publishWorker = publishWorker;
        this.studyIndexWorker = studyIndexWorker;
    }

    public void handle(MqJobMessage message, int attempt) {
        deliveryHook.beforeHandle(message, attempt);
        switch (message.jobType()) {
            case MqJobTypes.MEDIA_INGEST -> mediaIngestWorker.runJob(message.jobId(), message.eventId());
            case MqJobTypes.ANALYSIS -> analysisWorker.runJob(message.jobId(), message.eventId());
            case MqJobTypes.NARRATION_SCRIPT -> narrationScriptWorker.runJob(message.jobId(), message.eventId());
            case MqJobTypes.NARRATION_RENDER -> narrationRenderWorker.runJob(message.jobId(), message.eventId());
            case MqJobTypes.PUBLISH_BATCH -> publishWorker.runJob(message.jobId(), message.eventId());
            case MqJobTypes.STUDY_INDEX -> studyIndexWorker.runJob(message.jobId(), message.eventId());
            default -> throw new RetryableJobException("未知任务类型: " + message.jobType());
        }
    }

}
