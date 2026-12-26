package com.vedioai.server.common.mq;

public class RetryableJobException extends RuntimeException {

    private final Long fenceToken;

    public RetryableJobException(String message) {
        this(message, null, null);
    }

    public RetryableJobException(String message, Throwable cause, Long fenceToken) {
        super(message, cause);
        this.fenceToken = fenceToken;
    }

    public Long fenceToken() {
        return fenceToken;
    }
}
