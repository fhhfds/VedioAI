package com.vedioai.server.analysis.service;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.analysis.domain.AnalysisAnswer;
import com.vedioai.server.analysis.domain.AnalysisEvidence;
import com.vedioai.server.analysis.domain.AnalysisProvider;
import com.vedioai.server.analysis.domain.AnalysisQuestionInput;
import com.vedioai.server.analysis.config.AnalysisProperties;
import com.vedioai.server.analysis.domain.AnalysisReport;
import com.vedioai.server.analysis.dto.AnalysisAnswerView;
import com.vedioai.server.analysis.dto.AnalysisMessageView;
import com.vedioai.server.analysis.dto.AnalysisRunView;
import com.vedioai.server.analysis.dto.AnalysisSummaryView;
import com.vedioai.server.analysis.exception.AnalysisApiException;
import com.vedioai.server.common.cache.CacheKeys;
import com.vedioai.server.common.cache.LogicalCache;
import com.vedioai.server.common.mq.MqJobTypes;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.OutboxService;
import com.vedioai.server.analysis.repository.AnalysisRepository;
import com.vedioai.server.analysis.repository.AnalysisRepository.MediaSource;
import com.vedioai.server.analysis.repository.AnalysisRepository.MessageRow;
import com.vedioai.server.analysis.repository.AnalysisRepository.RunRow;
import com.vedioai.server.analysis.repository.AnalysisRepository.RunSummaryRow;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AnalysisService {

    private final AnalysisRepository repository;
    private final AnalysisProvider provider;
    private final AnalysisProperties properties;
    private final ObjectMapper objectMapper;
    private final LogicalCache logicalCache;
    private final OutboxService outboxService;

    public AnalysisService(
            AnalysisRepository repository,
            AnalysisProvider provider,
            AnalysisProperties properties,
            ObjectMapper objectMapper,
            LogicalCache logicalCache,
            OutboxService outboxService) {

        this.repository = repository;
        this.provider = provider;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.logicalCache = logicalCache;
        this.outboxService = outboxService;
    }

    @Transactional
    public AnalysisRunView create(
            String ownerId,
            String mediaId,
            String goal,
            String model) {

        String normalizedGoal = normalizeGoal(goal);
        String selectedModel = model == null || model.isBlank()
                ? properties.getModel() : model.trim();
        if (!properties.getAllowedModels().contains(selectedModel)) {
            throw new AnalysisApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_MODEL", "不支持的模型");
        }
        MediaSource media = repository.findMedia(ownerId, mediaId)
                .orElseThrow(() -> new AnalysisApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));
        if (!"READY".equals(media.status())) {
            throw new AnalysisApiException(
                    HttpStatus.CONFLICT, "MEDIA_NOT_READY", "素材尚未就绪");
        }

        String runUid = "ana_" + UUID.randomUUID().toString().replace("-", "");
        repository.insertRun(runUid, ownerId, media.id(), normalizedGoal, selectedModel);
        outboxService.enqueue(MqRoutes.AI_ANALYSIS, MqJobTypes.ANALYSIS, runUid);
        return view(repository.findRun(ownerId, runUid).orElseThrow());
    }

    public List<AnalysisSummaryView> list(String ownerId, String mediaId, int limit) {
        if (limit < 1 || limit > 50) {
            throw new AnalysisApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "limit 必须为 1–50");
        }
        repository.findMedia(ownerId, mediaId)
                .orElseThrow(() -> new AnalysisApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));
        return repository.listRuns(ownerId, mediaId, limit).stream()
                .map(this::summaryView)
                .toList();
    }

    public AnalysisRunView get(String ownerId, String analysisId) {
        return logicalCache.get(
                        CacheKeys.analysisRun(ownerId, analysisId),
                        AnalysisRunView.class,
                        () -> repository.findRun(ownerId, analysisId).map(this::view))
                .orElseThrow(() -> new AnalysisApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "分析任务不存在"));
    }

    public AnalysisAnswerView ask(String ownerId, String analysisId, String question) {
        String normalizedQuestion = question == null ? "" : question.trim();
        if (normalizedQuestion.isEmpty() || normalizedQuestion.length() > 1000) {
            throw new AnalysisApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "问题长度必须为 1–1000 个字符");
        }

        RunRow run = repository.findRun(ownerId, analysisId)
                .orElseThrow(() -> new AnalysisApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "分析任务不存在"));
        if (!"SUCCEEDED".equals(run.status())) {
            throw new AnalysisApiException(
                    HttpStatus.CONFLICT, "ANALYSIS_NOT_READY", "分析尚未完成");
        }
        MediaSource media = repository.findMedia(ownerId, run.mediaUid())
                .orElseThrow(() -> new AnalysisApiException(
                        HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "素材不存在"));

        AnalysisReport report = readReport(run.reportJson());
        AnalysisAnswer answer = provider.answer(new AnalysisQuestionInput(
                media.displayName(),
                media.durationMs(),
                run.goal(),
                run.model(),
                run.transcript(),
                report == null ? "" : report.summary(),
                normalizedQuestion));

        repository.insertMessage(run.id(), "USER", normalizedQuestion, null);
        repository.insertMessage(
                run.id(), "ASSISTANT", answer.content(), writeJson(answer.evidence()));
        logicalCache.evict(CacheKeys.analysisRun(ownerId, analysisId));
        return new AnalysisAnswerView(answer.content(), answer.evidence());
    }

    private AnalysisRunView view(RunRow run) {
        List<AnalysisMessageView> messages = repository.messages(run.id()).stream()
                .map(this::messageView)
                .toList();
        return new AnalysisRunView(
                run.runUid(),
                run.mediaUid(),
                run.goal(),
                run.model(),
                run.status(),
                run.stage(),
                readReport(run.reportJson()),
                messages,
                run.failureCode(),
                run.failureMessage(),
                run.createdAt(),
                run.updatedAt());
    }

    private AnalysisSummaryView summaryView(RunSummaryRow run) {
        return new AnalysisSummaryView(
                run.runUid(),
                run.mediaUid(),
                run.goal(),
                run.model(),
                run.status(),
                run.stage(),
                run.messageCount(),
                run.createdAt(),
                run.updatedAt());
    }

    private AnalysisMessageView messageView(MessageRow message) {
        return new AnalysisMessageView(
                message.role(),
                message.content(),
                readEvidence(message.evidenceJson()),
                message.createdAt());
    }

    private AnalysisReport readReport(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, AnalysisReport.class);
        } catch (Exception exception) {
            throw new IllegalStateException("stored analysis report is invalid", exception);
        }
    }

    private List<AnalysisEvidence> readEvidence(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(
                    json,
                    objectMapper.getTypeFactory().constructCollectionType(
                            List.class, AnalysisEvidence.class));
        } catch (Exception exception) {
            return List.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("unable to serialize analysis data", exception);
        }
    }

    private String normalizeGoal(String goal) {
        String normalized = goal == null ? "" : goal.trim();
        if (normalized.isEmpty() || normalized.length() > 500) {
            throw new AnalysisApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "分析目标长度必须为 1–500 个字符");
        }
        return normalized;
    }
}