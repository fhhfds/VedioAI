package com.vedioai.server.common.http;

public class ModelRateLimitException extends IllegalStateException {

    public ModelRateLimitException() {
        super("模型服务限流，请稍后重试");
    }

    public static void check(int status) {
        if (status == 429) {
            throw new ModelRateLimitException();
        }
    }

    public static boolean isRateLimit(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelRateLimitException) {
                return true;
            }
        }
        return false;
    }
}
