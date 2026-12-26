package com.vedioai.server.study.exception;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.api.ApiErrorResponse;
import com.vedioai.server.common.ratelimit.RateLimitExceededException;
import com.vedioai.server.common.ratelimit.RateLimitUnavailableException;
import com.vedioai.server.common.web.TraceIdFilter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

/**
 * Writes JSON error envelopes directly to the servlet response so SSE endpoints
 * (Accept: text/event-stream) never degrade into HTTP 406 on validation/conflict/rate-limit errors.
 */
@RestControllerAdvice(basePackages = "com.vedioai.server.study")
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
public class StudyExceptionHandler {

    private final ObjectMapper objectMapper;

    public StudyExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @ExceptionHandler(StudyApiException.class)
    public void study(
            HttpServletRequest request,
            HttpServletResponse response,
            StudyApiException exception) throws IOException {

        writeJson(
                request,
                response,
                exception.getStatus(),
                exception.getCode(),
                exception.getMessage(),
                exception.getDetails(),
                null);
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public void rateLimited(
            HttpServletRequest request,
            HttpServletResponse response,
            RateLimitExceededException exception) throws IOException {

        writeJson(
                request,
                response,
                HttpStatus.TOO_MANY_REQUESTS,
                "RATE_LIMITED",
                exception.getMessage(),
                null,
                Long.toString(exception.getRetryAfterSeconds()));
    }

    @ExceptionHandler(RateLimitUnavailableException.class)
    public void rateLimitUnavailable(
            HttpServletRequest request,
            HttpServletResponse response,
            RateLimitUnavailableException exception) throws IOException {

        writeJson(
                request,
                response,
                HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                exception.getMessage(),
                null,
                null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public void validation(
            HttpServletRequest request,
            HttpServletResponse response,
            MethodArgumentNotValidException exception) throws IOException {

        Map<String, String> details = new LinkedHashMap<>();
        exception.getBindingResult().getFieldErrors().forEach(error ->
                details.putIfAbsent(error.getField(), error.getDefaultMessage()));
        writeJson(
                request,
                response,
                HttpStatus.BAD_REQUEST,
                "INVALID_ARGUMENT",
                "请求参数不正确",
                details,
                null);
    }

    @ExceptionHandler({
            ConstraintViolationException.class,
            HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class
    })
    public void badRequest(
            HttpServletRequest request,
            HttpServletResponse response,
            Exception exception) throws IOException {

        writeJson(
                request,
                response,
                HttpStatus.BAD_REQUEST,
                "INVALID_ARGUMENT",
                "请求参数不正确",
                null,
                null);
    }

    private void writeJson(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String code,
            String message,
            Object details,
            String retryAfterSeconds) throws IOException {

        if (response.isCommitted()) {
            return;
        }
        response.resetBuffer();
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        if (retryAfterSeconds != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, retryAfterSeconds);
        }
        ApiErrorResponse payload = new ApiErrorResponse(
                new ApiErrorResponse.ErrorBody(code, message, details),
                TraceIdFilter.traceId(request));
        objectMapper.writeValue(response.getWriter(), payload);
        response.getWriter().flush();
    }
}
