package com.vedioai.server.analysis.provider;

public class AnalysisProviderException extends RuntimeException {

    public AnalysisProviderException(String message) {
        super(message);
    }

    public AnalysisProviderException(String message, Throwable cause) {
        super(message, cause);
    }
}