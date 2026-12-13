package com.vedioai.server.highlight.generator;

import java.util.List;

import com.vedioai.server.highlight.domain.HighlightCandidate;
import com.vedioai.server.highlight.domain.HighlightCandidateInput;

public interface HighlightCandidateGenerator {

    List<HighlightCandidate> generate(HighlightCandidateInput input);

    String source();
}