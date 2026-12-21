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

    /**
     * TASK-001 端到端验收实测被误判进推荐路径的 6 条资料型问题。
     * 它们都有明确答案在语料里，且不含任何强推荐动作词，必须进知识检索。
     */
    @Test
    void domainFaultAndRuleQuestionsGoToKnowledgeQa() {
        assertThat(router.route("球鞋开胶了怎么处理", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("拍框断了算谁的", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("私教几个人开课", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("足球打多少气压", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("篮球和足球的球能混用吗", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("这个拍子适合什么水平的人", null)).isEqualTo(AgentRouteIntent.RAG_QA);
    }

    /** 补词后的守卫：资料词出现在「要候选」的句子里时，强推荐词仍然优先。 */
    @Test
    void recommendIntentSurvivesExpandedKnowledgeWords() {
        assertThat(router.route("附近哪里能维修球拍", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
        assertThat(router.route("推荐一个适合什么水平都能打的场地", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
        assertThat(router.route("找个私教课便宜点的场地", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
        assertThat(router.route("帮我找今晚气压正常的足球场", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
    }

    /** 首页仍保留「推荐新手装备」为推荐链路；资料型问题走知识检索。 */
    @Test
    void welcomeQuickQuestionTriggersKnowledgeRetrieval() {
        assertThat(router.route("羽毛球拍质保多久", null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.route("推荐新手装备", null)).isEqualTo(AgentRouteIntent.RECOMMEND);
    }

    /** 推荐出装备后的追问「这款装备质保多久？」：量词指代必须识别，才能把上一轮装备锚点带进检索。 */
    @Test
    void quantifierReferencesCarryFocusIntoKnowledgeRetrieval() {
        String followUp = "这款装备质保多久？";
        assertThat(router.isFocusReference(followUp)).isTrue();
        assertThat(router.route(followUp, null)).isEqualTo(AgentRouteIntent.RAG_QA);
        assertThat(router.isFocusReference("这件适合新手吗")).isTrue();
        assertThat(router.isFocusReference("这把拍子保修多久")).isTrue();
        assertThat(router.isFocusReference("这双球鞋开胶了怎么处理")).isTrue();
        assertThat(router.isFocusReference("帮我找今晚的场地")).isFalse();
    }

    /** 顾问模式的路由信号：业务相关消息直接进子 Agent，无业务信号的模糊消息才交模型兜底。 */
    @Test
    void businessSignalSeparatesAdvisorRequestsFromAmbiguousChat() {
        assertThat(router.hasBusinessSignal("推荐新手装备", null)).isTrue();
        assertThat(router.hasBusinessSignal("今晚附近能打球吗", null)).isTrue();
        assertThat(router.hasBusinessSignal("这款装备质保多久？", null)).isTrue();
        assertThat(router.hasBusinessSignal("今晚有什么球局", null)).isTrue();
        assertThat(router.hasBusinessSignal("随便聊聊", null)).isFalse();
        assertThat(router.hasBusinessSignal("今天天气不错", null)).isFalse();
        assertThat(router.hasBusinessSignal("在吗", null)).isFalse();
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
