package com.vedioai.server.study.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

class StudyAiConfigTest {

    @Test
    void usesNativeDimensionsForBgeM3AndPreservesOtherModelsOverride() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicReference<JsonNode> request = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            try (exchange) {
                request.set(json.readTree(exchange.getRequestBody()));
                byte[] response = """
                        {"data":[{"index":0,"embedding":[0.1,0.2]}],"usage":{"prompt_tokens":1,"total_tokens":1}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            StudyProperties properties = new StudyProperties();
            properties.setEmbeddingApiKey("test-key");
            properties.setEmbeddingBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            StudyAiConfig config = new StudyAiConfig();

            config.studyEmbeddingModel(properties).embed("课程字幕");
            assertEquals("BAAI/bge-m3", request.get().path("model").asText());
            assertFalse(request.get().has("dimensions"));

            properties.setEmbeddingModel("text-embedding-3-small");
            properties.setEmbeddingDimension(512);
            config.studyEmbeddingModel(properties).embed("课程字幕");
            assertEquals(512, request.get().path("dimensions").asInt());
        } finally {
            server.stop(0);
        }
    }
}
