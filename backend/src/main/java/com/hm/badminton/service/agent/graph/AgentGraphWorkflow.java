package com.hm.badminton.service.agent.graph;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.KeyStrategyFactoryBuilder;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.hm.badminton.common.BusinessException;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig.node_async;

/**
 * StateGraph definition for one assistant turn.
 *
 * <p>一轮对话先做四路分流（闲聊 / 知识问答 / 人工 / 推荐）：闲聊、人工、问答都是短链路，
 * 只有推荐路径继续走「场所 → 按场所扇出约球 → 装备 → 合并 → 打分 → 选择」。约球分支
 * 依赖场所结果，因此它与场所串行、与装备并行。四条路径最终都汇入 persistAnswer，
 * 保证「落库 + 响应」只有一处实现。</p>
 */
@Component
public class AgentGraphWorkflow {

    private static final String RUN_CONTEXT = "agentGraphRunContext";
    private static final String NODE_HANDLER = "agentGraphNodeHandler";

    private static final String BEGIN_TURN = "beginTurn";
    private static final String UNDERSTAND = "understandRequirement";
    private static final String ROUTE = "routeIntent";
    private static final String ADVISOR_AGENT = "advisorAgent";
    private static final String CHITCHAT = "chitchatAnswer";
    private static final String RAG_RETRIEVE = "retrieveKnowledge";
    private static final String RAG_ANSWER = "answerKnowledge";
    private static final String HUMAN = "humanHandoff";
    private static final String DISPATCH = "dispatchTools";
    private static final String QUERY_PLACE = "queryPlacesAndProducts";
    private static final String QUERY_ACTIVITY = "queryActivities";
    private static final String QUERY_EQUIPMENT = "queryEquipment";
    private static final String JOIN = "joinToolBranches";
    private static final String MERGE = "mergeCandidates";
    private static final String RAG = "enrichKnowledge";
    private static final String SCORE = "scoreCandidates";
    private static final String SELECT = "selectCandidates";
    private static final String PERSIST = "persistAnswer";

    private final Executor graphExecutor;
    private final CompiledGraph graph;

    public AgentGraphWorkflow(@Qualifier("agentToolExecutor") Executor graphExecutor) {
        this.graphExecutor = graphExecutor;
        this.graph = compileGraph();
    }

    public AgentChatResponse execute(AgentGraphNodeHandler handler, AgentGraphRunContext run) {
        RunnableConfig config = RunnableConfig.builder()
                .threadId(run.getRequestId())
                .defaultParallelExecutor(graphExecutor)
                .build();
        config.context().put(RUN_CONTEXT, run);
        config.context().put(NODE_HANDLER, handler);
        try {
            graph.invoke(Map.of(AgentGraphState.REQUEST_ID, run.getRequestId()), config)
                    .orElseThrow(() -> new IllegalStateException("Agent graph returned no state"));
            return run.response();
        } catch (RuntimeException ex) {
            BusinessException businessException = findCause(ex, BusinessException.class);
            if (businessException != null) {
                throw businessException;
            }
            throw ex;
        }
    }

    private CompiledGraph compileGraph() {
        try {
            // Graph 节点之间通过同名状态键传值；ReplaceStrategy 表示新值覆盖旧值。
            KeyStrategyFactory strategies = new KeyStrategyFactoryBuilder()
                    .defaultStrategy(new ReplaceStrategy())
                    .build();
            StateGraph stateGraph = new StateGraph("yueqiu-agent", strategies)
                    // 1. 创建/恢复会话，并先持久化用户本轮问题。
                    .addNode(BEGIN_TURN, node_async((state, config) -> {
                        handler(config).beginTurn(run(config));
                        return Map.of(AgentGraphState.CONVERSATION_ID,
                                run(config).getAttributes().get(AgentGraphState.CONVERSATION_ID));
                    }))
                    // 2. 快捷 Command 直接校验合并；自由文本走规则优先、模型按需补全，
                    // 两条入口最终都产出同一种可查询 AgentRequirement。
                    .addNode(UNDERSTAND, node_async((state, config) -> {
                        handler(config).understandRequirement(run(config));
                        return Map.of(AgentGraphState.REQUIREMENT_READY, true);
                    }))
                    // 3. 四路分流。路由结果是状态键，条件边只按它选目标，不再让模型决定链路。
                    .addNode(ROUTE, node_async((state, config) -> {
                        AgentRouteIntent intent = handler(config).routeIntent(run(config));
                        return Map.of(AgentGraphState.INTENT, intent.code());
                    }))
                    // 4a. 闲聊：固定话术，不查库、不调模型。
                    .addNode(CHITCHAT, node_async((state, config) -> {
                        handler(config).answerChitchat(run(config));
                        return Map.of();
                    }))
                    // 4a'. 顾问子 Agent：模型绑定业务工具与 RAG 工具，自行决定调用顺序并作答。
                    .addNode(ADVISOR_AGENT, node_async((state, config) -> {
                        handler(config).advisorAgent(run(config));
                        return Map.of(AgentGraphState.SELECTED_COUNT,
                                run(config).getAttributes().getOrDefault(AgentGraphState.SELECTED_COUNT, 0));
                    }))
                    // 4b. 知识问答：先检索证据，再由证据门禁决定能不能回答。
                    .addNode(RAG_RETRIEVE, node_async((state, config) -> {
                        handler(config).retrieveKnowledge(run(config));
                        return Map.of(AgentGraphState.RAG_HIT_COUNT,
                                run(config).getAttributes().getOrDefault(AgentGraphState.RAG_HIT_COUNT, 0));
                    }))
                    .addNode(RAG_ANSWER, node_async((state, config) -> {
                        handler(config).answerKnowledge(run(config));
                        return Map.of();
                    }))
                    // 4c. 人工：记录转人工请求后给出可达入口。
                    .addNode(HUMAN, node_async((state, config) -> {
                        handler(config).humanHandoff(run(config));
                        return Map.of();
                    }))
                    // 4d. 推荐：先通知前端要查哪些分支。
                    .addNode(DISPATCH, node_async((state, config) -> {
                        handler(config).dispatchTools(run(config));
                        return Map.of("toolsDispatched", true);
                    }))
                    // 5. 场所与装备互不依赖，并行执行；场所结果要参与后续团购绑定。
                    .addNode(QUERY_PLACE, node_async((state, config) -> {
                        AgentPlaceBranchResult result = handler(config).queryPlacesAndProducts(run(config));
                        return Map.of(
                                AgentGraphState.PLACE_CARDS, result.places(),
                                AgentGraphState.VENUE_PRODUCT_CARDS, result.venueProducts());
                    }))
                    .addNode(QUERY_EQUIPMENT, node_async((state, config) -> Map.of(
                            AgentGraphState.EQUIPMENT_CARDS, handler(config).queryEquipment(run(config)))))
                    // 6. 场所与装备并行完成后在此汇聚。约球必须拿到「这个场地」，
                    //    因此汇聚之后再串行扇出，而不是像以前那样和场所并行各查各的。
                    .addNode(JOIN, node_async((state, config) -> Map.of()))
                    // 7. 约球：按上游产出的场地逐个扇出，回答「这个场地有人发起约球吗」。
                    .addNode(QUERY_ACTIVITY, node_async((state, config) -> Map.of(
                            AgentGraphState.ACTIVITY_CARDS,
                            handler(config).queryActivities(run(config),
                                    cards(state, AgentGraphState.PLACE_CARDS)))))
                    // 8. 汇总四个分支产生的真实业务卡片，后面的模型只能从这些候选中选择。
                    .addNode(MERGE, node_async((state, config) -> {
                        List<AgentCard> places = cards(state, AgentGraphState.PLACE_CARDS);
                        List<AgentCard> products = cards(state, AgentGraphState.VENUE_PRODUCT_CARDS);
                        List<AgentCard> activities = cards(state, AgentGraphState.ACTIVITY_CARDS);
                        List<AgentCard> equipment = cards(state, AgentGraphState.EQUIPMENT_CARDS);
                        handler(config).mergeCandidates(run(config), places, products, activities, equipment);
                        return Map.of(AgentGraphState.CANDIDATE_COUNT,
                                places.size() + products.size() + activities.size() + equipment.size());
                    }))
                    // 8. RAG 只补充博客、评价、装备心得等软知识，不产生价格和库存。
                    .addNode(RAG, node_async((state, config) -> {
                        handler(config).enrichKnowledge(run(config));
                        return Map.of(AgentGraphState.RAG_EVIDENCE_COUNT,
                                run(config).getAttributes().getOrDefault(AgentGraphState.RAG_EVIDENCE_COUNT, 0));
                    }))
                    // 9. 后端评分、模型选择并生成解释，最后保存回答和结构化记忆。
                    .addNode(SCORE, node_async((state, config) -> {
                        handler(config).scoreCandidates(run(config));
                        return Map.of(AgentGraphState.SCORED_COUNT,
                                run(config).getAttributes().getOrDefault(AgentGraphState.SCORED_COUNT, 0));
                    }))
                    .addNode(SELECT, node_async((state, config) -> {
                        handler(config).selectCandidates(run(config));
                        return Map.of(AgentGraphState.SELECTED_COUNT,
                                run(config).getAttributes().getOrDefault(AgentGraphState.SELECTED_COUNT, 0));
                    }))
                    .addNode(PERSIST, node_async((state, config) -> {
                        handler(config).persistAnswer(run(config));
                        return Map.of("persisted", true);
                    }))
                    .addEdge(START, BEGIN_TURN)
                    .addEdge(BEGIN_TURN, UNDERSTAND)
                    .addEdge(UNDERSTAND, ROUTE)
                    .addConditionalEdges(ROUTE,
                            edge_async(state -> state.value(AgentGraphState.INTENT)
                                    .map(String::valueOf)
                                    .orElse(AgentRouteIntent.RECOMMEND.code())),
                            Map.of(
                                    AgentRouteIntent.CHITCHAT.code(), CHITCHAT,
                                    AgentRouteIntent.ADVISOR.code(), ADVISOR_AGENT,
                                    AgentRouteIntent.RAG_QA.code(), RAG_RETRIEVE,
                                    AgentRouteIntent.HUMAN.code(), HUMAN,
                                    AgentRouteIntent.RECOMMEND.code(), DISPATCH))
                    .addEdge(RAG_RETRIEVE, RAG_ANSWER)
                    .addEdge(DISPATCH, QUERY_PLACE)
                    .addEdge(DISPATCH, QUERY_EQUIPMENT)
                    .addEdge(QUERY_PLACE, JOIN)
                    .addEdge(QUERY_EQUIPMENT, JOIN)
                    .addEdge(JOIN, QUERY_ACTIVITY)
                    .addEdge(QUERY_ACTIVITY, MERGE)
                    .addEdge(MERGE, RAG)
                    .addEdge(RAG, SCORE)
                    .addEdge(SCORE, SELECT)
                    // 四条路径统一收口，落库与响应只有一处。
                    .addEdge(SELECT, PERSIST)
                    .addEdge(CHITCHAT, PERSIST)
                    .addEdge(ADVISOR_AGENT, PERSIST)
                    .addEdge(RAG_ANSWER, PERSIST)
                    .addEdge(HUMAN, PERSIST)
                    .addEdge(PERSIST, END);
            // 会话记忆保存在 MySQL/Redis，不注册 Graph 内存检查点，避免单例服务长期积累请求状态。
            return stateGraph.compile(CompileConfig.builder().releaseThread(true).build());
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Unable to compile AI assistant graph", ex);
        }
    }

    private AgentGraphRunContext run(RunnableConfig config) {
        return (AgentGraphRunContext) config.context().get(RUN_CONTEXT);
    }

    private AgentGraphNodeHandler handler(RunnableConfig config) {
        return (AgentGraphNodeHandler) config.context().get(NODE_HANDLER);
    }

    @SuppressWarnings("unchecked")
    private List<AgentCard> cards(OverAllState state, String key) {
        Object value = state.value(key).orElse(List.of());
        return value instanceof List<?> list ? (List<AgentCard>) list : List.of();
    }

    private <T extends Throwable> T findCause(Throwable throwable, Class<T> type) {
        Throwable current = throwable;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }
}
