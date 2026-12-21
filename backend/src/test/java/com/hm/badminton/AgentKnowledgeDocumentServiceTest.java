package com.hm.badminton;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.dto.agent.AgentKnowledgeDocument;
import com.hm.badminton.rag.ParentChunkRepository;
import com.hm.badminton.service.agent.impl.AgentKnowledgeDocumentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 文档全文预览服务单测：只测组装与错误翻译，不连真实 PG。
 *
 * <p>真实数据链路由 `/agent/knowledge/documents/{docCode}` 冒烟单独验证；这里锁住
 * 「返回结构不丢章节顺序」「找不到 404」「PG 挂掉 503 而不是 500」三条边界。</p>
 */
class AgentKnowledgeDocumentServiceTest {

    private final ParentChunkRepository repository = mock(ParentChunkRepository.class);
    private AgentKnowledgeDocumentService service;

    @BeforeEach
    void setUp() {
        service = new AgentKnowledgeDocumentService(repository);
    }

    @Test
    void shouldReturnWholeDocumentInOriginalOrderAndNormalizeDocType() {
        ParentChunkRepository.DocumentContent content = new ParentChunkRepository.DocumentContent(
                "EQ-0001",
                "YUDONG 轻羽 5U 新手羽毛球拍",
                "GLOBAL",
                "EQ-0001-轻羽 5U 新手羽毛球拍-商品条款书.pdf",
                List.of(
                        new ParentChunkRepository.DocumentSection(1, "1.1 条款构成",
                                List.of("1 总则", "1.1 条款构成"), "本条款书由以下文件构成。"),
                        new ParentChunkRepository.DocumentSection(17, "5.1 质保范围与期限",
                                List.of("5 质量保证", "5.1 质保范围与期限"), "质保期为自签收之日起 3 个月。")));
        when(repository.findDocument("EQ-0001")).thenReturn(content);

        AgentKnowledgeDocument document = service.getDocument(" eq-0001 ");

        verify(repository).findDocument("EQ-0001");
        assertThat(document.getDocCode()).isEqualTo("EQ-0001");
        assertThat(document.getTitle()).isEqualTo("YUDONG 轻羽 5U 新手羽毛球拍");
        assertThat(document.getDocType()).isEqualTo("global");
        assertThat(document.getSourceFile()).isEqualTo("EQ-0001-轻羽 5U 新手羽毛球拍-商品条款书.pdf");
        assertThat(document.getSections()).extracting(AgentKnowledgeDocument.Section::getChunkNo)
                .containsExactly(1, 17);
        assertThat(document.getSections().get(1).getSectionPath())
                .containsExactly("5 质量保证", "5.1 质保范围与期限");
        assertThat(document.getSections().get(1).getContent()).contains("3 个月");
    }

    @Test
    void shouldRejectUnknownDocumentWith404() {
        when(repository.findDocument("EQ-9999")).thenReturn(null);

        assertThatThrownBy(() -> service.getDocument("EQ-9999"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).code()).isEqualTo(404));
    }

    @Test
    void shouldTranslateRepositoryFailureTo503() {
        when(repository.findDocument("EQ-0001")).thenThrow(new IllegalStateException("connection refused"));

        assertThatThrownBy(() -> service.getDocument("EQ-0001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException business = (BusinessException) ex;
                    assertThat(business.code()).isEqualTo(503);
                    assertThat(business.getMessage()).doesNotContain("connection refused");
                });
    }

    @Test
    void shouldRejectMalformedDocCodeBeforeTouchingPg() {
        assertThatThrownBy(() -> service.getDocument("../rag_documents"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).code()).isEqualTo(400));
        verifyNoInteractions(repository);
    }
}
