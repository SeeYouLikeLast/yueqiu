package com.hm.badminton;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.rag.DashScopeEmbeddingClient;
import com.hm.badminton.rag.DashScopeRerankClient;
import com.hm.badminton.rag.KnowledgeEntityResolver;
import com.hm.badminton.rag.KnowledgeEntityScope;
import com.hm.badminton.rag.KnowledgeProperties;
import com.hm.badminton.rag.KnowledgeRetriever;
import com.hm.badminton.rag.MilvusSearchClient;
import com.hm.badminton.rag.ParentChunkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 检索编排单测：精排分传递、父块去重、降级不改契约。
 *
 * <p>这一层全部用 mock，不碰真实 Milvus / PG：单测要能离线跑，真实链路的验收在
 * 交付记录里用 14 条 query 单独跑一遍。</p>
 */
class KnowledgeRetrieverTest {

    private static final float[] VECTOR = new float[1024];

    private final KnowledgeProperties properties = new KnowledgeProperties();
    private final KnowledgeEntityResolver entityResolver = mock(KnowledgeEntityResolver.class);
    private final DashScopeEmbeddingClient embeddingClient = mock(DashScopeEmbeddingClient.class);
    private final MilvusSearchClient milvusSearchClient = mock(MilvusSearchClient.class);
    private final DashScopeRerankClient rerankClient = mock(DashScopeRerankClient.class);
    private final ParentChunkRepository repository = mock(ParentChunkRepository.class);

    private KnowledgeRetriever retriever;

    @BeforeEach
    void setUp() {
        // ObjectMapper 只用于构造签名，本测试里客户端全部被 mock，不会真的发请求。
        assertThat(new ObjectMapper()).isNotNull();
        retriever = new KnowledgeRetriever(properties, entityResolver, embeddingClient,
                milvusSearchClient, rerankClient, repository);
        when(entityResolver.resolve(any(), any(), any()))
                .thenReturn(new KnowledgeEntityScope("product", List.of("3")));
        when(rerankClient.enabled()).thenReturn(true);
    }

    @Test
    void shouldMapParentChunkToHitAndKeepRerankScore() throws Exception {
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 0.01d), child("p2", "d2", 0.02d)));
        when(rerankClient.rerank(anyString(), any(), anyInt()))
                .thenReturn(List.of(new DashScopeRerankClient.RerankHit(1, 0.9123d),
                        new DashScopeRerankClient.RerankHit(0, 0.3000d)));
        when(repository.findParents(any())).thenReturn(Map.of(
                "p1", parent("p1", "EQ-0003", "product", "BE 破风 7 Pro"),
                "p2", parent("p2", "EQ-0003", "product", "BE 破风 7 Pro")));

        List<AgentKnowledgeHit> hits = retriever.retrieve("EQ-0003 质保多久", null, null, 5);

        assertThat(hits).hasSize(2);
        AgentKnowledgeHit top = hits.get(0);
        assertThat(top.getScore()).isEqualTo(0.9123d);
        assertThat(top.getEntityId()).isEqualTo("EQ-0003");
        assertThat(top.getEntityType()).isEqualTo("product");
        assertThat(top.getDocType()).isEqualTo("product");
        assertThat(top.getDocTitle()).isEqualTo("BE 破风 7 Pro");
        assertThat(top.getSectionPath()).containsExactly("10 常见问题答复口径", "10.5 质保多久");
        assertThat(top.getContent()).isEqualTo("父块全文");
        assertThat(top.getSourceFile()).isEqualTo("EQ-0003-破风 7 Pro.pdf");
        // 语料无页码，必须留空而不是编造
        assertThat(top.getPageNo()).isNull();
        assertThat(hits.get(1).getScore()).isEqualTo(0.3000d);
    }

    @Test
    void shouldPushEntityExprDownToMilvus() throws Exception {
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 0.01d)));
        when(rerankClient.rerank(anyString(), any(), anyInt()))
                .thenReturn(List.of(new DashScopeRerankClient.RerankHit(0, 0.8d)));
        when(repository.findParents(any())).thenReturn(Map.of(
                "p1", parent("p1", "EQ-0003", "product", "BE 破风 7 Pro")));

        retriever.retrieve("EQ-0003 质保多久", "product", null, 5);

        ArgumentCaptor<String> expr = ArgumentCaptor.forClass(String.class);
        verify(milvusSearchClient).hybridSearch(any(), anyString(), expr.capture(), anyInt());
        assertThat(expr.getValue()).isEqualTo("entity_id == \"3\" and entity_type == \"product\"");
    }

    @Test
    void shouldDeduplicateChildrenOfSameParentAndKeepBestScore() throws Exception {
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 0.01d), child("p1", "d1b", 0.01d),
                        child("p2", "d2", 0.02d)));
        when(rerankClient.rerank(anyString(), any(), anyInt()))
                .thenReturn(List.of(new DashScopeRerankClient.RerankHit(0, 0.5d),
                        new DashScopeRerankClient.RerankHit(1, 0.9d),
                        new DashScopeRerankClient.RerankHit(2, 0.7d)));
        when(repository.findParents(any())).thenReturn(Map.of(
                "p1", parent("p1", "EQ-0003", "product", "A"),
                "p2", parent("p2", "EQ-0003", "product", "A")));

        List<AgentKnowledgeHit> hits = retriever.retrieve("EQ-0003 质保多久", null, null, 5);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).getScore()).isEqualTo(0.9d);
        assertThat(hits.get(1).getScore()).isEqualTo(0.7d);
    }

    @Test
    void shouldFallBackToNormalizedRrfScoreWhenRerankDisabled() throws Exception {
        when(rerankClient.enabled()).thenReturn(false);
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        // rrfK=60 时两路都排第一的理论最大值是 2/61，故 2/61 归一化为 1.0、1/61 为 0.5。
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 2D / 61D), child("p2", "d2", 1D / 61D)));
        when(repository.findParents(any())).thenReturn(Map.of(
                "p1", parent("p1", "EQ-0003", "product", "A"),
                "p2", parent("p2", "EQ-0003", "product", "A")));

        List<AgentKnowledgeHit> hits = retriever.retrieve("EQ-0003 质保多久", null, null, 5);

        verify(rerankClient, never()).rerank(anyString(), any(), anyInt());
        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).getScore()).isCloseTo(1.0d, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(hits.get(1).getScore()).isCloseTo(0.5d, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    void shouldReturnEmptyInsteadOfThrowingWhenEmbeddingFails() throws Exception {
        when(embeddingClient.embed(anyString())).thenThrow(new IllegalStateException("dashscope down"));

        List<AgentKnowledgeHit> hits = retriever.retrieve("EQ-0003 质保多久", null, null, 5);

        assertThat(hits).isEmpty();
        verify(repository, never()).findParents(any());
    }

    @Test
    void shouldReturnEmptyInsteadOfThrowingWhenParentLookupFails() throws Exception {
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 0.01d)));
        when(rerankClient.rerank(anyString(), any(), anyInt()))
                .thenReturn(List.of(new DashScopeRerankClient.RerankHit(0, 0.8d)));
        when(repository.findParents(any())).thenThrow(new IllegalStateException("pg down"));

        List<AgentKnowledgeHit> hits = retriever.retrieve("EQ-0003 质保多久", null, null, 5);

        assertThat(hits).isEmpty();
    }

    @Test
    void shouldDropHitsWhoseParentWasDeleted() throws Exception {
        when(embeddingClient.embed(anyString())).thenReturn(VECTOR);
        when(milvusSearchClient.hybridSearch(any(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(child("p1", "d1", 0.01d)));
        when(rerankClient.rerank(anyString(), any(), anyInt()))
                .thenReturn(List.of(new DashScopeRerankClient.RerankHit(0, 0.8d)));
        when(repository.findParents(any())).thenReturn(Map.of());

        assertThat(retriever.retrieve("EQ-0003 质保多久", null, null, 5)).isEmpty();
    }

    @Test
    void shouldReturnEmptyForBlankQueryWithoutCallingDownstream() {
        assertThat(retriever.retrieve("   ", null, null, 5)).isEmpty();
        verify(entityResolver, never()).resolve(any(), any(), any());
    }

    private MilvusSearchClient.MilvusChildHit child(String parentId, String text, double distance) {
        return new MilvusSearchClient.MilvusChildHit(text, "3", "product", parentId, distance);
    }

    private ParentChunkRepository.ParentChunk parent(String parentId, String docCode,
                                                     String entityType, String title) {
        return new ParentChunkRepository.ParentChunk(parentId, "10.5 质保多久",
                List.of("10 常见问题答复口径", "10.5 质保多久"), "父块全文",
                docCode, title, entityType, "3", "EQ-0003-破风 7 Pro.pdf");
    }
}
