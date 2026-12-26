package com.vedioai.server.common.cache;

public final class CacheKeys {

    private CacheKeys() {
    }

    public static String mediaDetail(String ownerId, String mediaId) {
        return "cache:media:detail:" + ownerId + ":" + mediaId;
    }

    public static String analysisRun(String ownerId, String analysisId) {
        return "cache:analysis:run:" + ownerId + ":" + analysisId;
    }
}