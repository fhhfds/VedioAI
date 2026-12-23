package com.vedioai.server.narration.exception;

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
public class NarrationExceptionHandler {

    @ExceptionHandler(NarrationApiException.class)
    public ResponseEntity<ApiErrorResponse> narration(
            HttpServletRequest request,
            NarrationApiException exception) {

        return ResponseEntity.status(exception.getStatus())
                .body(new ApiErrorResponse(
                        new ApiErrorResponse.ErrorBody(
                                exception.getCode(), exception.getMessage(), null),
                        TraceIdFilter.traceId(request)));
    }
}