package com.vedioai.server.common.mq;

public final class MqJobTypes {

    public static final String MEDIA_INGEST = "MEDIA_INGEST";
    public static final String ANALYSIS = "ANALYSIS";
    public static final String NARRATION_SCRIPT = "NARRATION_SCRIPT";
    public static final String NARRATION_RENDER = "NARRATION_RENDER";
    public static final String PUBLISH_BATCH = "PUBLISH_BATCH";
    public static final String STUDY_INDEX = "STUDY_INDEX";

    private MqJobTypes() {
    }
}