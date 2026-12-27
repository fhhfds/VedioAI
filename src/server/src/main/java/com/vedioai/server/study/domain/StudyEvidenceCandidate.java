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
        Integer segmentSeq,
        long startMs,
        long endMs,
        String granularity,
        String text) {
}
