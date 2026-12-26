package com.vedioai.server.study.domain;

public record StudyEvidenceCandidate(
        String evidenceId,
        String chunkUid,
        long mediaId,
        String mediaUid,
        String mediaTitle,
        int indexVersion,
        String transcriptVersion,
        int chunkNo,
        long startMs,
        long endMs,
        String granularity,
        String chunkText) {
}
