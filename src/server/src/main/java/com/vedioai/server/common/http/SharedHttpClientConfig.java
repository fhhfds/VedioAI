package com.vedioai.server.common.http;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides a single shared HTTP/2 HttpClient with a bounded daemon executor for outbound AI calls.
 */
@Configuration
public class SharedHttpClientConfig {

    private ExecutorService httpExecutor;

    @Bean
    public HttpClient sharedHttpClient(
            @Value("${vedioai.http.connect-timeout-seconds:10}") long connectTimeoutSeconds,
            @Value("${vedioai.http.pool-size:8}") int poolSize) {

        AtomicInteger counter = new AtomicInteger(1);
        this.httpExecutor = Executors.newFixedThreadPool(
                Math.max(2, poolSize),
                runnable -> {
                    Thread thread = new Thread(
                            runnable, "vedioai-http-" + counter.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                });

        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(Math.max(1, connectTimeoutSeconds)))
                .executor(httpExecutor)
                .build();
    }

    @PreDestroy
    public void shutdown() {
        if (httpExecutor != null) {
            httpExecutor.shutdown();
        }
    }
}
