package com.vedioai.server;

import java.nio.file.Path;
import java.util.Objects;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

/** Rejects shared infrastructure before creating any test clients or listeners. */
public class IntegrationIsolation implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var env = context.getEnvironment();
        String jdbcUrl = env.getProperty("spring.datasource.url", "");
        require(jdbcUrl.startsWith("jdbc:mysql://127.0.0.1:13307/vedioai_test?"), "spring.datasource.url");
        require(Objects.equals(jdbcUrl, env.getProperty("spring.flyway.url", jdbcUrl)), "spring.flyway.url");
        unset(env, "spring.datasource.jndi-name");
        require("127.0.0.1".equals(env.getProperty("spring.data.redis.host")), "spring.data.redis.host");
        int redisPort = env.getProperty("spring.data.redis.port", Integer.class, 0);
        require(redisPort == 16379 || redisPort == 1, "spring.data.redis.port");
        unset(env, "spring.data.redis.url");
        unset(env, "spring.data.redis.cluster.nodes");
        unset(env, "spring.data.redis.sentinel.nodes");
        require("127.0.0.1".equals(env.getProperty("spring.rabbitmq.host"))
                && "15673".equals(env.getProperty("spring.rabbitmq.port"))
                && "vedioai_test".equals(env.getProperty("spring.rabbitmq.virtual-host")), "spring.rabbitmq");
        unset(env, "spring.rabbitmq.addresses");
        require("127.0.0.1".equals(env.getProperty("spring.mail.host"))
                && "11025".equals(env.getProperty("spring.mail.port"))
                && "local-catcher".equals(env.getProperty("vedioai.auth.mail.delivery-mode")), "spring.mail");
        require("local".equals(env.getProperty("vedioai.media.storage-type")), "vedioai.media.storage-type");
        localOutput(env, "vedioai.media.storage-root");
        localOutput(env, "vedioai.publish.local-root");
    }

    private static void unset(Environment env, String key) {
        require(env.getProperty(key, "").isBlank(), key);
    }

    private static void localOutput(Environment env, String key) {
        String value = env.getProperty(key, "");
        require(!value.isBlank() && Path.of(value).toAbsolutePath().normalize()
                .startsWith(Path.of("target").toAbsolutePath().normalize()), key);
    }

    private static void require(boolean valid, String key) {
        if (!valid) {
            throw new IllegalStateException("Integration test isolation check failed: " + key);
        }
    }
}
