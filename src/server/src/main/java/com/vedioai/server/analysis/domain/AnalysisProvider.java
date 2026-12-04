package com.vedioai.server.analysis.domain;

public interface AnalysisProvider {

    AnalysisReport analyze(AnalysisInput input);

    AnalysisAnswer answer(AnalysisQuestionInput input);
}