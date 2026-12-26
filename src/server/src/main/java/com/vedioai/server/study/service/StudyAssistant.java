package com.vedioai.server.study.service;

import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;

public interface StudyAssistant {

    TokenStream chat(@UserMessage String userQuestion);
}
