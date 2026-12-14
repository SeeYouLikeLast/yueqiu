package com.hm.badminton;

import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import com.hm.badminton.service.agent.impl.AgentIntentRouter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentIntentRouterTest {

    private final AgentIntentRouter router = new AgentIntentRouter();

    @Test
    void wholeSentenceGreetingGoesToChitchat() {
        assertThat(router.route("你好", null)).isEqualTo(AgentRouteIntent.CHITCHAT);
        assertThat(router.route("谢谢！", null)).isEqualTo(AgentRouteIntent.CHITCHAT);
        assertThat(router.route("你能做什么", null)).isEqualTo(AgentRouteIntent.CHITCHAT);
    }

    @Test
    void greetingWithBusinessQuestionStaysOnRecommend() {
        // 「你好」只是开场，真正的需求是找场地，不能被整句寒暄吞掉。
        assertThat(router.route("你好，今晚附近打羽毛球", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
    }

    @Test
    void complaintGoesToHumanBeforeAnyBusinessRule() {
        assertThat(router.route("我要投诉你们推荐的场地", null)).isEqualTo(AgentRouteIntent.HUMAN);
        assertThat(router.route("转人工", null)).isEqualTo(AgentRouteIntent.HUMAN);
    }

    @Test
    void bookingRuleIntentGoesToKnowledgeQa() {
        AgentRequirement requirement = new AgentRequirement();
        requirement.setIntents(List.of("BOOKING_RULES"));

        assertThat(router.route("退款规则是什么", requirement)).isEqualTo(AgentRouteIntent.RAG_QA);
    }

    @Test
    void specificationQuestionWithoutRecommendKeywordGoesToKnowledgeQa() {
        assertThat(router.route("羽毛球拍拉多少磅合适", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("这个场地几点关门", null)).isEqualTo(AgentRouteIntent.RAG_QA);
    }

    @Test
    void strongRecommendSignalOverridesKnowledgeWords() {
        assertThat(router.route("推荐一款适合新手的球拍", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
        // 「停车」是资料词，但这句要的是候选场所，仍应走推荐。
        assertThat(router.route("附近有没有停车方便的场馆", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
    }

    @Test
    void focusReferenceIsDetectedForFollowUpQuestions() {
        assertThat(router.isFocusReference("这个场地几点关门")).isTrue();
        assertThat(router.isFocusReference("那家店能退吗")).isTrue();
        assertThat(router.isFocusReference("帮我找今晚的场地")).isFalse();
    }

    @Test
    void chitchatReplyChangesWithSocialType() {
        assertThat(router.chitchatReply("你好")).startsWith("你好");
        assertThat(router.chitchatReply("谢谢")).startsWith("不客气");
        assertThat(router.chitchatReply("你能做什么")).contains("约个球");
    }
}
