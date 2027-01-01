package com.vedioai.server.study.dto;

import java.util.List;

public final class StudyDtos {

    private StudyDtos() {
    }

    public record WorkspaceListView(List<WorkspaceSummary> items) {
    }

    public record WorkspaceSummary(
            String workspaceId,
            String name,
            String category,
            long version,
            int mediaCount,
            int readyIndexCount,
            int indexingCount,
            int failedIndexCount,
            int threadCount,
            String createdAt,
            String updatedAt) {
    }

    public record WorkspaceDetail(
            String workspaceId,
            String name,
            String category,
            long version,
            List<WorkspaceMember> members,
            List<ThreadSummary> threads,
            List<LegacyLink> legacyLinks,
            String createdAt,
            String updatedAt) {
    }

    public record WorkspaceMember(
            String mediaId,
            String displayName,
            Long durationMs,
            long sizeBytes,
            String mediaStatus,
            int sortOrder,
            String indexJobId,
            String indexStatus,
            String indexStage,
            Integer transcriptPartsDone,
            Integer transcriptPartsTotal,
            Integer indexVersion,
            int chunkCount,
            String transcriptGranularity,
            String failureCode,
            String failureMessage,
            String indexedAt) {
    }

    public record LegacyLink(
            String analysisId,
            String mediaId,
            String goal,
            String status,
            String createdAt) {
    }

    public record ImportResult(
            List<WorkspaceSummary> imported,
            int skippedCount,
            int filteredMediaCount) {
    }

    public record IndexJobView(
            String indexJobId,
            String mediaId,
            int indexVersion,
            String status,
            String stage,
            int chunkCount,
            String transcriptGranularity,
            String failureCode,
            String failureMessage,
            String createdAt,
            String updatedAt) {
    }

    public record ThreadListView(List<ThreadSummary> items) {
    }

    public record ThreadSummary(
            String threadId,
            String workspaceId,
            String title,
            String model,
            String activeTurnId,
            int turnCount,
            String createdAt,
            String updatedAt) {
    }

    public record ThreadDetail(
            String threadId,
            String workspaceId,
            String title,
            String model,
            TurnView activeTurn,
            List<TurnView> turns,
            List<MessageView> messages,
            String createdAt,
            String updatedAt) {
    }

    public record TurnView(
            String turnId,
            String threadId,
            String workspaceId,
            String question,
            String model,
            List<String> scopeMediaIds,
            String status,
            String evidenceStatus,
            String answer,
            List<CitationView> citations,
            List<ToolStepView> toolSteps,
            UsageView usage,
            String failureCode,
            String failureMessage,
            boolean cancelRequested,
            String createdAt,
            String finishedAt) {
    }

    public record MessageView(
            String turnId,
            String role,
            String content,
            List<CitationView> citations,
            List<ToolStepView> toolSteps,
            UsageView usage,
            String createdAt) {
    }

    public record CitationView(
            String citationId,
            String chunkUid,
            String mediaId,
            String mediaTitle,
            int indexVersion,
            String transcriptVersion,
            long startMs,
            long endMs,
            String quote,
            String sourceType,
            String granularity,
            Integer segmentSeq,
            boolean clickable,
            String unavailableReason,
            CitationFocus focus) {

        public CitationView(String citationId, String chunkUid, String mediaId, String mediaTitle,
                int indexVersion, String transcriptVersion, long startMs, long endMs, String quote,
                String sourceType, String granularity, Integer segmentSeq, boolean clickable, String unavailableReason) {
            this(citationId, chunkUid, mediaId, mediaTitle, indexVersion, transcriptVersion, startMs, endMs,
                    quote, sourceType, granularity, segmentSeq, clickable, unavailableReason, null);
        }

        public CitationView withFocus(CitationFocus newFocus) {
            return new CitationView(citationId, chunkUid, mediaId, mediaTitle, indexVersion, transcriptVersion, startMs, endMs,
                    quote, sourceType, granularity, segmentSeq, clickable, unavailableReason, newFocus);
        }
    }

    public record CitationFocus(long startMs, String quote) { }

    public record ToolStepView(
            String stepId,
            String tool,
            String status,
            String summary,
            Integer hitCount,
            Long durationMs) {
    }

    public record UsageView(
            String model,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            String usageSource) {
    }

    public record UsageSummaryView(
            long dailyTokenLimit,
            long todayUsedTokens,
            long todayRemainingTokens,
            long todayActualTokens,
            long todayEstimatedTokens,
            long todayUnknownCalls,
            int inFlightCalls,
            int maxConcurrentCalls,
            List<ScenarioUsageView> scenarios) {
    }

    public record ScenarioUsageView(
            String scenario,
            long callCount,
            long actualTokens,
            long estimatedTokens,
            long unknownCalls) {
    }
}
