package com.hm.badminton.rag;

import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 知识检索编排：实体解析 → 嵌入 → Milvus 混合召回 → 精排 → PG 父块回查 → 映射为 DTO。
 *
 * <p>之所以用「子块召回 + 父块回查」两级：子块 500 字便于向量与 BM25 命中，父块是完整条款，
 * 模型只有拿到完整条款才不会把「5.1 质保范围」和「5.3 除外责任」混着答。</p>
 *
 * <p>失败策略：这里所有异常都收敛成空列表（并从日志留痕），因为知识检索是「锦上添花」，
 * 它的失败绝不能让图侧抛异常——图侧还有一层证据门禁兜底，会如实回答「没查到」。</p>
 */
@Component
public class KnowledgeRetriever {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetriever.class);
    private static final int MIN_TOP_K = 1;
    private static final int MAX_TOP_K = 10;
    /** 精排只看子块正文前若干字，条款开头就点了题，喂全文只会拉高延迟。 */
    private static final int RERANK_TEXT_LIMIT = 1200;

    private final KnowledgeProperties properties;
    private final KnowledgeEntityResolver entityResolver;
    private final DashScopeEmbeddingClient embeddingClient;
    private final MilvusSearchClient milvusSearchClient;
    private final DashScopeRerankClient rerankClient;
    private final ParentChunkRepository parentChunkRepository;

    public KnowledgeRetriever(KnowledgeProperties properties,
                              KnowledgeEntityResolver entityResolver,
                              DashScopeEmbeddingClient embeddingClient,
                              MilvusSearchClient milvusSearchClient,
                              DashScopeRerankClient rerankClient,
                              ParentChunkRepository parentChunkRepository) {
        this.properties = properties;
        this.entityResolver = entityResolver;
        this.embeddingClient = embeddingClient;
        this.milvusSearchClient = milvusSearchClient;
        this.rerankClient = rerankClient;
        this.parentChunkRepository = parentChunkRepository;
    }

    /** 检索候选：子块 + 精排/融合分。 */
    private record Candidate(MilvusSearchClient.MilvusChildHit child, double score) {
    }

    public List<AgentKnowledgeHit> retrieve(String query, String entityType, String entityId, int topK) {
        String text = query == null ? "" : query.trim();
        if (text.isEmpty()) {
            return List.of();
        }
        int limit = Math.max(MIN_TOP_K, Math.min(topK, MAX_TOP_K));
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(500L, properties.getRetrieveBudgetMillis()));
        long startedAt = System.nanoTime();
        try {
            KnowledgeEntityScope scope = entityResolver.resolve(text, entityType, entityId);
            String expr = scope.toMilvusExpr();
            float[] vector = embeddingClient.embed(text);
            List<MilvusSearchClient.MilvusChildHit> children = milvusSearchClient.hybridSearch(
                    vector, text, expr, Math.max(limit, properties.getMilvus().getRecallLimit()));
            if (children.isEmpty()) {
                log.info("knowledge.retrieve empty query={} expr={} elapsedMs={}",
                        abbreviate(text), expr, elapsedMillis(startedAt));
                return List.of();
            }
            List<Candidate> ranked = rank(text, children, limit, deadlineNanos);
            List<Candidate> unique = dedupeByParent(ranked, limit);
            Map<String, ParentChunkRepository.ParentChunk> parents =
                    parentChunkRepository.findParents(unique.stream()
                            .map(candidate -> candidate.child().parentId())
                            .toList());
            List<AgentKnowledgeHit> hits = new ArrayList<>(unique.size());
            for (Candidate candidate : unique) {
                ParentChunkRepository.ParentChunk parent = parents.get(candidate.child().parentId());
                if (parent == null) {
                    // 子块指向的父块已被重建删除：宁可少一条，也不要拿子块残缺正文冒充条款原文。
                    continue;
                }
                hits.add(toHit(parent, candidate.score()));
            }
            log.info("knowledge.retrieve query={} expr={} candidates={} hits={} elapsedMs={}",
                    abbreviate(text), expr, children.size(), hits.size(), elapsedMillis(startedAt));
            return hits;
        } catch (Exception ex) {
            log.warn("knowledge.retrieve failed query={} reason={} message={} elapsedMs={}",
                    abbreviate(text), ex.getClass().getSimpleName(), ex.getMessage(),
                    elapsedMillis(startedAt));
            return List.of();
        }
    }

    /**
     * 精排优先，精排关闭或超预算时退回 RRF 名次分。
     *
     * <p>RRF 分本身只有 1/(k+rank) 量级，直接当 score 会全部低于证据门禁（0.35）；
     * 所以按「两路都排第一」的理论最大值归一化到 0~1，虽然不等于语义相关性，
     * 但保住了「排序靠前的能过门禁、靠后的过不了」这条语义。</p>
     */
    private List<Candidate> rank(String query, List<MilvusSearchClient.MilvusChildHit> children,
                                 int limit, long deadlineNanos) {
        if (rerankEnabled() && System.nanoTime() < deadlineNanos) {
            try {
                List<String> documents = new ArrayList<>(children.size());
                for (MilvusSearchClient.MilvusChildHit child : children) {
                    documents.add(limitText(child.text(), RERANK_TEXT_LIMIT));
                }
                int topN = Math.min(limit * 2, documents.size());
                List<DashScopeRerankClient.RerankHit> reranked = rerankClient.rerank(query, documents, topN);
                if (!reranked.isEmpty()) {
                    List<Candidate> ranked = new ArrayList<>(reranked.size());
                    for (DashScopeRerankClient.RerankHit hit : reranked) {
                        ranked.add(new Candidate(children.get(hit.index()), clampScore(hit.score())));
                    }
                    return ranked;
                }
                log.warn("knowledge.rerank returned nothing, fallback to rrf score");
            } catch (Exception ex) {
                log.warn("knowledge.rerank failed, fallback to rrf score reason={} message={}",
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        List<Candidate> fallback = new ArrayList<>(children.size());
        for (MilvusSearchClient.MilvusChildHit child : children) {
            fallback.add(new Candidate(child, rrfScore(child.distance())));
        }
        fallback.sort((left, right) -> Double.compare(right.score(), left.score()));
        return fallback;
    }

    /**
     * 同一父块的多条子块只保留最高分那条。
     *
     * <p>不做这一步会出现「引用 3 条其实是一节内容（同一段条款）」，前端出处卡重复，
     * 模型也会把同一段反复当不同证据。</p>
     */
    private List<Candidate> dedupeByParent(List<Candidate> ranked, int limit) {
        LinkedHashMap<String, Candidate> unique = new LinkedHashMap<>();
        for (Candidate candidate : ranked) {
            String parentId = candidate.child().parentId();
            Candidate existing = unique.get(parentId);
            if (existing == null || candidate.score() > existing.score()) {
                unique.put(parentId, candidate);
            }
            if (unique.size() >= limit && existing == null) {
                break;
            }
        }
        List<Candidate> result = new ArrayList<>(unique.values());
        result.sort((left, right) -> Double.compare(right.score(), left.score()));
        return result.size() > limit ? new ArrayList<>(result.subList(0, limit)) : result;
    }

    private AgentKnowledgeHit toHit(ParentChunkRepository.ParentChunk parent, double score) {
        AgentKnowledgeHit hit = new AgentKnowledgeHit();
        String docType = normalizeDocType(parent.entityType());
        hit.setEntityType(docType);
        // 对外引用要给人看的编码（EQ-0003），不是数据库自增主键（3）。
        hit.setEntityId(parent.docCode());
        hit.setDocTitle(parent.docTitle());
        hit.setDocType(docType);
        hit.setSectionPath(parent.sectionPath() == null ? List.of() : parent.sectionPath());
        hit.setContent(parent.content());
        hit.setScore(score);
        hit.setSourceFile(parent.sourcePath());
        // 语料里没有页码信息，留空；编造页码会让「出处」变成假证据。
        hit.setPageNo(null);
        return hit;
    }

    private boolean rerankEnabled() {
        return rerankClient != null && rerankClient.enabled();
    }

    private double rrfScore(double distance) {
        int rrfK = properties.getMilvus().getRrfK();
        double maxScore = 2D / (Math.max(1, rrfK) + 1);
        if (distance <= 0) {
            return 0D;
        }
        return clampScore(distance / maxScore);
    }

    private double clampScore(double score) {
        if (Double.isNaN(score) || score < 0) {
            return 0D;
        }
        return Math.min(1D, score);
    }

    private String normalizeDocType(String entityType) {
        if (entityType == null || entityType.isBlank()) {
            return "global";
        }
        return entityType.trim().toLowerCase(Locale.ROOT);
    }

    private String limitText(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    private String abbreviate(String value) {
        return value.length() <= 40 ? value : value.substring(0, 40) + "…";
    }

    private long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }
}
