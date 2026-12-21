package com.hm.badminton;

import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.advisor.AdvisorTurn;
import com.hm.badminton.service.agent.graph.AgentGraphProgress;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AdvisorTurnTest {

    @Test
    void shouldGateCitationsDedupeAndNumberRefsAcrossToolCalls() {
        AdvisorTurn turn = turn(List.of());
        List<AgentKnowledgeHit> first = List.of(
                hit("EQ-0001", "10.5 质保多久", 0.91, "本商品质保期为 3 个月。"),
                hit("EQ-0003", "10.5 质保多久", 0.20, "低于门槛的命中不应成为证据。"));
        List<AgentKnowledgeCitation> addedFirst = turn.addCitations(first, 5, 0.35);
        assertThat(addedFirst).extracting(AgentKnowledgeCitation::getRefId).containsExactly("ref-001");
        assertThat(addedFirst.getFirst().getEntityId()).isEqualTo("EQ-0001");

        // 同一节再次命中不重复登记；新节继续接 ref-002，而不是从 ref-001 重新开始。
        List<AgentKnowledgeHit> second = List.of(
                hit("EQ-0001", "10.5 质保多久", 0.95, "本商品质保期为 3 个月。"),
                hit("EQ-0001", "5.1 质保范围与期限", 0.88, "自购买方签收之日起计算质保期。"));
        List<AgentKnowledgeCitation> addedSecond = turn.addCitations(second, 5, 0.35);
        assertThat(addedSecond).extracting(AgentKnowledgeCitation::getRefId).containsExactly("ref-002");
        assertThat(addedSecond.getFirst().getSectionPath()).containsExactly("测试章", "5.1 质保范围与期限");
        assertThat(turn.getCitations()).hasSize(2);
    }

    @Test
    void shouldTruncateExcerptWithEllipsis() {
        AdvisorTurn turn = turn(List.of());
        String longContent = "甲".repeat(200);
        List<AgentKnowledgeCitation> added = turn.addCitations(
                List.of(hit("EQ-0001", "10.5", 0.9, longContent)), 5, 0.35);
        assertThat(added.getFirst().getExcerpt()).hasSize(161).endsWith("…");
    }

    @Test
    void shouldAssignCardIdsAndDedupeByCardId() {
        AdvisorTurn turn = turn(List.of());
        AgentCard first = card("equipment", "1");
        AgentCard duplicate = card("equipment", "1");
        List<AgentCard> added = turn.addCards(List.of(first, duplicate));
        assertThat(added).hasSize(1);
        assertThat(added.getFirst().getCardId()).isEqualTo("equipment:1");
        assertThat(turn.getCards()).hasSize(1);

        List<AgentCard> second = turn.addCards(List.of(card("place", "B0FF001")));
        assertThat(second).hasSize(1);
        assertThat(turn.getCards()).extracting(AgentCard::getCardId).containsExactly("equipment:1", "place:B0FF001");
    }

    @Test
    void shouldAccumulateSearchExpansion() {
        AdvisorTurn turn = turn(List.of());
        turn.recordExpansion(8000, 15000, 1, 3);
        turn.recordExpansion(8000, 30000, 0, 2);
        assertThat(turn.getExpansion()).isNotNull();
        assertThat(turn.getExpansion().initialRadiusMeters()).isEqualTo(8000);
        assertThat(turn.getExpansion().finalRadiusMeters()).isEqualTo(30000);
        assertThat(turn.getExpansion().initialCount()).isEqualTo(1);
        assertThat(turn.getExpansion().finalCount()).isEqualTo(5);
    }

    @Test
    void shouldEmitProgressOnlyThroughAttachedConsumer() {
        List<AgentGraphProgress> events = new ArrayList<>();
        AdvisorTurn turn = turn(events);
        turn.stage("查阅资料", "正在核对资料");
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().event()).isEqualTo("stage");
    }

    private AdvisorTurn turn(List<AgentGraphProgress> events) {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage("推荐新手装备");
        AgentRequirement requirement = new AgentRequirement();
        return new AdvisorTurn("req-test", request, requirement, null, "西安市", 108.9, 34.3,
                List.of("badminton"), false, "", "", "", events::add);
    }

    private AgentKnowledgeHit hit(String entityId, String section, double score, String content) {
        AgentKnowledgeHit hit = new AgentKnowledgeHit();
        hit.setEntityType("product");
        hit.setEntityId(entityId);
        hit.setDocTitle("测试条款书");
        hit.setDocType("product");
        hit.setSectionPath(List.of("测试章", section));
        hit.setContent(content);
        hit.setScore(score);
        return hit;
    }

    private AgentCard card(String type, String actionId) {
        AgentCard card = new AgentCard();
        card.setType(type);
        card.setTitle("测试卡片 " + actionId);
        com.hm.badminton.dto.agent.AgentAction action = new com.hm.badminton.dto.agent.AgentAction();
        action.setId(actionId);
        card.setAction(action);
        return card;
    }
}
