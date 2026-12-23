package com.vedioai.server.common.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * Thin wrapper over the shared {@link HttpClient} that records Micrometer latency metrics
 * ({@code vedioai.external.http.duration}) by target and HTTP status class.
 */
@Component
public class ExternalHttpClient {

    private final HttpClient httpClient;
    private final MeterRegistry meterRegistry;

    public ExternalHttpClient(HttpClient httpClient, MeterRegistry meterRegistry) {
        this.httpClient = httpClient;
        this.meterRegistry = meterRegistry;
    }

    public <T> HttpResponse<T> send(
            String target,
            HttpRequest request,
            HttpResponse.BodyHandler<T> bodyHandler) throws IOException, InterruptedException {

        long startedNanos = System.nanoTime();
        String outcome = "error";
        try {
            HttpResponse<T> response = httpClient.send(request, bodyHandler);
            outcome = statusClass(response.statusCode());
            return response;
        } finally {
            meterRegistry.timer(
                            "vedioai.external.http.duration",
                            "target", target,
                            "status", outcome)
                    .record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
        }
    }

    private static String statusClass(int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            return "2xx";
        }
        if (statusCode >= 400 && statusCode < 500) {
            return "4xx";
        }
        if (statusCode >= 500) {
            return "5xx";
        }
        return String.valueOf(statusCode);
    }
}
