package com.vedioai.server.media.dto;

public record UploadPartView(int partNo, long sizeBytes, String sha256) {
}