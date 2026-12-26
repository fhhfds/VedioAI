package com.vedioai.server.common.async;

import java.util.Map;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Isolated schedulers and bounded worker executors to prevent heavy FFmpeg or slow AI I/O
 * workloads from starving lightweight mail/cleanup schedulers.
 */
@Configuration
public class ExecutorConfig {

    public static final String FAST_TASK_SCHEDULER = "fastTaskScheduler";
    public static final String JOB_DISPATCH_SCHEDULER = "jobDispatchScheduler";
    public static final String FFMPEG_EXECUTOR = "ffmpegExecutor";
    public static final String AI_IO_EXECUTOR = "aiIoExecutor";

    @Bean(name = FAST_TASK_SCHEDULER)
    @Primary
    public ThreadPoolTaskScheduler fastTaskScheduler(
            @Value("${vedioai.executor.fast-scheduler-pool-size:2}") int poolSize) {

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(1, poolSize));
        scheduler.setThreadNamePrefix("fast-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        scheduler.initialize();
        return scheduler;
    }

    @Bean(name = JOB_DISPATCH_SCHEDULER)
    public ThreadPoolTaskScheduler jobDispatchScheduler(
            @Value("${vedioai.executor.dispatch-scheduler-pool-size:2}") int poolSize) {

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(1, poolSize));
        scheduler.setThreadNamePrefix("job-dispatch-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        scheduler.initialize();
        return scheduler;
    }

    @Bean(name = FFMPEG_EXECUTOR)
    public ThreadPoolTaskExecutor ffmpegExecutor(
            @Value("${vedioai.executor.ffmpeg-core-pool-size:2}") int corePoolSize,
            @Value("${vedioai.executor.ffmpeg-max-pool-size:2}") int maxPoolSize,
            @Value("${vedioai.executor.ffmpeg-queue-capacity:16}") int queueCapacity) {

        int core = Math.max(1, corePoolSize);
        int max = Math.max(core, maxPoolSize);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(Math.max(1, queueCapacity));
        executor.setThreadNamePrefix("ffmpeg-exec-");
        executor.setTaskDecorator(mdcTaskDecorator());
        // Interrupt long-running workers and drop queued ticks on shutdown so child ffmpeg
        // processes and DB leases are released instead of outliving the application context.
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    @Bean(name = AI_IO_EXECUTOR)
    public ThreadPoolTaskExecutor aiIoExecutor(
            @Value("${vedioai.executor.ai-io-core-pool-size:4}") int corePoolSize,
            @Value("${vedioai.executor.ai-io-max-pool-size:8}") int maxPoolSize,
            @Value("${vedioai.executor.ai-io-queue-capacity:64}") int queueCapacity) {

        int core = Math.max(1, corePoolSize);
        int max = Math.max(core, maxPoolSize);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(Math.max(1, queueCapacity));
        executor.setThreadNamePrefix("ai-io-exec-");
        executor.setTaskDecorator(mdcTaskDecorator());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    @Bean(name = "mqDispatchExecutor")
    public ThreadPoolTaskExecutor mqDispatchExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("mq-dispatch-");
        executor.setTaskDecorator(mdcTaskDecorator());
        executor.setAwaitTerminationSeconds(15);
        return executor;
    }

    public static TaskDecorator mdcTaskDecorator() {
        return runnable -> {
            Map<String, String> captured = MDC.getCopyOfContextMap();
            return () -> {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                if (captured != null) {
                    MDC.setContextMap(captured);
                } else {
                    MDC.clear();
                }
                try {
                    runnable.run();
                } finally {
                    if (previous != null) {
                        MDC.setContextMap(previous);
                    } else {
                        MDC.clear();
                    }
                }
            };
        };
    }
}
