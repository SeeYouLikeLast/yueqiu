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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DashScope 文本精排（qwen3.7-text-rerank）。
 *
 * <p>存在的理由：Milvus 的 RRF 分只是「两路里的名次倒数」，量级在 0.03 上下，既不能当 0~1 的
 * 相关性用，也分不清同构条款书里哪一份才是用户问的那份。精排给的 relevance_score 天然是
 * 0~1，可以直接喂给图侧的证据门禁（knowledge-min-score=0.35）。</p>
 */
@Component
public class DashScopeRerankClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeRerankClient.class);

    private final KnowledgeProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DashScopeRerankClient(KnowledgeProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /** 精排结果：原候选下标 + 0~1 相关性。 */
    public record RerankHit(int index, double score) {
    }

    public boolean enabled() {
        return properties.getRerank().isEnabled();
    }

    /**
     * @param query   检索语句
     * @param documents 候选子块原文，顺序与下标对应
     * @param topN    保留条数（调用方取 min(topK*2, n)）
     */
    public List<RerankHit> rerank(String query, List<String> documents, int topN) throws Exception {
        KnowledgeProperties.Rerank config = properties.getRerank();
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        String apiKey = config.getApiKey() == null || config.getApiKey().isBlank()
                ? properties.getEmbedding().getApiKey()
                : config.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("hm.knowledge.rerank api-key is not configured");
        }

        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("return_documents", false);
        parameters.put("top_n", Math.max(1, Math.min(topN, documents.size())));

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", query);
        input.put("documents", documents);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.getModel());
        body.put("input", input);
        body.put("parameters", parameters);

        HttpRequest request = HttpRequest.newBuilder(URI.create(config.getUrl()))
                .timeout(Duration.ofMillis(Math.max(500, config.getTimeoutMillis())))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("rerank http " + response.statusCode() + ": "
                    + abbreviate(response.body()));
        }
        JsonNode results = objectMapper.readTree(response.body()).path("output").path("results");
        if (!results.isArray()) {
            return List.of();
        }
        List<RerankHit> hits = new ArrayList<>(results.size());
        for (JsonNode node : results) {
            int index = node.path("index").asInt(-1);
            if (index < 0 || index >= documents.size()) {
                continue;
            }
            hits.add(new RerankHit(index, node.path("relevance_score").asDouble(0D)));
        }
        log.debug("knowledge.rerank in={} out={}", documents.size(), hits.size());
        return hits;
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200);
    }
}
