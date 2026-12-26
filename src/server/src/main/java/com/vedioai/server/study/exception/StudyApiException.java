package com.vedioai.server.study.exception;

import org.springframework.http.HttpStatus;

public class StudyApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Object details;

    public StudyApiException(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    public StudyApiException(HttpStatus status, String code, String message, Object details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public Object getDetails() {
        return details;
    }
}
