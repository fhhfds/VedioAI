package com.vedioai.server.media.exception;

public class MediaProbeException extends RuntimeException {

    private final String code;

    public MediaProbeException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}