package com.hm.badminton;

import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentChatResponse;
import com.hm.badminton.service.agent.graph.AgentGraphNodeHandler;
import com.hm.badminton.service.agent.graph.AgentGraphRunContext;
import com.hm.badminton.service.agent.graph.AgentGraphState;
import com.hm.badminton.service.agent.graph.AgentGraphWorkflow;
import com.hm.badminton.service.agent.graph.AgentPlaceBranchResult;
import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGraphWorkflowTest {

    @Test
    void shouldRunPlaceAndEquipmentInParallelAndFanOutActivitiesAfterPlaces() {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            AgentGraphWorkflow workflow = new AgentGraphWorkflow(executor);
            // 场所与装备互不依赖，应当同时执行；约球依赖场所，因此不在这道闸门里。
            CountDownLatch parallelBranches = new CountDownLatch(2);
            RecordingHandler handler = new RecordingHandler(parallelBranches, AgentRouteIntent.RECOMMEND);
            AgentChatRequest request = new AgentChatRequest();
            request.setMessage("今晚附近打羽毛球");
            AgentGraphRunContext run = new AgentGraphRunContext(request, "127.0.0.1", "guest-test-id-1234567890", null, ignored -> {
            });

            AgentChatResponse response = workflow.execute(handler, run);

            assertThat(response.getConversationId()).isEqualTo(7L);
            assertThat(response.getCards()).extracting(AgentCard::getCardId)
                    .containsExactly("place:1", "venue:1", "activity:1", "equipment:1");
            assertThat(handler.mergedCount).isEqualTo(4);
            // 约球节点必须拿到上一节点产出的场所，否则「这个场地有没有约球」无法实现。
            assertThat(handler.activityPlaceIds).containsExactly("place:1");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldShortCircuitChitchatWithoutQueryingAnyBranch() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AgentGraphWorkflow workflow = new AgentGraphWorkflow(executor);
            RecordingHandler handler = new RecordingHandler(new CountDownLatch(0), AgentRouteIntent.CHITCHAT);
            AgentChatRequest request = new AgentChatRequest();
            request.setMessage("你好");
            AgentGraphRunContext run = new AgentGraphRunContext(request, "127.0.0.1", "guest-test-id-1234567890", null, ignored -> {
            });

            AgentChatResponse response = workflow.execute(handler, run);

            assertThat(response.getAnswer()).isEqualTo("你好呀，需要找场地还是找约球局？");
            assertThat(response.getCards()).isEmpty();
            assertThat(handler.queriedBranches).isFalse();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRouteAdvisorIntentToSubAgentThenPersist() {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            AgentGraphWorkflow workflow = new AgentGraphWorkflow(executor);
            RecordingHandler handler = new RecordingHandler(new CountDownLatch(0), AgentRouteIntent.ADVISOR);
            AgentChatRequest request = new AgentChatRequest();
            request.setMessage("推荐新手装备，顺便说下质保多久");
            AgentGraphRunContext run = new AgentGraphRunContext(request, "127.0.0.1", "guest-test-id-1234567890", null, ignored -> {
            });

            AgentChatResponse response = workflow.execute(handler, run);

            assertThat(handler.advisorInvoked).isTrue();
            assertThat(handler.mergedCount).isZero();
            assertThat(response.getAnswer()).isEqualTo("顾问回答");
            assertThat(response.getCards()).extracting(AgentCard::getCardId)
                    .containsExactly("place:1", "equipment:1");
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class RecordingHandler implements AgentGraphNodeHandler {

        private final CountDownLatch branches;
        private final AgentRouteIntent intent;
        private final List<String> activityPlaceIds = new ArrayList<>();
        private int mergedCount;
        private boolean queriedBranches;
        private boolean advisorInvoked;

        private RecordingHandler(CountDownLatch branches, AgentRouteIntent intent) {
            this.branches = branches;
            this.intent = intent;
        }

        @Override
        public void beginTurn(AgentGraphRunContext run) {
            run.put(AgentGraphState.CONVERSATION_ID, 7L);
        }

        @Override
        public void understandRequirement(AgentGraphRunContext run) {
        }

        @Override
        public AgentRouteIntent routeIntent(AgentGraphRunContext run) {
            run.put(AgentGraphState.INTENT, intent);
            return intent;
        }

        @Override
        public void answerChitchat(AgentGraphRunContext run) {
            run.put("decisionAnswer", "你好呀，需要找场地还是找约球局？");
        }

        @Override
        public void humanHandoff(AgentGraphRunContext run) {
            run.put("decisionAnswer", "已转人工");
        }

        @Override
        public void retrieveKnowledge(AgentGraphRunContext run) {
            queriedBranches = true;
            run.put(AgentGraphState.RAG_HIT_COUNT, 0);
        }

        @Override
        public void answerKnowledge(AgentGraphRunContext run) {
            run.put("decisionAnswer", "资料里没有写明");
        }

        @Override
        public void advisorAgent(AgentGraphRunContext run) {
            advisorInvoked = true;
            run.put("mergedCards", List.of(card("place:1"), card("equipment:1")));
            run.put("decisionAnswer", "顾问回答");
            run.put(AgentGraphState.SELECTED_COUNT, 2);
        }

        @Override
        public void dispatchTools(AgentGraphRunContext run) {
        }

        @Override
        public AgentPlaceBranchResult queryPlacesAndProducts(AgentGraphRunContext run) {
            queriedBranches = true;
            awaitOtherBranches();
            return new AgentPlaceBranchResult(List.of(card("place:1")), List.of(card("venue:1")));
        }

        @Override
        public List<AgentCard> queryActivities(AgentGraphRunContext run, List<AgentCard> places) {
            queriedBranches = true;
            // 串行约束：走到这里时场所分支必须已经产出结果。
            assertThat(places).isNotEmpty();
            activityPlaceIds.add(places.getFirst().getCardId());
            return List.of(card("activity:1"));
        }

        @Override
        public List<AgentCard> queryEquipment(AgentGraphRunContext run) {
            queriedBranches = true;
            awaitOtherBranches();
            return List.of(card("equipment:1"));
        }

        @Override
        public void mergeCandidates(AgentGraphRunContext run,
                                    List<AgentCard> places,
                                    List<AgentCard> venueProducts,
                                    List<AgentCard> activities,
                                    List<AgentCard> equipment) {
            List<AgentCard> cards = java.util.stream.Stream.of(places, venueProducts, activities, equipment)
                    .flatMap(List::stream)
                    .toList();
            mergedCount = cards.size();
            run.put("mergedCards", cards);
        }

        @Override
        public void enrichKnowledge(AgentGraphRunContext run) {
            run.put(AgentGraphState.RAG_EVIDENCE_COUNT, 0);
        }

        @Override
        public void scoreCandidates(AgentGraphRunContext run) {
            run.put(AgentGraphState.SCORED_COUNT, mergedCards(run).size());
        }

        @Override
        public void selectCandidates(AgentGraphRunContext run) {
            run.put(AgentGraphState.SELECTED_COUNT, mergedCards(run).size());
        }

        @Override
        public void persistAnswer(AgentGraphRunContext run) {
            Object answer = run.getAttributes().get("decisionAnswer");
            run.put(AgentGraphState.RESPONSE, new AgentChatResponse(
                    7L,
                    answer == null ? "ok" : String.valueOf(answer),
                    mergedCards(run),
                    List.of(),
                    false));
        }

        @SuppressWarnings("unchecked")
        private List<AgentCard> mergedCards(AgentGraphRunContext run) {
            Object value = run.getAttributes().get("mergedCards");
            return value instanceof List<?> list ? (List<AgentCard>) list : List.of();
        }

        private void awaitOtherBranches() {
            branches.countDown();
            try {
                if (!branches.await(2, TimeUnit.SECONDS)) {
                    throw new AssertionError("Graph tool nodes did not run in parallel");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
        }

        private AgentCard card(String cardId) {
            AgentCard card = new AgentCard();
            card.setCardId(cardId);
            return card;
        }
    }
}
