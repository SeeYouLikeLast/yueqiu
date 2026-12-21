package com.hm.badminton;

import com.hm.badminton.service.agent.advisor.AgentLlmIntentRouter;
import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentLlmIntentRouterTest {

    @Test
    void shouldParseThreeWayIntentFromModelText() {
        assertThat(AgentLlmIntentRouter.parse("{\"intent\":\"advisor\",\"reason\":\"业务\"}"))
                .isEqualTo(AgentRouteIntent.ADVISOR);
        assertThat(AgentLlmIntentRouter.parse("```json\n{\"intent\":\"chitchat\",\"reason\":\"闲聊\"}\n```"))
                .isEqualTo(AgentRouteIntent.CHITCHAT);
        assertThat(AgentLlmIntentRouter.parse("{\"intent\":\"human\",\"reason\":\"投诉\"}"))
                .isEqualTo(AgentRouteIntent.HUMAN);
        // 同义意图归到顾问子 Agent；未知/损坏输出返回 null，由调用方保守落到 advisor。
        assertThat(AgentLlmIntentRouter.parse("{\"intent\":\"recommend\"}")).isEqualTo(AgentRouteIntent.ADVISOR);
        assertThat(AgentLlmIntentRouter.parse("{\"intent\":\"rag_qa\"}")).isEqualTo(AgentRouteIntent.ADVISOR);
        assertThat(AgentLlmIntentRouter.parse("{\"intent\":\"fallback\"}")).isNull();
        assertThat(AgentLlmIntentRouter.parse("not a json")).isNull();
        assertThat(AgentLlmIntentRouter.parse(null)).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSkipModelWhenBuilderUnavailable() {
        ObjectProvider<ChatClient.Builder> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        AgentLlmIntentRouter router = new AgentLlmIntentRouter(provider);
        assertThat(router.classify("嗯…那个")).isNull();
        assertThat(router.classify("  ")).isNull();
    }
}
