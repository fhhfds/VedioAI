package com.vedioai.server.publish.exception;

import com.vedioai.server.common.api.ApiErrorResponse;
import com.vedioai.server.common.web.TraceIdFilter;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class PublishExceptionHandler {

    @ExceptionHandler(PublishApiException.class)
    public ResponseEntity<ApiErrorResponse> publish(
            HttpServletRequest request,
            PublishApiException exception) {

        return ResponseEntity.status(exception.getStatus())
                .body(new ApiErrorResponse(
                        new ApiErrorResponse.ErrorBody(
                                exception.getCode(), exception.getMessage(), null),
                        TraceIdFilter.traceId(request)));
    }
}