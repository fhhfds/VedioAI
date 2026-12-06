package com.vedioai.server.narration.generator;

import java.util.List;

import com.vedioai.server.narration.domain.NarrationScriptInput;
import com.vedioai.server.narration.domain.NarrationSegment;

public interface NarrationScriptGenerator {

    List<NarrationSegment> generate(NarrationScriptInput input);

    String source();

    String note();
}