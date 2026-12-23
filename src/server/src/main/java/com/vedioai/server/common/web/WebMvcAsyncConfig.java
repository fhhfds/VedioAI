package com.vedioai.server.common.web;

import java.util.concurrent.Callable;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.MDC;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Propagates the request MDC traceId onto MVC async tasks such as streaming downloads.
 */
@Configuration
public class WebMvcAsyncConfig implements WebMvcConfigurer {

    private static final String ASYNC_MDC_ATTACHED =
            WebMvcAsyncConfig.class.getName() + ".mdcAttached";

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.registerCallableInterceptors(new TraceIdCallableInterceptor());
    }

    private static final class TraceIdCallableInterceptor implements CallableProcessingInterceptor {

        @Override
        public <T> void preProcess(NativeWebRequest request, Callable<T> callable) {
            if (MDC.get(TraceIdFilter.MDC_KEY) != null) {
                return;
            }
            HttpServletRequest servletRequest = request.getNativeRequest(HttpServletRequest.class);
            if (servletRequest == null) {
                return;
            }
            String traceId = TraceIdFilter.traceId(servletRequest);
            if (!"unknown".equals(traceId)) {
                MDC.put(TraceIdFilter.MDC_KEY, traceId);
                request.setAttribute(ASYNC_MDC_ATTACHED, Boolean.TRUE, NativeWebRequest.SCOPE_REQUEST);
            }
        }

        @Override
        public <T> void postProcess(
                NativeWebRequest request,
                Callable<T> callable,
                Object concurrentResult) {

            clear(request);
        }

        @Override
        public <T> void afterCompletion(NativeWebRequest request, Callable<T> callable) {
            clear(request);
        }

        private static void clear(NativeWebRequest request) {
            if (Boolean.TRUE.equals(request.getAttribute(ASYNC_MDC_ATTACHED, NativeWebRequest.SCOPE_REQUEST))) {
                MDC.remove(TraceIdFilter.MDC_KEY);
                request.removeAttribute(ASYNC_MDC_ATTACHED, NativeWebRequest.SCOPE_REQUEST);
            }
        }
    }
}
