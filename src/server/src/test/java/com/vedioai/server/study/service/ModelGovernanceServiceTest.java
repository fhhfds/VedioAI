package com.vedioai.server.study.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import com.vedioai.server.common.ratelimit.RedisRateLimiter;
import com.vedioai.server.study.config.StudyProperties;
import com.vedioai.server.study.dto.StudyDtos.ScenarioUsageView;
import com.vedioai.server.study.dto.StudyDtos.UsageSummaryView;
import com.vedioai.server.study.exception.StudyApiException;
import com.vedioai.server.study.repository.AiTokenUsageRepository;
import com.vedioai.server.study.repository.AiTokenUsageRepository.TodayAggregate;
import com.vedioai.server.study.service.ModelGovernanceService.UsageReservation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ModelGovernanceServiceTest {

    private AiTokenUsageRepository usageRepository;
    private RedisRateLimiter rateLimiter;
    private StudyProperties properties;
    private ModelGovernanceService service;

    @BeforeEach
    void setUp() {
        usageRepository = mock(AiTokenUsageRepository.class);
        rateLimiter = mock(RedisRateLimiter.class);
        properties = new StudyProperties();
        properties.setDailyTokenLimit(10_000);
        properties.setMaxConcurrentCalls(2);
        service = new ModelGovernanceService(usageRepository, rateLimiter, properties);
    }

    @Test
    void reservesAndSettlesActualEstimatedFailedAndUnknownCalls() {
        when(usageRepository.countInFlight("usr_1")).thenReturn(0);
        when(usageRepository.sumTodayUsedTokens("usr_1")).thenReturn(1000L);

        UsageReservation reservation = service.reserve(
                "usr_1", "STUDY_TURN", "sturn_1", "STUDY_CHAT", "deepseek-ai/DeepSeek-V3.2", 2000, "tr_1");
        assertNotNull(reservation.callUid());
        verify(usageRepository).lockOwnerGuard("usr_1");
        verify(usageRepository).insertReserved(
                eq(reservation.callUid()), eq("usr_1"), eq("STUDY_TURN"), eq("sturn_1"),
                eq("STUDY_CHAT"), eq("siliconflow"), eq("siliconflow-default"),
                eq("deepseek-ai/DeepSeek-V3.2"), eq("study-v1"), eq(2000), eq("tr_1"));

        service.settleSucceeded(reservation, 300, 120, 420, "ACTUAL");
        verify(usageRepository).settle(
                eq(reservation.callUid()), eq("SUCCEEDED"), eq(300), eq(120), eq(420),
                eq("ACTUAL"), anyInt(), isNull());

        service.settleFailed(reservation, "PROVIDER_ERR");
        verify(usageRepository).settle(
                eq(reservation.callUid()), eq("FAILED"), isNull(), isNull(), isNull(),
                eq("UNKNOWN"), anyInt(), eq("PROVIDER_ERR"));

        service.settleUnknown(reservation, "TURN_TIMEOUT");
        verify(usageRepository).settle(
                eq(reservation.callUid()), eq("UNKNOWN"), isNull(), isNull(), isNull(),
                eq("UNKNOWN"), anyInt(), eq("TURN_TIMEOUT"));
    }

    @Test
    void rejectsWhenConcurrencyOrDailyBudgetIsExceeded() {
        when(usageRepository.countInFlight("usr_1")).thenReturn(2);
        StudyApiException conc = assertThrows(StudyApiException.class, () ->
                service.reserve("usr_1", "STUDY_TURN", "sturn_1", "STUDY_CHAT", "m", 500, "tr"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, conc.getStatus());
        assertEquals("CONCURRENCY_LIMIT_EXCEEDED", conc.getCode());

        when(usageRepository.countInFlight("usr_1")).thenReturn(0);
        when(usageRepository.sumTodayUsedTokens("usr_1")).thenReturn(9500L);
        StudyApiException budget = assertThrows(StudyApiException.class, () ->
                service.reserve("usr_1", "STUDY_TURN", "sturn_2", "STUDY_CHAT", "m", 600, "tr"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, budget.getStatus());
        assertEquals("BUDGET_EXCEEDED", budget.getCode());
    }

    @Test
    void delegatesAiStudyRateLimitAndBuildsUsageSummary() {
        service.checkRateLimit("AI_STUDY_ASK", "usr_1", 15);
        verify(rateLimiter).check("AI_STUDY_ASK", "usr_1", 60, 15);

        when(usageRepository.queryTodayAggregate("usr_1"))
                .thenReturn(new TodayAggregate(3500L, 2800L, 700L, 1L));
        when(usageRepository.countInFlight("usr_1")).thenReturn(1);
        when(usageRepository.queryTodayScenarios("usr_1"))
                .thenReturn(List.of(new ScenarioUsageView("STUDY_CHAT", 3, 2800, 0, 1)));

        UsageSummaryView summary = service.getSummary("usr_1");
        assertEquals(10_000L, summary.dailyTokenLimit());
        assertEquals(3500L, summary.todayUsedTokens());
        assertEquals(6500L, summary.todayRemainingTokens());
        assertEquals(2800L, summary.todayActualTokens());
        assertEquals(700L, summary.todayEstimatedTokens());
        assertEquals(1L, summary.todayUnknownCalls());
        assertEquals(1, summary.inFlightCalls());
        assertEquals(2, summary.maxConcurrentCalls());
        assertEquals(1, summary.scenarios().size());
    }
}
