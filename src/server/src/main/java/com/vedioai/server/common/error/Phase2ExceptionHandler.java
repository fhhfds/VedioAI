package com.vedioai.server.common.error;

import com.vedioai.server.common.api.ApiErrorResponse;
import com.vedioai.server.common.idempotency.IdempotencyException;
import com.vedioai.server.common.ratelimit.RateLimitExceededException;
import com.vedioai.server.common.ratelimit.RateLimitUnavailableException;
import com.vedioai.server.common.web.TraceIdFilter;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class Phase2ExceptionHandler {

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ApiErrorResponse> rateLimited(
            HttpServletRequest request,
            RateLimitExceededException exception) {

        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(exception.getRetryAfterSeconds()))
                .body(error(request, "RATE_LIMITED", exception.getMessage()));
    }

    @ExceptionHandler(RateLimitUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> rateLimitUnavailable(
            HttpServletRequest request,
            RateLimitUnavailableException exception) {

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(error(request, "SERVICE_UNAVAILABLE", exception.getMessage()));
    }

    @ExceptionHandler(IdempotencyException.class)
    public ResponseEntity<ApiErrorResponse> idempotency(
            HttpServletRequest request,
            IdempotencyException exception) {

        return ResponseEntity.status(exception.getStatus())
                .body(error(request, exception.getCode(), exception.getMessage()));
    }

    private static ApiErrorResponse error(
            HttpServletRequest request,
            String code,
            String message) {

        return new ApiErrorResponse(
                new ApiErrorResponse.ErrorBody(code, message, null),
                TraceIdFilter.traceId(request));
    }
}