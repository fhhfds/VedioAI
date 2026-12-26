package com.vedioai.server.common.idempotency;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.identity.CurrentActorProvider;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class IdempotencyAspect {

    private static final Pattern KEY = Pattern.compile("[\\x20-\\x7E]{16,128}");

    private final TaskIdempotencyRepository repository;
    private final CurrentActorProvider actors;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meters;
    private final TransactionTemplate transactions;

    public IdempotencyAspect(TaskIdempotencyRepository repository, CurrentActorProvider actors,
            ObjectMapper objectMapper, MeterRegistry meters, PlatformTransactionManager transactions) {
        this.repository = repository;
        this.actors = actors;
        this.objectMapper = objectMapper;
        this.meters = meters;
        this.transactions = new TransactionTemplate(transactions);
    }

    @Around("@annotation(operation)")
    public Object around(ProceedingJoinPoint joinPoint, Idempotent operation) throws Throwable {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return joinPoint.proceed();
        }
        String key = attributes.getRequest().getHeader("Idempotency-Key");
        if (key == null || key.isBlank()) {
            return joinPoint.proceed();
        }
        if (!KEY.matcher(key).matches()) {
            throw new IdempotencyException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT",
                    "Idempotency-Key 必须为 16–128 个可打印 ASCII 字符");
        }
        String owner = actors.requireCurrentActor().ownerId();
        String name = operation.operation();
        String hash = requestHash(joinPoint);
        try {
            return transactions.execute(transaction -> {
                var stored = repository.lock(owner, name, key, hash);
                if (!stored.hash().equals(hash)) {
                    throw new IdempotencyException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                            "Idempotency-Key 已被不同请求使用");
                }
                if (stored.status() != null) {
                    meters.counter("vedioai.idempotency", "result", "replay").increment();
                    return ResponseEntity.status(stored.status())
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Cache-Control", "no-store")
                            .body(stored.body());
                }
                try {
                    Object result = joinPoint.proceed();
                    int status = 200;
                    Object body = result;
                    if (result instanceof ResponseEntity<?> response) {
                        status = response.getStatusCode().value();
                        body = response.getBody();
                    }
                    if (status < 200 || status >= 300) {
                        transaction.setRollbackOnly();
                        return result;
                    }
                    repository.complete(owner, name, key, status, objectMapper.writeValueAsString(body));
                    meters.counter("vedioai.idempotency", "result", "acquired").increment();
                    return result;
                } catch (Throwable failure) {
                    throw new RequestFailed(failure);
                }
            });
        } catch (RequestFailed failure) {
            throw failure.getCause();
        }
    }

    private String requestHash(ProceedingJoinPoint joinPoint) throws Exception {
        List<Object> request = new ArrayList<>();
        request.add(joinPoint.getSignature().getName());
        for (Object arg : joinPoint.getArgs()) {
            if (!(arg instanceof ServletRequest) && !(arg instanceof ServletResponse)) {
                request.add(arg);
            }
        }
        byte[] json = objectMapper.writeValueAsBytes(request);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
    }

    private static final class RequestFailed extends RuntimeException {
        private RequestFailed(Throwable cause) {
            super(cause);
        }
    }
}
