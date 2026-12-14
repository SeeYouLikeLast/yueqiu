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
 * Milvus REST v2 混合检索客户端：dense(L2) + sparse(BM25) → RRFRanker。
 *
 * <p>为什么走 REST 而不是 Java SDK：本任务不允许改 pom，而 Milvus Java SDK 是新增依赖；
 * REST v2 的 advanced_search 已经能完整表达双路召回 + RRF 融合，与离线验收脚本参数一致。</p>
 *
 * <p>为什么实体过滤放进每路 search 的 filter：Milvus 的标量过滤在召回阶段生效，
 * 才能避免同构文档占满候选池；若召回后再过滤，Top-20 里可能全是别的商品。</p>
 */
@Component
public class MilvusSearchClient {

    private static final Logger log = LoggerFactory.getLogger(MilvusSearchClient.class);

    private final KnowledgeProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public MilvusSearchClient(KnowledgeProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /**
     * 一条子块命中。distance 是 RRF 融合分（量级约 1/(k+rank)，不是 0~1 相似度），
     * 只用于排序兜底，最终 score 由精排给出。
     */
    public record MilvusChildHit(String text,
                                 String entityId,
                                 String entityType,
                                 String parentId,
                                 double distance) {
    }

    /**
     * @param dense     查询向量（1024 维）
     * @param queryText 原始查询文本，BM25 一路直接用文本
     * @param expr      标量过滤表达式，空串表示不过滤
     * @param limit     融合后返回条数
     */
    public List<MilvusChildHit> hybridSearch(float[] dense, String queryText, String expr, int limit)
            throws Exception {
        KnowledgeProperties.Milvus config = properties.getMilvus();
        int recall = Math.max(1, config.getRecallLimit());
        int topLimit = Math.max(1, Math.min(limit, recall * 2));

        Map<String, Object> denseSearch = new LinkedHashMap<>();
        denseSearch.put("data", List.of(toList(dense)));
        denseSearch.put("annsField", "dense");
        denseSearch.put("metricType", "L2");
        denseSearch.put("limit", recall);
        applyFilter(denseSearch, expr);

        Map<String, Object> sparseSearch = new LinkedHashMap<>();
        sparseSearch.put("data", List.of(queryText));
        sparseSearch.put("annsField", "sparse");
        sparseSearch.put("metricType", "BM25");
        sparseSearch.put("limit", recall);
        applyFilter(sparseSearch, expr);

        Map<String, Object> rerank = new LinkedHashMap<>();
        rerank.put("strategy", "rrf");
        rerank.put("params", Map.of("k", config.getRrfK()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("collectionName", config.getCollection());
        body.put("search", List.of(denseSearch, sparseSearch));
        body.put("rerank", rerank);
        body.put("limit", topLimit);
        body.put("outputFields", List.of("text", "entity_id", "entity_type", "parent_id"));

        String url = trimTrailingSlash(config.getUri()) + "/v2/vectordb/entities/advanced_search";
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(500, config.getTimeoutMillis())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("milvus http " + response.statusCode() + ": "
                    + abbreviate(response.body()));
        }
        JsonNode root = objectMapper.readTree(response.body());
        if (root.path("code").asInt(-1) != 0) {
            throw new IllegalStateException("milvus error: " + abbreviate(response.body()));
        }
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            return List.of();
        }
        List<MilvusChildHit> hits = new ArrayList<>(data.size());
        for (JsonNode node : data) {
            String parentId = node.path("parent_id").asText("");
            String text = node.path("text").asText("");
            if (parentId.isBlank() || text.isBlank()) {
                continue;
            }
            hits.add(new MilvusChildHit(
                    text,
                    node.path("entity_id").asText(""),
                    node.path("entity_type").asText(""),
                    parentId,
                    node.path("distance").asDouble(0D)));
        }
        log.debug("knowledge.milvus hits={} expr={} limit={}", hits.size(), expr, topLimit);
        return hits;
    }

    private void applyFilter(Map<String, Object> search, String expr) {
        if (expr != null && !expr.isBlank()) {
            search.put("filter", expr);
        }
    }

    private List<Float> toList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float value : vector) {
            list.add(value);
        }
        return list;
    }

    private String trimTrailingSlash(String value) {
        return value != null && value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 300 ? value : value.substring(0, 300);
    }
}
