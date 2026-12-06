package com.vedioai.server.narration.tts;

import java.nio.file.Path;

public interface NarrationTts {

    void synthesize(String text, String voiceId, double speed, Path output);
}