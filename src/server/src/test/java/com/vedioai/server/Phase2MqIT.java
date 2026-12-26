package com.vedioai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import com.vedioai.server.analysis.repository.AnalysisRepository;
import com.vedioai.server.auth.controller.IdentityIntegrationTestBase;
import com.vedioai.server.auth.controller.TestAccountClient;
import com.vedioai.server.common.mq.MqDeliveryHook;
import com.vedioai.server.common.mq.MqJobMessage;
import com.vedioai.server.common.mq.MqLeaseSweepWorker;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.RetryableJobException;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "vedioai.auth.mail.dispatcher-enabled=false",
        "vedioai.media.worker-enabled=false",
        "vedioai.media.cleanup-enabled=false",
        "vedioai.analysis.worker-enabled=false",
        "vedioai.narration.worker-enabled=false",
        "vedioai.artifact.cleanup-enabled=false",
        "vedioai.publish.worker-enabled=false",
        "vedioai.mq.enabled=true",
        "vedioai.mq.retry-delays=400ms,650ms,900ms",
        "vedioai.mq.outbox-relay-interval-ms=100",
        "vedioai.mq.lease-sweep-interval-ms=3600000"
})
@Import(Phase2MqIT.DeliveryConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Phase2MqIT extends IdentityIntegrationTestBase {

    @Autowired
    private FailingDeliveryHook hook;

    @Autowired
    private MqLeaseSweepWorker sweep;

    @Autowired
    private AnalysisRepository analysis;

    @Autowired
    private CachingConnectionFactory connectionFactory;

    @TestConfiguration
    static class DeliveryConfig {
        @Bean
        @Primary
        FailingDeliveryHook failingDeliveryHook() {
            return new FailingDeliveryHook();
        }
    }

    static class FailingDeliveryHook extends MqDeliveryHook {
        final List<Delivery> deliveries = new CopyOnWriteArrayList<>();

        @Override
        public void beforeHandle(MqJobMessage job, int attempt) {
            deliveries.add(new Delivery(job.jobId(), attempt, Instant.now()));
            throw new RetryableJobException("simulated transient failure");
        }
    }

    record Delivery(String jobId, int attempt, Instant time) {
    }

    private void assertIsolated() {
        assertEquals("127.0.0.1", connectionFactory.getHost());
        assertEquals(15673, connectionFactory.getPort());
        assertEquals("vedioai_test", connectionFactory.getVirtualHost());
    }

    @Test
    void retriesUseDatabaseDueTimeEvenDuringSweepAndFinishWithConfirmedDeadLetter() throws Exception {
        assertIsolated();
        RegisteredUser user = registerUser("MQ重试用户");
        TestAccountClient client = loggedIn(user.email(), user.password());
        String mediaId = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "mq-video.mp4");
        var result = client.postWithHeaders("/api/analysis", "{\"mediaId\":\"" + mediaId + "\",\"goal\":\"mq-retry\"}",
                java.util.Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(202, result.status(), result.body());
        String analysisId = TestAccountClient.jsonString(result.body(), "analysisId");
        assertNotNull(analysisId);

        await(() -> {
            sweep.sweepOnce();
            return jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM mq_outbox WHERE routing_key = ? AND status = 'SENT'
                    AND JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.jobId')) = ?
                    """, Integer.class, MqRoutes.JOBS_DLQ, analysisId) == 1;
        });

        List<Delivery> received = hook.deliveries.stream()
                .filter(delivery -> analysisId.equals(delivery.jobId())).toList();
        assertEquals(List.of(0, 1, 2, 3), received.stream().map(Delivery::attempt).toList());
        long[] backoffs = {400, 650, 900};
        for (int i = 0; i < backoffs.length; i++) {
            assertTrue(Duration.between(received.get(i).time(), received.get(i + 1).time()).toMillis()
                    >= backoffs[i] - 10, received.toString());
        }
        assertEquals("MQ_RETRY_EXHAUSTED", jdbcTemplate.queryForObject(
                "SELECT failure_code FROM analysis_run WHERE run_uid = ?", String.class, analysisId));
        assertEquals(4, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM mq_outbox WHERE routing_key = ? AND status = 'SENT'
                AND JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.jobId')) = ?
                """, Integer.class, MqRoutes.AI_ANALYSIS, analysisId));
    }

    @Test
    void brokerReturnWithAckKeepsEventPending() throws Exception {
        assertIsolated();
        String id = "it-return-" + UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO mq_outbox (event_uid, exchange_name, routing_key, payload_json)
                VALUES (?, ?, 'it.unroutable', JSON_OBJECT('eventId', ?, 'jobType', 'ANALYSIS', 'jobId', 'it-missing'))
                """, id, MqRoutes.EXCHANGE, id);
        await(() -> jdbcTemplate.queryForObject(
                "SELECT attempt_no FROM mq_outbox WHERE event_uid = ?", Integer.class, id) > 0);
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT status FROM mq_outbox WHERE event_uid = ?", String.class, id));
        assertEquals("RETURN_312", jdbcTemplate.queryForObject(
                "SELECT last_error FROM mq_outbox WHERE event_uid = ?", String.class, id));
    }

    @Test
    void expiredModelExecutionIsFlaggedForReconciliationInsteadOfResubmitted() throws Exception {
        assertIsolated();
        RegisteredUser user = registerUser("MQ租约用户");
        String mediaUid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, user.userId(), "mq-lease.mp4");
        long media = jdbcTemplate.queryForObject("SELECT id FROM media WHERE media_uid = ?", Long.class, mediaUid);
        String analysisId = "ana_lease_" + UUID.randomUUID();
        Phase2TestFixtures.createAnalysisRun(jdbcTemplate, user.userId(), media, analysisId, "QUEUED");
        jdbcTemplate.update("""
                UPDATE analysis_run SET status = 'RUNNING', stage = 'ANALYZING',
                    attempt_no = 1, fence_token = 5, execution_id = 'expired',
                    lease_owner = 'expired-worker', lease_until = UTC_TIMESTAMP(3) - INTERVAL 5 SECOND
                WHERE run_uid = ?
                """, analysisId);

        sweep.sweepOnce();

        assertEquals("MQ_EXECUTION_UNKNOWN", jdbcTemplate.queryForObject(
                "SELECT failure_code FROM analysis_run WHERE run_uid = ?", String.class, analysisId));
        assertEquals(0, jdbcTemplate.update("""
                UPDATE analysis_run SET status = 'SUCCEEDED', stage = 'DONE'
                WHERE run_uid = ? AND fence_token = 5 AND status = 'RUNNING'
                """, analysisId));
        await(() -> jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM mq_outbox WHERE routing_key = ? AND status = 'SENT'
                AND JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.jobId')) = ?
                """, Integer.class, MqRoutes.JOBS_DLQ, analysisId) == 1);
        assertTrue(hook.deliveries.stream().noneMatch(delivery -> analysisId.equals(delivery.jobId())));
    }

    @Test
    void mqAndDatabaseClaimsRespectTheSameRetryDueTimeAndRejectAnOldEvent() {
        assertIsolated();
        String owner = "usr_fixture_" + UUID.randomUUID();
        String mediaUid = Phase2TestFixtures.createReadyMedia(jdbcTemplate, owner, "mq-claim.mp4");
        long media = jdbcTemplate.queryForObject("SELECT id FROM media WHERE media_uid = ?", Long.class, mediaUid);
        String id = "ana_claim_" + UUID.randomUUID();
        Phase2TestFixtures.createAnalysisRun(jdbcTemplate, owner, media, id, "QUEUED");
        jdbcTemplate.update("""
                UPDATE analysis_run SET next_attempt_at = UTC_TIMESTAMP(3) + INTERVAL 10 SECOND,
                    mq_event_uid = 'it-current-event' WHERE run_uid = ?
                """, id);
        assertTrue(analysis.claimByUid(id, "it-current-event").isEmpty());
        assertTrue(analysis.claimByUid(id, null).isEmpty());

        jdbcTemplate.update("UPDATE analysis_run SET next_attempt_at = UTC_TIMESTAMP(3) WHERE run_uid = ?", id);
        assertTrue(analysis.claimByUid(id, "it-previous-event").isEmpty());
        assertTrue(analysis.claimByUid(id, null).isPresent());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("Timed out waiting for the persisted MQ outcome");
    }
}
