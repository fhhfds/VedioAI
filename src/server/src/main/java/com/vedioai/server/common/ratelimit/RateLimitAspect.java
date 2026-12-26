package com.vedioai.server.common.ratelimit;

import java.lang.reflect.Method;
import java.util.Locale;

import com.vedioai.server.common.identity.CurrentActorProvider;

import jakarta.servlet.http.HttpServletRequest;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class RateLimitAspect {

    private final RedisRateLimiter limiter;
    private final CurrentActorProvider currentActorProvider;

    public RateLimitAspect(
            RedisRateLimiter limiter,
            CurrentActorProvider currentActorProvider) {

        this.limiter = limiter;
        this.currentActorProvider = currentActorProvider;
    }

    @Around("(@annotation(com.vedioai.server.common.ratelimit.RateLimit)"
            + " || @annotation(com.vedioai.server.common.ratelimit.RateLimits))")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return joinPoint.proceed();
        }
        HttpServletRequest request = attributes.getRequest();
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        if (joinPoint.getTarget() != null) {
            method = AopUtils.getMostSpecificMethod(method, joinPoint.getTarget().getClass());
        }
        RateLimit[] limits = method.getAnnotationsByType(RateLimit.class);
        if (limits.length == 0) {
            limits = joinPoint.getTarget() == null
                    ? new RateLimit[0]
                    : joinPoint.getTarget().getClass().getAnnotationsByType(RateLimit.class);
        }
        Object[] args = joinPoint.getArgs();
        for (RateLimit limit : limits) {
            String subject = subject(limit.keyBy(), request, args);
            if (subject == null || subject.isBlank()) {
                continue;
            }
            limiter.check(limit.scope(), subject, limit.windowSeconds(), limit.maxRequests());
        }
        return joinPoint.proceed();
    }

    private String subject(RateLimitKey keyBy, HttpServletRequest request, Object[] args) {
        return switch (keyBy) {
            case IP -> request.getRemoteAddr();
            case EMAIL -> extractEmail(args);
            case USER -> currentActorProvider.requireCurrentActor().ownerId();
        };
    }

    private static String extractEmail(Object[] args) {
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            try {
                Method emailMethod = arg.getClass().getMethod("email");
                if (emailMethod.getReturnType() == String.class) {
                    Object value = emailMethod.invoke(arg);
                    if (value instanceof String email && !email.isBlank()) {
                        return email.trim().toLowerCase(Locale.ROOT);
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // Argument does not expose an email field.
            }
        }
        return null;
    }
}