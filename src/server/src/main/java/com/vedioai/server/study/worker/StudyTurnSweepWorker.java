package com.vedioai.server.study.worker;

import java.util.List;

import com.vedioai.server.common.async.ExecutorConfig;
import com.vedioai.server.common.async.WorkerRunner;
import com.vedioai.server.study.repository.StudyThreadRepository;
import com.vedioai.server.study.repository.StudyThreadRepository.ExpiredTurn;
import com.vedioai.server.study.service.ModelGovernanceService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reclaims stalled RUNNING study turns past their deadline as UNKNOWN and settles their
 * reserved token usage rows as UNKNOWN so the thread active slot is freed safely.
 */
@Component
public class StudyTurnSweepWorker {

    private static final Logger log = LoggerFactory.getLogger(StudyTurnSweepWorker.class);

    private final StudyThreadRepository threadRepository;
    private final ModelGovernanceService governanceService;
    private final WorkerRunner workerRunner;
    private final TransactionTemplate transactions;

    public StudyTurnSweepWorker(
            StudyThreadRepository threadRepository,
            ModelGovernanceService governanceService,
            WorkerRunner workerRunner,
            PlatformTransactionManager transactionManager) {

        this.threadRepository = threadRepository;
        this.governanceService = governanceService;
        this.workerRunner = workerRunner;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(
            scheduler = ExecutorConfig.FAST_TASK_SCHEDULER,
            fixedDelayString = "${vedioai.study.turn-sweep-interval-ms:60000}",
            initialDelayString = "30000")
    public void scheduledRun() {
        workerRunner.run("study-turn-sweep", true, this::sweepOnce);
    }

    public boolean sweepOnce() {
        List<ExpiredTurn> expired = threadRepository.findExpiredRunningTurns(50);
        if (expired.isEmpty()) {
            return false;
        }
        for (ExpiredTurn turn : expired) {
            transactions.executeWithoutResult(status -> {
                boolean updated = threadRepository.finishTurnNonCompleted(
                        turn.id(),
                        "UNKNOWN",
                        "TURN_TIMEOUT",
                        "问答执行超时，结果待核对",
                        null,
                        null,
                        null);
                if (updated) {
                    governanceService.settleReservedByRef(
                            "STUDY_TURN", turn.turnUid(), "UNKNOWN", "TURN_TIMEOUT");
                    log.warn("study_turn_reclaimed_unknown turnId={}", turn.turnUid());
                }
            });
        }
        return true;
    }
}
