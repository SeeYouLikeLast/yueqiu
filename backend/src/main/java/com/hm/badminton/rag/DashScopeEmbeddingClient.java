package com.hm.badminton.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DashScope 兼容模式嵌入（text-embedding-v4，1024 维）。
 *
 * <p>为什么不用 Spring AI 的 EmbeddingModel：图里的轻量 RAG 已经在用 {@code EmbeddingModel}，
 * 但它的调用参数（模型、维度）由 spring.ai.dashscope 全局配置，和离线入库脚本的
 * {@code dimensions=1024} 解耦不了；集合维度一旦对不上，Milvus 会直接报维度错误。
 * 这里按 hm.knowledge.embedding.* 显式构造请求，保证「入库用什么维度，查询就用什么维度」。</p>
 */
@Component
public class DashScopeEmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeEmbeddingClient.class);

    private final KnowledgeProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DashScopeEmbeddingClient(KnowledgeProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /**
     * 单条查询向量。失败即抛异常，由 {@link KnowledgeRetriever} 统一决定降级方式
     * （检索层不能自己吞掉，否则无法区分「没查到」与「调不通」）。
     */
    public float[] embed(String text) throws Exception {
        KnowledgeProperties.Embedding config = properties.getEmbedding();
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("embedding query is blank");
        }
        String apiKey = config.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("hm.knowledge.embedding.api-key is not configured");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.getModel());
        body.put("input", List.of(text));
        body.put("dimensions", config.getDim());
        body.put("encoding_format", "float");

        HttpRequest request = HttpRequest.newBuilder(URI.create(config.getUrl()))
                .timeout(Duration.ofMillis(Math.max(500, config.getTimeoutMillis())))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("embedding http " + response.statusCode() + ": "
                    + abbreviate(response.body()));
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode embedding = root.path("data").path(0).path("embedding");
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException("embedding response has no vector");
        }
        int dim = config.getDim();
        if (dim > 0 && embedding.size() != dim) {
            throw new IllegalStateException("embedding dim mismatch: expect " + dim
                    + " but got " + embedding.size());
        }
        float[] vector = new float[embedding.size()];
        for (int i = 0; i < embedding.size(); i++) {
            vector[i] = (float) embedding.get(i).asDouble();
        }
        log.debug("knowledge.embed ok dim={} chars={}", vector.length, text.length());
        return vector;
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200);
    }
}
