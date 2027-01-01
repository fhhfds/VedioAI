package com.vedioai.server.study.service;

import java.util.List;
import java.util.UUID;

import com.vedioai.server.common.ratelimit.RedisRateLimiter;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.dto.StudyDtos.ScenarioUsageView;
import com.vedioai.server.study.dto.StudyDtos.UsageSummaryView;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.AiTokenUsageRepository;
import com.vedioai.server.study.repository.AiTokenUsageRepository.TodayAggregate;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ModelGovernanceService {

    private final AiTokenUsageRepository usageRepository;
    private final RedisRateLimiter rateLimiter;
    private final StudyProperties properties;

    public ModelGovernanceService(
            AiTokenUsageRepository usageRepository,
            RedisRateLimiter rateLimiter,
            StudyProperties properties) {

        this.usageRepository = usageRepository;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    public void checkRateLimit(String scope, String ownerId, int maxRequestsPerMinute) {
        // AI_STUDY_* scopes inherit RedisRateLimiter's fail-closed behavior when Redis is enabled.
        rateLimiter.check(scope, ownerId, 60, Math.max(1, maxRequestsPerMinute));
    }

    @Transactional
    public UsageReservation reserve(
            String ownerId,
            String refType,
            String refUid,
            String scenario,
            String model,
            int reserveTokens,
            String traceId) {

        return reserveForProvider(ownerId, refType, refUid, scenario, model, reserveTokens, traceId,
                properties.getProvider(), properties.getQuotaGroup());
    }

    @Transactional
    public UsageReservation reserveAsr(String ownerId, String refType, String refUid, String provider,
            String model, int reserveTokens, String traceId) {
        String quotaGroup = properties.getProvider().equals(provider) ? properties.getQuotaGroup() : "asr-default";
        return reserveForProvider(ownerId, refType, refUid, "STUDY_ASR", model, reserveTokens, traceId, provider, quotaGroup);
    }

    private UsageReservation reserveForProvider(String ownerId, String refType, String refUid, String scenario,
            String model, int reserveTokens, String traceId, String provider, String quotaGroup) {
        usageRepository.lockOwnerGuard(ownerId);
        usageRepository.lockProviderQuotaGuard(provider, quotaGroup);
        int limit = properties.getMaxConcurrentCalls();
        if (usageRepository.countInFlight(ownerId) >= limit
                || usageRepository.countProviderInFlight(provider, quotaGroup) >= limit
                || ("STUDY_ASR".equals(scenario) && usageRepository.countProviderScenarioInFlight(provider, quotaGroup, scenario) >= 2)) {
            throw new StudyApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "CONCURRENCY_LIMIT_EXCEEDED",
                    "当前模型并发调用已达上限，请稍后重试");
        }
        long todayUsed = usageRepository.sumTodayUsedTokens(ownerId);
        int safeReserve = Math.max(1, reserveTokens);
        if (todayUsed + safeReserve > properties.getDailyTokenLimit()) {
            throw new StudyApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "BUDGET_EXCEEDED",
                    "今日模型调用额度已用尽");
        }

        String callUid = "call_" + UUID.randomUUID().toString().replace("-", "");
        usageRepository.insertReserved(
                callUid,
                ownerId,
                refType,
                refUid,
                scenario,
                provider,
                quotaGroup,
                model,
                properties.getConfigVersion(),
                safeReserve,
                traceId);
        return new UsageReservation(callUid, safeReserve, System.currentTimeMillis());
    }

    public void settleSucceeded(
            UsageReservation reservation,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            String usageSource) {

        if (reservation == null) {
            return;
        }
        Integer resolvedTotal = totalTokens;
        if (resolvedTotal == null && (inputTokens != null || outputTokens != null)) {
            resolvedTotal = (inputTokens == null ? 0 : inputTokens)
                    + (outputTokens == null ? 0 : outputTokens);
        }
        String resolvedSource = usageSource == null ? "UNKNOWN" : usageSource;
        usageRepository.settle(
                reservation.callUid(),
                "SUCCEEDED",
                inputTokens,
                outputTokens,
                resolvedTotal,
                resolvedSource,
                elapsedMillis(reservation),
                null);
    }

    public void settleFailed(UsageReservation reservation, String errorCode) {
        if (reservation == null) {
            return;
        }
        usageRepository.settle(
                reservation.callUid(),
                "FAILED",
                null,
                null,
                null,
                "UNKNOWN",
                elapsedMillis(reservation),
                errorCode);
    }

    public void settleCancelled(
            UsageReservation reservation,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            String usageSource) {

        if (reservation == null) {
            return;
        }
        usageRepository.settle(
                reservation.callUid(),
                "CANCELLED",
                inputTokens,
                outputTokens,
                totalTokens,
                usageSource == null ? "UNKNOWN" : usageSource,
                elapsedMillis(reservation),
                "CANCELLED");
    }

    public void settleUnknown(UsageReservation reservation, String errorCode) {
        if (reservation == null) {
            return;
        }
        usageRepository.settle(
                reservation.callUid(),
                "UNKNOWN",
                null,
                null,
                null,
                "UNKNOWN",
                elapsedMillis(reservation),
                errorCode);
    }

    public void settleReservedByRef(String refType, String refUid, String status, String errorCode) {
        usageRepository.settleReservedByRef(refType, refUid, status, errorCode);
    }

    public UsageSummaryView getSummary(String ownerId) {
        TodayAggregate agg = usageRepository.queryTodayAggregate(ownerId);
        int inFlight = usageRepository.countInFlight(ownerId);
        List<ScenarioUsageView> scenarios = usageRepository.queryTodayScenarios(ownerId);
        long limit = properties.getDailyTokenLimit();
        long remaining = Math.max(0L, limit - agg.usedTokens());
        return new UsageSummaryView(
                limit,
                agg.usedTokens(),
                remaining,
                agg.actualTokens(),
                agg.estimatedTokens(),
                agg.unknownCalls(),
                inFlight,
                properties.getMaxConcurrentCalls(),
                scenarios);
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 1;
        }
        return Math.max(1, (text.length() + 1) / 2);
    }

    private static int elapsedMillis(UsageReservation reservation) {
        long delta = Math.max(0L, System.currentTimeMillis() - reservation.startedAtMillis());
        return (int) Math.min(Integer.MAX_VALUE, delta);
    }

    public record UsageReservation(String callUid, int reservedTokens, long startedAtMillis) {
    }
}
