package com.vedioai.server.study.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.study.dto.StudyDtos.CitationView;
import com.vedioai.server.study.service.StudyNoteService.NoteView;

import org.junit.jupiter.api.Test;

class StudyPhase4bValidationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void validatesQuizItemsAndRejectsMissingSourcesOrBadAnswers() throws Exception {
        CitationView anchor = sample("chk_1", "med_1", "第一节", 12000, true);
        var valid = json.readTree("""
                [
                  {
                    "kind": "SINGLE_CHOICE",
                    "stem": "中心理解重点看什么？",
                    "options": [{"key":"A","text":"例子"},{"key":"B","text":"主旨句"},{"key":"C","text":"背景"},{"key":"D","text":"数字"}],
                    "correctOption": "B",
                    "explanation": "应抓住转折后的主旨句。",
                    "sourceIds": ["src_1"]
                  },
                  {
                    "kind": "TRUE_FALSE",
                    "stem": "可以完全忽略主题词。",
                    "correctOption": "FALSE",
                    "explanation": "必须包含主题词。",
                    "sourceIds": ["src_1"]
                  },
                  {
                    "kind": "SINGLE_CHOICE",
                    "stem": "没有出处的题应丢弃",
                    "options": [{"key":"A","text":"1"},{"key":"B","text":"2"}],
                    "correctOption": "A",
                    "explanation": "无来源",
                    "sourceIds": ["src_999"]
                  },
                  {
                    "kind": "TRUE_FALSE",
                    "stem": "答案非法的题应丢弃",
                    "correctOption": "MAYBE",
                    "explanation": "非法",
                    "sourceIds": ["src_1"]
                  }
                ]
                """);
        var items = StudyQuizService.validateGeneratedItems(valid, Map.of("src_1", List.of(anchor)), 10);
        assertEquals(2, items.size());
        assertEquals("SINGLE_CHOICE", items.get(0).kind());
        assertEquals("B", items.get(0).correctOption());
        assertEquals("TRUE_FALSE", items.get(1).kind());
        assertEquals("FALSE", items.get(1).correctOption());
        assertEquals(2, items.get(1).options().size());
    }

    @Test
    void validatesExtractCandidatesAndBuildsMarkdownWithClickableAndUnavailableAnchors() throws Exception {
        CitationView validAnchor = sample("chk_1", "med_1", "第一节", 65000, true);
        var raw = json.readTree("""
                [
                  {"kind":"PITFALL","title":"忽视主题词","body":"选项漏掉主题词应排除。","sourceIds":["seg_1"]},
                  {"kind":"UNKNOWN_KIND","title":"无来源卡片","body":"将被丢弃。","sourceIds":["seg_missing"]}
                ]
                """);
        var candidates = StudyExtractService.validateCandidates(raw, Map.of("seg_1", validAnchor), 8);
        assertEquals(1, candidates.size());
        assertEquals("PITFALL", candidates.get(0).kind());

        CitationView removed = sample("chk_2", "med_2", "第二节", 120000, false);
        NoteView note = new NoteView("snote_1", "sws_1", "复习笔记", "主体内容", 2,
                List.of(validAnchor, removed), "2027-01-02T00:00:00Z", "2027-01-02T00:00:00Z");
        String md = StudyNoteService.buildMarkdown("言语理解", note);
        assertTrue(md.contains("# 复习笔记"));
        assertTrue(md.contains("/study?workspaceId=sws_1&mediaId=med_1&t=65"));
        assertTrue(md.contains("来源不可用"));
        assertFalse(md.contains("mediaId=med_2"));
    }

    private static CitationView sample(String chunk, String media, String title, long startMs, boolean clickable) {
        return new CitationView(chunk, chunk, media, title, 1, "tv_1", startMs, startMs + 15000,
                "原文摘录", "TRANSCRIPT", "SEGMENT", null, clickable, clickable ? null : "REMOVED_FROM_WORKSPACE");
    }
}
