package com.hm.badminton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.IAgentKnowledgeRetriever;
import com.hm.badminton.service.agent.advisor.AdvisorTurn;
import com.hm.badminton.service.agent.advisor.AgentKnowledgeTool;
import com.hm.badminton.service.agent.graph.AgentGraphProgress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentKnowledgeToolTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AgentProperties properties = new AgentProperties();
    private IAgentKnowledgeRetriever retriever;
    private ObjectProvider<IAgentKnowledgeRetriever> provider;
    private AgentKnowledgeTool tool;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        retriever = mock(IAgentKnowledgeRetriever.class);
        provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(retriever);
        tool = new AgentKnowledgeTool(provider, properties, objectMapper);
    }

    @Test
    void shouldFallbackToFocusAnchorWhenReferenceAndModelOmitsEntityArgs() throws Exception {
        AgentKnowledgeHit hit = hit("EQ-0001", "10.5 质保多久，哪些情况不保？", 0.91, "本商品质保期为 3 个月。");
        when(retriever.retrieve(anyString(), eq("product"), eq("1"), anyInt())).thenReturn(List.of(hit));

        List<AgentGraphProgress> events = new ArrayList<>();
        AdvisorTurn turn = turn(true, "product", "1", "YUDONG 轻羽 5U 新手羽毛球拍", events);
        ToolContext context = new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));

        String result = tool.retrieveKnowledge("这款装备质保多久？", null, null, context);

        verify(retriever).retrieve(eq("这款装备质保多久？ YUDONG 轻羽 5U 新手羽毛球拍"), eq("product"), eq("1"), anyInt());
        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("citations")).hasSize(1);
        assertThat(json.path("citations").get(0).path("refId").asText()).isEqualTo("ref-001");
        assertThat(turn.getCitations()).hasSize(1);
        assertThat(events).anyMatch(event -> "citations".equals(event.event()));
    }

    @Test
    void shouldRespectExplicitEntityArgsFromModel() throws Exception {
        when(retriever.retrieve(anyString(), eq("product"), eq("13"), anyInt())).thenReturn(List.of());
        AdvisorTurn turn = turn(true, "product", "1", "轻羽 5U", new ArrayList<>(), "这个球场几点关门");
        ToolContext context = new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));

        // 不是原话子串的模型改写会被忽略，实际沿用用户原话，避免改写改变召回排序。
        String result = tool.retrieveKnowledge("不相关的新手拍改写", "product", "13", context);

        verify(retriever).retrieve(eq("这个球场几点关门"), eq("product"), eq("13"), anyInt());
        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("citations")).isEmpty();
        assertThat(json.path("hint").asText()).contains("没有检索到");
    }

    @Test
    void shouldInferSameTurnCardWhenCompoundQuestionMissedEntityId() throws Exception {
        AgentKnowledgeHit hit = hit("EQ-0001", "10.5 质保多久，哪些情况不保？", 0.91, "本商品质保期为 3 个月。");
        when(retriever.retrieve(org.mockito.ArgumentMatchers.contains("轻羽 5U"), eq("product"), eq("1"), anyInt()))
                .thenReturn(List.of(hit));
        AdvisorTurn turn = turn(false, "", "", "", new ArrayList<>(), "羽毛球拍质保多久");
        com.hm.badminton.dto.agent.AgentCard card = new com.hm.badminton.dto.agent.AgentCard();
        card.setType("equipment");
        card.setTitle("轻羽 5U 新手羽毛球拍");
        card.setAction(com.hm.badminton.dto.agent.AgentAction.of("open_equipment", 1));
        turn.addCards(List.of(card));
        ToolContext context = new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));

        // 复合问句里模型只传了 entityType=product、没传 entityId；工具从本轮唯一商品卡片补回 id。
        String result = tool.retrieveKnowledge("羽毛球拍质保多久", "product", null, context);

        verify(retriever).retrieve(eq("羽毛球拍质保多久 轻羽 5U 新手羽毛球拍"), eq("product"), eq("1"), anyInt());
        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("citations")).hasSize(1);
        assertThat(turn.getCitations().getFirst().getEntityId()).isEqualTo("EQ-0001");
    }

    @Test
    void shouldReturnDegradedResultWhenRetrieverMissing() throws Exception {
        when(provider.getIfAvailable()).thenReturn(null);
        AgentKnowledgeTool disabled = new AgentKnowledgeTool(provider, properties, objectMapper);
        AdvisorTurn turn = turn(false, "", "", "", new ArrayList<>());
        ToolContext context = new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));

        String result = disabled.retrieveKnowledge("羽毛球拍质保多久", null, null, context);

        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("degraded").asBoolean()).isTrue();
        assertThat(json.path("citations")).isEmpty();
        assertThat(turn.getCitations()).isEmpty();
    }

    @Test
    void shouldDegradeWhenRetrieverThrows() throws Exception {
        when(retriever.retrieve(anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                anyInt())).thenThrow(new IllegalStateException("milvus down"));
        AdvisorTurn turn = turn(false, "", "", "", new ArrayList<>());
        ToolContext context = new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));

        String result = tool.retrieveKnowledge("羽毛球拍质保多久", null, null, context);

        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("degraded").asBoolean()).isTrue();
        assertThat(turn.getCitations()).isEmpty();
    }

    @Test
    void shouldReturnErrorWithoutAdvisorContext() throws Exception {
        String result = tool.retrieveKnowledge("羽毛球拍质保多久", null, null, null);
        assertThat(objectMapper.readTree(result).path("error").asText()).contains("缺少顾问上下文");
    }

    private AdvisorTurn turn(boolean focusReference, String focusType, String focusId, String focusLabel,
                             List<AgentGraphProgress> events) {
        return turn(focusReference, focusType, focusId, focusLabel, events, "这款装备质保多久？");
    }

    private AdvisorTurn turn(boolean focusReference, String focusType, String focusId, String focusLabel,
                             List<AgentGraphProgress> events, String message) {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage(message);
        return new AdvisorTurn("req-knowledge", request, new AgentRequirement(), null,
                "西安市", 108.9, 34.3, List.of("badminton"), focusReference, focusType, focusId, focusLabel,
                events::add);
    }

    private AgentKnowledgeHit hit(String entityId, String section, double score, String content) {
        AgentKnowledgeHit hit = new AgentKnowledgeHit();
        hit.setEntityType("product");
        hit.setEntityId(entityId);
        hit.setDocTitle("YUDONG 轻羽 5U 新手羽毛球拍");
        hit.setDocType("product");
        hit.setSectionPath(List.of("10 常见问题答复口径", section));
        hit.setContent(content);
        hit.setScore(score);
        return hit;
    }
}
