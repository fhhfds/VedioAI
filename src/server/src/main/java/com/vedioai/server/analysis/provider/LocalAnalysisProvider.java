package com.vedioai.server.analysis.provider;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.vedioai.server.analysis.domain.AnalysisAnswer;
import com.vedioai.server.analysis.domain.AnalysisInput;
import com.vedioai.server.analysis.domain.AnalysisProvider;
import com.vedioai.server.analysis.domain.AnalysisQuestionInput;
import com.vedioai.server.analysis.domain.AnalysisReport;

public class LocalAnalysisProvider implements AnalysisProvider {

    @Override
    public AnalysisReport analyze(AnalysisInput input) {
        List<String> gaps = new ArrayList<>();
        List<String> keyPoints = new ArrayList<>();
        keyPoints.add("时长 " + input.durationMs() / 1000 + " 秒");
        if (input.width() != null && input.height() != null) {
            keyPoints.add("分辨率 " + input.width() + " × " + input.height());
        }
        if (input.transcript() != null && !input.transcript().isBlank()) {
            gaps.add("未配置 AI 模型，报告只包含字幕文本摘要，未进行语义分析");
        } else {
            gaps.add("缺少语音转写");
            gaps.add("未配置 AI 模型，未进行视频内容理解");
        }

        String summary = input.transcript() == null || input.transcript().isBlank()
                ? "素材《" + input.displayName() + "》已入库，但当前没有可用的语音转写或 AI 模型。"
                : "素材《" + input.displayName() + "》的字幕已提取，AI 模型尚未配置。";
        return new AnalysisReport(summary, keyPoints, List.of(), gaps);
    }

    @Override
    public AnalysisAnswer answer(AnalysisQuestionInput input) {
        if (input.transcript() != null && !input.transcript().isBlank()) {
            String lower = input.transcript().toLowerCase(Locale.ROOT);
            String term = input.question().toLowerCase(Locale.ROOT).trim();
            boolean hit = !term.isEmpty() && lower.contains(term);
            return new AnalysisAnswer(
                    hit
                            ? "问题关键词出现在字幕中；AI 模型未配置，无法生成可靠结论。"
                            : "当前字幕中没有找到直接匹配；AI 模型未配置。",
                    List.of());
        }
        return new AnalysisAnswer("当前没有字幕转写，且 AI 模型未配置，无法回答视频内容问题。", List.of());
    }
}