package com.hm.badminton;

import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.rag.KnowledgeRetriever;
import com.hm.badminton.service.agent.impl.AgentKnowledgeRetriever;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 接缝实现单测：委托语义 + 「异常不出接缝」+ 开关注解。
 *
 * <p>开关关闭时 Bean 不注册，图侧 ObjectProvider 取不到就走降级——这条路径由
 * {@code AgentGraphWorkflowTest} 的既有用例覆盖，这里只钉住注解与异常边界，
 * 避免以后有人把 @ConditionalOnProperty 删掉（那会让「关开关」变成「检索照样跑」）。</p>
 */
class KnowledgeAgentRetrieverTest {

    private final KnowledgeRetriever delegate = mock(KnowledgeRetriever.class);

    @Test
    void shouldDelegateToKnowledgeRetriever() {
        List<AgentKnowledgeHit> expected = List.of(new AgentKnowledgeHit());
        when(delegate.retrieve("EQ-0003 质保多久", "product", "3", 5)).thenReturn(expected);

        List<AgentKnowledgeHit> hits = new AgentKnowledgeRetriever(delegate)
                .retrieve("EQ-0003 质保多久", "product", "3", 5);

        assertThat(hits).isSameAs(expected);
        verify(delegate).retrieve("EQ-0003 质保多久", "product", "3", 5);
    }

    @Test
    void shouldSwallowExceptionAndReturnEmptyList() {
        when(delegate.retrieve(any(), any(), any(), anyInt()))
                .thenThrow(new IllegalStateException("milvus down"));

        assertThatCode(() -> assertThat(new AgentKnowledgeRetriever(delegate)
                .retrieve("EQ-0003 质保多久", null, null, 5)).isEmpty())
                .doesNotThrowAnyException();
    }

    @Test
    void shouldReturnEmptyListWhenDelegateReturnsNull() {
        when(delegate.retrieve(any(), any(), any(), anyInt())).thenReturn(null);

        assertThat(new AgentKnowledgeRetriever(delegate).retrieve("随便问问", null, null, 5)).isEmpty();
    }

    @Test
    void shouldBeConditionalOnKnowledgeRagEnabledSwitch() {
        ConditionalOnProperty annotation = AgentKnowledgeRetriever.class
                .getAnnotation(ConditionalOnProperty.class);

        assertThat(annotation).isNotNull();
        assertThat(annotation.prefix()).isEqualTo("hm.agent");
        assertThat(annotation.name()).containsExactly("knowledge-rag-enabled");
        assertThat(annotation.havingValue()).isEqualTo("true");
        assertThat(annotation.matchIfMissing()).isTrue();
    }
}
