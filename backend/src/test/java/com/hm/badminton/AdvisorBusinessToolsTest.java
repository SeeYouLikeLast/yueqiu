package com.hm.badminton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.dto.agent.AgentAction;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.advisor.AdvisorBusinessTools;
import com.hm.badminton.service.agent.advisor.AdvisorTurn;
import com.hm.badminton.service.agent.advisor.AgentKnowledgeTool;
import com.hm.badminton.service.agent.tools.ActivityAgentTool;
import com.hm.badminton.service.agent.tools.BookingRuleAgentTool;
import com.hm.badminton.service.agent.tools.EquipmentAgentTool;
import com.hm.badminton.service.agent.tools.PlaceAgentTool;
import com.hm.badminton.service.agent.tools.VenueProductAgentTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdvisorBusinessToolsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AgentProperties properties = new AgentProperties();
    private PlaceAgentTool placeTool;
    private VenueProductAgentTool venueProductTool;
    private ActivityAgentTool activityTool;
    private EquipmentAgentTool equipmentTool;
    private BookingRuleAgentTool bookingRuleTool;
    private AdvisorBusinessTools tools;

    @BeforeEach
    void setUp() {
        placeTool = mock(PlaceAgentTool.class);
        venueProductTool = mock(VenueProductAgentTool.class);
        activityTool = mock(ActivityAgentTool.class);
        equipmentTool = mock(EquipmentAgentTool.class);
        bookingRuleTool = mock(BookingRuleAgentTool.class);
        tools = new AdvisorBusinessTools(placeTool, venueProductTool, activityTool,
                equipmentTool, bookingRuleTool, objectMapper, properties);
    }

    @Test
    void nearbyPlacesShouldCollectPlacesAndBundledDealsWithPlaceContext() throws Exception {
        AgentCard place1 = placeCard("p1", "西安羽毛球通勤馆", 1);
        AgentCard place2 = placeCard("p2", "西安羽毛球训练中心", 2);
        when(placeTool.searchNearbyPlaces(eq("badminton"), eq("西安市"), eq(108.9), eq(34.3), eq(8000), isNull()))
                .thenReturn(List.of(place1, place2));
        when(venueProductTool.searchVenueProducts(eq("badminton"), eq(1), isNull(), any(AgentRequirement.class)))
                .thenReturn(List.of(dealCard("deal-1", 1)));
        when(venueProductTool.searchVenueProducts(eq("badminton"), eq(2), isNull(), any(AgentRequirement.class)))
                .thenReturn(List.of());

        AdvisorTurn turn = turn("今晚附近打羽毛球");
        String result = tools.searchNearbyPlaces(null, null, context(turn));

        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("cards")).hasSize(3);
        // 与旧链路合并顺序一致：场所在前、团购在后；已带 cardId 的卡片保持原值。
        assertThat(turn.getCards()).extracting(AgentCard::getCardId)
                .containsExactly("place:p1", "place:p2", "deal-1");
        AgentCard deal = turn.getCards().stream().filter(card -> "deal-1".equals(card.getCardId())).findFirst().orElseThrow();
        assertThat(deal.getMeta()).containsEntry("placeId", "p1").containsEntry("placeTitle", "西安羽毛球通勤馆");
        assertThat(json.path("cards").get(2).path("facts").path("placeRank").asInt()).isEqualTo(1);
    }

    @Test
    void equipmentShouldFallBackToClosestAboveBudgetAndKeepBudgetFacts() throws Exception {
        AgentRequirement requirement = new AgentRequirement();
        requirement.setSportCodes(List.of("badminton"));
        requirement.setMaxBudget(BigDecimal.valueOf(100));
        AdvisorTurn turn = turn("推荐100以内的球拍", requirement);

        when(equipmentTool.searchEquipment(eq("badminton"), eq("球拍"), eq(100))).thenReturn(List.of());
        AgentCard fallback = card("equipment", "球拍近预算款", "equipment", "8");
        fallback.setPrice("¥129.00");
        fallback.getMeta().put("budgetExpanded", true);
        fallback.getMeta().put("originalBudget", 100);
        fallback.getMeta().put("budgetIncrease", 29);
        when(equipmentTool.searchClosestAboveBudget("badminton", "球拍", 100)).thenReturn(List.of(fallback));

        String result = tools.searchEquipment(null, null, null, context(turn));

        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("cards")).hasSize(1);
        assertThat(json.path("cards").get(0).path("id").asText()).isEqualTo("8");
        assertThat(json.path("cards").get(0).path("facts").path("budgetExpanded").asBoolean()).isTrue();
        assertThat(turn.getCards()).extracting(AgentCard::getCardId).containsExactly("equipment:8");
    }

    @Test
    void activitiesShouldPreferExactPlaceThenFallBackToCityWithBindingTag() throws Exception {
        AdvisorTurn turn = turn("这个场地有约球局吗");
        AgentCard place = placeCard("p1", "西安羽毛球通勤馆", 1);
        turn.addCards(List.of(place));
        when(activityTool.searchJoinableActivitiesAtPlace(eq("badminton"), eq("西安市"), any(), any(), any(), any(), any(), eq("p1")))
                .thenReturn(List.of());
        AgentCard cityActivity = card("activity", "今晚新手局", "activity", "act-1");
        when(activityTool.searchJoinableActivities(eq("badminton"), eq("西安市"), any(), any(), any(), any(), any()))
                .thenReturn(List.of(cityActivity));

        String result = tools.searchJoinableActivities(null, "p1", context(turn));

        JsonNode json = objectMapper.readTree(result);
        assertThat(json.path("cards")).hasSize(1);
        assertThat(cityActivity.getMeta()).containsEntry("placeBinding", "city");
        assertThat(turn.getCards()).extracting(AgentCard::getCardId).contains("activity:act-1");
    }

    @Test
    void bookingRulesDelegateToExistingTool() {
        when(bookingRuleTool.queryPlatformBookingRules()).thenReturn("平台预约规则原文");
        assertThat(tools.queryPlatformBookingRules()).isEqualTo("平台预约规则原文");
    }

    @Test
    void shouldReturnErrorWithoutToolContext() throws Exception {
        String result = tools.searchNearbyPlaces(null, null, null);
        assertThat(objectMapper.readTree(result).path("error").asText()).contains("缺少顾问上下文");
    }

    private ToolContext context(AdvisorTurn turn) {
        return new ToolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn));
    }

    private AdvisorTurn turn(String message) {
        return turn(message, new AgentRequirement());
    }

    private AdvisorTurn turn(String message, AgentRequirement requirement) {
        if (requirement.getSportCodes() == null || requirement.getSportCodes().isEmpty()) {
            requirement.setSportCodes(List.of("badminton"));
        }
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage(message);
        return new AdvisorTurn("req-tools", request, requirement, null, "西安市", 108.9, 34.3,
                requirement.getSportCodes(), false, "", "", "", ignored -> {
        });
    }

    private AgentCard placeCard(String placeId, String title, int rank) {
        AgentCard card = card("place", title, "place", placeId);
        card.getMeta().put("sportCode", "badminton");
        card.getMeta().put("placeRank", rank);
        return card;
    }

    private AgentCard dealCard(String cardId, int rank) {
        AgentCard card = card("venue_product", "单人时段", "venue_product", "prod-" + rank);
        card.setCardId(cardId);
        card.getMeta().put("placeRank", rank);
        return card;
    }

    private AgentCard card(String type, String title, String actionType, String actionId) {
        AgentCard card = new AgentCard();
        card.setType(type);
        card.setTitle(title);
        card.setAction(AgentAction.of(actionType, actionId));
        return card;
    }
}
