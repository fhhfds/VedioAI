package com.vedioai.server.common.ratelimit;

public class RateLimitUnavailableException extends RuntimeException {

    public RateLimitUnavailableException() {
        super("限流服务暂不可用");
    }
}