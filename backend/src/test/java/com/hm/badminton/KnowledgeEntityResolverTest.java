package com.hm.badminton;

import com.hm.badminton.rag.KnowledgeEntityResolver;
import com.hm.badminton.rag.KnowledgeEntityScope;
import com.hm.badminton.rag.ParentChunkRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 实体解析单测：覆盖「编号抽取 / 空实体不过滤 / 编码到主键的下推 / 无法下推时退化」。
 *
 * <p>真实数据事实（来自 PG 与 Milvus 实测）：Milvus 的 entity_id 是数据库数值主键，
 * EQ-0003→3、VN-0003→13、VN-0006→26，通用文档统一是 GLOBAL。</p>
 */
class KnowledgeEntityResolverTest {

    private final ParentChunkRepository repository = mock(ParentChunkRepository.class);
    private final KnowledgeEntityResolver resolver = new KnowledgeEntityResolver(repository);

    @Test
    void shouldExtractDocCodesInOrderWithoutDuplicates() {
        List<String> codes = resolver.extractDocCodes("eq-0003 和 EQ-0010 哪个好，EQ-0003 的质保呢");

        assertThat(codes).containsExactly("EQ-0003", "EQ-0010");
    }

    @Test
    void shouldNotExtractAnythingFromPlainQuestion() {
        assertThat(resolver.extractDocCodes("通勤馆晚上单场多少钱")).isEmpty();
        assertThat(resolver.extractDocCodes(null)).isEmpty();
    }

    @Test
    void shouldResolveCodeToMilvusNumericIdAndPushDownBothConditions() {
        when(repository.findDocuments(any())).thenReturn(Map.of(
                "EQ-0003", new ParentChunkRepository.DocumentRef("EQ-0003", "product", "3")));

        KnowledgeEntityScope scope = resolver.resolve("EQ-0003 质保多久", null, null);

        assertThat(scope.entityType()).isEqualTo("product");
        assertThat(scope.entityIds()).containsExactly("3");
        assertThat(scope.toMilvusExpr()).isEqualTo("entity_id == \"3\" and entity_type == \"product\"");
    }

    @Test
    void shouldUseUpstreamEntityIdBeforeQueryCode() {
        when(repository.findDocuments(any())).thenReturn(Map.of(
                "EQ-0003", new ParentChunkRepository.DocumentRef("EQ-0003", "product", "3")));

        KnowledgeEntityScope scope = resolver.resolve("这个拍子质保多久", "product", "7");

        assertThat(scope.entityIds()).containsExactly("7");
        assertThat(scope.toMilvusExpr()).isEqualTo("entity_id == \"7\" and entity_type == \"product\"");
    }

    @Test
    void shouldNotFilterWhenEntityIsAbsent() {
        KnowledgeEntityScope scope = resolver.resolve("开场前 3 小时退能退多少", null, null);

        assertThat(scope.isEmpty()).isTrue();
        assertThat(scope.toMilvusExpr()).isEmpty();
        verifyNoInteractions(repository);
    }

    @Test
    void shouldKeepOnlyEntityTypeWhenIdIsNotResolvable() {
        // 场所卡片传的是高德 POI id，语料里没有映射；强制按 id 过滤会一条都召不回。
        KnowledgeEntityScope scope = resolver.resolve("这个场地几点开门", "venue", "B0FFH8XYZ");

        assertThat(scope.entityType()).isEqualTo("venue");
        assertThat(scope.entityIds()).isEmpty();
        assertThat(scope.toMilvusExpr()).isEqualTo("entity_type == \"venue\"");
    }

    @Test
    void shouldNotFilterNumericIdWithoutTypeBecauseIdsCollideAcrossTypes() {
        // equipment.id=1 是 EQ-0001，venue.id=1 是 VN-0001，没类型就下推会把场馆条款带进商品答案。
        KnowledgeEntityScope scope = resolver.resolve("这个多少钱", null, "1");

        assertThat(scope.isEmpty()).isTrue();
    }

    @Test
    void shouldDropGlobalIdButKeepGlobalTypeFilter() {
        when(repository.findDocuments(any())).thenReturn(Map.of(
                "AF-02", new ParentChunkRepository.DocumentRef("AF-02", "GLOBAL", "GLOBAL")));

        KnowledgeEntityScope scope = resolver.resolve("AF-02 退改费率", null, null);

        assertThat(scope.effectiveIds()).isEmpty();
        assertThat(scope.toMilvusExpr()).isEqualTo("entity_type == \"GLOBAL\"");
    }

    @Test
    void shouldFallBackToTypePrefixWhenDocumentIsMissingFromPg() {
        when(repository.findDocuments(any())).thenReturn(Map.of());

        KnowledgeEntityScope scope = resolver.resolve("VN-0009 几点开门", null, null);

        assertThat(scope.entityType()).isEqualTo("venue");
        assertThat(scope.entityIds()).isEmpty();
        assertThat(scope.toMilvusExpr()).isEqualTo("entity_type == \"venue\"");
    }

    @Test
    void shouldBuildInExpressionForMultipleCodes() {
        when(repository.findDocuments(any())).thenReturn(Map.of(
                "EQ-0007", new ParentChunkRepository.DocumentRef("EQ-0007", "product", "7"),
                "EQ-0010", new ParentChunkRepository.DocumentRef("EQ-0010", "product", "10")));

        KnowledgeEntityScope scope = resolver.resolve("EQ-0007 和 EQ-0010 的球能混用吗", null, null);

        assertThat(scope.toMilvusExpr())
                .isEqualTo("entity_id in [\"7\", \"10\"] and entity_type == \"product\"");
    }
}
