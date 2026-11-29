package com.vedioai.server.media.domain;

public record UploadPartInfo(int partNo, long sizeBytes, String sha256) {
}