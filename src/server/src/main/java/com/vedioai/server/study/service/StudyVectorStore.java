package com.vedioai.server.study.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.vedioai.server.study.config.StudyProperties;

import dev.langchain4j.community.store.embedding.redis.RedisEmbeddingStore;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.search.Document;
import redis.clients.jedis.search.Query;
import redis.clients.jedis.search.SearchResult;
import redis.clients.jedis.search.schemafields.NumericField;
import redis.clients.jedis.search.schemafields.SchemaField;
import redis.clients.jedis.search.schemafields.TagField;

/**
 * Lazy Redis Stack vector store on DB 0 backed by LangChain4j {@link RedisEmbeddingStore}
 * and {@link JedisPooled}. Lazily connects on demand so Spring context startup succeeds even
 * when Redis is unavailable (e.g. Phase2RedisOutageIT).
 */
@Component
public class StudyVectorStore {

    private static final Logger log = LoggerFactory.getLogger(StudyVectorStore.class);
    private static final Pattern TAG_SPECIAL = Pattern.compile("[\\p{Punct}\\s&&[^_]]");

    public static final String FIELD_OWNER_ID = "owner_id";
    public static final String FIELD_MEDIA_VER = "media_ver";
    public static final String FIELD_MEDIA_UID = "media_uid";
    public static final String FIELD_CHUNK_UID = "chunk_uid";
    public static final String FIELD_GRANULARITY = "granularity";
    public static final String FIELD_START_MS = "start_ms";
    public static final String FIELD_END_MS = "end_ms";

    private final StudyProperties properties;
    private final String redisHost;
    private final int redisPort;
    private final String redisUsername;
    private final String redisPassword;

    private volatile JedisPooled jedis;
    private volatile RedisEmbeddingStore store;
    private final Object initLock = new Object();

    public StudyVectorStore(
            StudyProperties properties,
            @Value("${spring.data.redis.host:127.0.0.1}") String redisHost,
            @Value("${spring.data.redis.port:6379}") int redisPort,
            @Value("${spring.data.redis.username:}") String redisUsername,
            @Value("${spring.data.redis.password:}") String redisPassword) {

        this.properties = properties;
        this.redisHost = redisHost;
        this.redisPort = redisPort;
        this.redisUsername = redisUsername;
        this.redisPassword = redisPassword;
    }

    public void upsertChunks(List<VectorDocument> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        RedisEmbeddingStore embeddingStore = ensureStore();
        List<String> ids = new ArrayList<>(documents.size());
        List<Embedding> embeddings = new ArrayList<>(documents.size());
        List<TextSegment> segments = new ArrayList<>(documents.size());
        for (VectorDocument doc : documents) {
            ids.add(doc.chunkUid());
            embeddings.add(doc.embedding());
            Metadata metadata = new Metadata();
            metadata.put(FIELD_OWNER_ID, doc.ownerId());
            metadata.put(FIELD_MEDIA_VER, doc.mediaVer());
            metadata.put(FIELD_MEDIA_UID, doc.mediaUid());
            metadata.put(FIELD_CHUNK_UID, doc.chunkUid());
            metadata.put(FIELD_GRANULARITY, doc.granularity());
            metadata.put(FIELD_START_MS, doc.startMs());
            metadata.put(FIELD_END_MS, doc.endMs());
            segments.add(TextSegment.from(doc.text(), metadata));
        }
        embeddingStore.addAll(ids, embeddings, segments);
    }

    public List<VectorHit> search(
            String ownerId,
            List<String> allowedMediaVers,
            Embedding queryEmbedding,
            int maxResults) {

        if (allowedMediaVers == null || allowedMediaVers.isEmpty() || queryEmbedding == null) {
            return List.of();
        }
        RedisEmbeddingStore embeddingStore = ensureStore();
        Filter filter = MetadataFilterBuilder.metadataKey(FIELD_OWNER_ID).isEqualTo(ownerId)
                .and(MetadataFilterBuilder.metadataKey(FIELD_MEDIA_VER).isIn(allowedMediaVers));
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .filter(filter)
                .maxResults(Math.max(1, maxResults))
                .build();
        EmbeddingSearchResult<TextSegment> result = embeddingStore.search(request);
        List<VectorHit> hits = new ArrayList<>();
        for (EmbeddingMatch<TextSegment> match : result.matches()) {
            TextSegment segment = match.embedded();
            if (segment == null || segment.metadata() == null) {
                continue;
            }
            String chunkUid = segment.metadata().getString(FIELD_CHUNK_UID);
            if (chunkUid == null || chunkUid.isBlank()) {
                chunkUid = match.embeddingId();
            }
            hits.add(new VectorHit(
                    chunkUid,
                    segment.metadata().getString(FIELD_MEDIA_UID),
                    segment.metadata().getString(FIELD_MEDIA_VER),
                    match.score()));
        }
        return List.copyOf(hits);
    }

    public long countByMediaVer(String ownerId, String mediaVer) {
        ensureStore();
        String queryStr = tagEq(FIELD_OWNER_ID, ownerId) + " " + tagEq(FIELD_MEDIA_VER, mediaVer);
        Query query = new Query(queryStr).limit(0, 0).setNoContent().dialect(2);
        SearchResult result = jedisClient().ftSearch(properties.getRedisIndexName(), query);
        return result.getTotalResults();
    }

    public boolean isIndexHealthyWithMediaVer(String ownerId, String mediaVer) {
        try {
            if (!indexExists()) {
                return false;
            }
            return countByMediaVer(ownerId, mediaVer) > 0;
        } catch (RuntimeException exception) {
            log.warn("study_vector_health_check_failed mediaVer={} reason={}",
                    mediaVer, exception.getMessage());
            return false;
        }
    }

    public void deleteByMediaVer(String ownerId, String mediaVer, Collection<String> knownChunkUids) {
        try {
            deleteKnownIds(knownChunkUids);
            if (indexExists()) {
                String queryStr = tagEq(FIELD_OWNER_ID, ownerId) + " " + tagEq(FIELD_MEDIA_VER, mediaVer);
                deleteAllMatchingQuery(queryStr);
            }
        } catch (RuntimeException exception) {
            log.warn("study_vector_delete_version_failed mediaVer={} reason={}",
                    mediaVer, exception.getMessage());
        }
    }

    public void deleteByMedia(String ownerId, String mediaUid, Collection<String> knownChunkUids) {
        try {
            deleteKnownIds(knownChunkUids);
            if (indexExists()) {
                String queryStr = tagEq(FIELD_OWNER_ID, ownerId) + " " + tagEq(FIELD_MEDIA_UID, mediaUid);
                deleteAllMatchingQuery(queryStr);
            }
        } catch (RuntimeException exception) {
            log.warn("study_vector_delete_media_failed mediaUid={} reason={}",
                    mediaUid, exception.getMessage());
        }
    }

    private void deleteKnownIds(Collection<String> chunkUids) {
        if (chunkUids == null || chunkUids.isEmpty()) {
            return;
        }
        String prefix = properties.getRedisPrefix();
        String[] keys = chunkUids.stream()
                .filter(uid -> uid != null && !uid.isBlank())
                .map(uid -> prefix + uid)
                .toArray(String[]::new);
        if (keys.length > 0) {
            jedisClient().del(keys);
        }
    }

    // Loops ftSearch because RediSearch defaults to 10 results per query.
    private void deleteAllMatchingQuery(String queryStr) {
        JedisPooled client = jedisClient();
        for (int round = 0; round < 100; round++) {
            Query query = new Query(queryStr).limit(0, 500).setNoContent().dialect(2);
            SearchResult result = client.ftSearch(properties.getRedisIndexName(), query);
            List<Document> docs = result.getDocuments();
            if (docs == null || docs.isEmpty()) {
                return;
            }
            String[] keys = docs.stream().map(Document::getId).toArray(String[]::new);
            client.del(keys);
            if (docs.size() < 500) {
                return;
            }
        }
    }

    private RedisEmbeddingStore ensureStore() {
        RedisEmbeddingStore existing = this.store;
        if (existing != null && indexExists()) {
            return existing;
        }
        synchronized (initLock) {
            if (this.store != null && indexExists()) {
                return this.store;
            }
            JedisPooled client = jedisClient();
            Map<String, SchemaField> metadataConfig = new LinkedHashMap<>();
            metadataConfig.put(FIELD_OWNER_ID, TagField.of("$." + FIELD_OWNER_ID).as(FIELD_OWNER_ID));
            metadataConfig.put(FIELD_MEDIA_VER, TagField.of("$." + FIELD_MEDIA_VER).as(FIELD_MEDIA_VER));
            metadataConfig.put(FIELD_MEDIA_UID, TagField.of("$." + FIELD_MEDIA_UID).as(FIELD_MEDIA_UID));
            metadataConfig.put(FIELD_CHUNK_UID, TagField.of("$." + FIELD_CHUNK_UID).as(FIELD_CHUNK_UID));
            metadataConfig.put(FIELD_GRANULARITY, TagField.of("$." + FIELD_GRANULARITY).as(FIELD_GRANULARITY));
            metadataConfig.put(FIELD_START_MS, NumericField.of("$." + FIELD_START_MS).as(FIELD_START_MS));
            metadataConfig.put(FIELD_END_MS, NumericField.of("$." + FIELD_END_MS).as(FIELD_END_MS));

            this.store = RedisEmbeddingStore.builder()
                    .unifiedJedis(client)
                    .indexName(properties.getRedisIndexName())
                    .prefix(properties.getRedisPrefix())
                    .dimension(properties.getEmbeddingDimension())
                    .metadataConfig(metadataConfig)
                    .build();
            return this.store;
        }
    }

    private JedisPooled jedisClient() {
        JedisPooled existing = this.jedis;
        if (existing != null) {
            return existing;
        }
        synchronized (initLock) {
            if (this.jedis == null) {
                DefaultJedisClientConfig.Builder cfg = DefaultJedisClientConfig.builder()
                        .database(0);
                if (redisUsername != null && !redisUsername.isBlank()) {
                    cfg.user(redisUsername);
                }
                if (redisPassword != null && !redisPassword.isBlank()) {
                    cfg.password(redisPassword);
                }
                this.jedis = new JedisPooled(new HostAndPort(redisHost, redisPort), cfg.build());
            }
            return this.jedis;
        }
    }

    private boolean indexExists() {
        try {
            jedisClient().ftInfo(properties.getRedisIndexName());
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static String tagEq(String field, String value) {
        return "@" + field + ":{" + escapeTag(value) + "}";
    }

    private static String escapeTag(String raw) {
        return TAG_SPECIAL.matcher(raw == null ? "" : raw).replaceAll("\\\\$0");
    }

    @PreDestroy
    public void close() {
        JedisPooled client = this.jedis;
        if (client != null) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // Best-effort shutdown cleanup.
            }
        }
    }

    public record VectorDocument(
            String ownerId,
            String mediaVer,
            String mediaUid,
            String chunkUid,
            String granularity,
            long startMs,
            long endMs,
            String text,
            Embedding embedding) {
    }

    public record VectorHit(
            String chunkUid,
            String mediaUid,
            String mediaVer,
            double score) {
    }
}
