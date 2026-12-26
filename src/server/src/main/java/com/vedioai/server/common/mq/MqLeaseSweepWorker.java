package com.vedioai.server.common.mq;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MqLeaseSweepWorker {

    private final MqProperties properties;
    private final WorkerRunner runner;
    private final MqJobState jobs;
    private final MqJobLifecycle lifecycle;

    public MqLeaseSweepWorker(MqProperties properties, WorkerRunner runner, MqJobState jobs,
            MqJobLifecycle lifecycle) {
        this.properties = properties;
        this.runner = runner;
        this.jobs = jobs;
        this.lifecycle = lifecycle;
    }

    @Scheduled(scheduler = ExecutorConfig.JOB_DISPATCH_SCHEDULER,
            fixedDelayString = "${vedioai.mq.lease-sweep-interval-ms:300000}", initialDelay = 60000)
    public void scheduledRun() {
        runner.run("mq-lease-sweep", true, this::sweepOnce);
    }

    public boolean sweepOnce() {
        boolean found = false;
        for (var type : MqJobState.Type.values()) {
            if (!properties.isEnabled() && !type.canCallModel()) {
                continue;
            }
            var stalled = properties.isEnabled()
                    ? jobs.stalled(type, properties.getOutboxBatchSize())
                    : jobs.expiredModelExecutions(type, properties.getOutboxBatchSize());
            for (String uid : stalled) {
                lifecycle.recover(type, uid);
                found = true;
            }
        }
        return found;
    }
}
