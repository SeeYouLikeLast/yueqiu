package com.hm.badminton.service.agent.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.common.BusinessException;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.constants.AgentConstants;
import com.hm.badminton.constants.RedisConstants;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentChatResponse;
import com.hm.badminton.dto.agent.AgentConversationView;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.dto.agent.AgentMessageView;
import com.hm.badminton.dto.agent.AgentModelDecision;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.dto.agent.AgentTurnContext;
import com.hm.badminton.service.agent.IAgentKnowledgeRetriever;
import com.hm.badminton.service.agent.IAgentRagService;
import com.hm.badminton.service.agent.IAgentService;
import com.hm.badminton.service.agent.IAgentPersistenceService;
import com.hm.badminton.service.agent.IAgentRequirementService;
import com.hm.badminton.service.agent.advisor.AgentAdvisorService;
import com.hm.badminton.service.agent.advisor.AgentLlmIntentRouter;
import com.hm.badminton.service.agent.graph.AgentGraphNodeHandler;
import com.hm.badminton.service.agent.graph.AgentGraphProgress;
import com.hm.badminton.service.agent.graph.AgentGraphRunContext;
import com.hm.badminton.service.agent.graph.AgentGraphState;
import com.hm.badminton.service.agent.graph.AgentGraphWorkflow;
import com.hm.badminton.service.agent.graph.AgentPlaceBranchResult;
import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import com.hm.badminton.service.agent.tools.ActivityAgentTool;
import com.hm.badminton.service.agent.tools.BookingRuleAgentTool;
import com.hm.badminton.service.agent.tools.EquipmentAgentTool;
import com.hm.badminton.service.agent.tools.EquipmentQueryNormalizer;
import com.hm.badminton.service.agent.tools.PlaceAgentTool;
import com.hm.badminton.service.agent.tools.VenueProductAgentTool;
import com.hm.badminton.utils.UserContext;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Comparator;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * AI 助手编排服务。
 *
 * <p>大模型不直接访问数据库。本类先识别运动、位置、预算和时间意图，再调用场所、团购、活动、
 * 装备工具取得真实候选卡片，最后让 DashScope 仅基于候选数据生成解释；模型不可用时使用本地
 * 摘要降级。会话消息落 MySQL，短期偏好存 Redis，购买和加入活动仍需前端二次确认。</p>
 */
@Service
public class AgentServiceImpl implements IAgentService, AgentGraphNodeHandler {

    private static final Logger log = LoggerFactory.getLogger(AgentServiceImpl.class);
    private static final int MIN_PLACE_RECOMMENDATIONS = 2;
    /** 约球扇出的场地上限：场地卡片只展示 2 个，多留 1 个余量给搜索结果。 */
    private static final int MAX_ACTIVITY_PLACES = 3;
    /** 全轮约球卡片上限，避免按场地扇出后候选爆炸。 */
    private static final int MAX_ACTIVITY_CARDS = 3;
    private static final LocalTime DEMO_ACTIVITY_START_TIME = LocalTime.of(19, 0);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String RUN_TURN = "turn";
    private static final String RUN_REQUIREMENT = "requirement";
    private static final String RUN_CONTEXT = "recommendationContext";
    private static final String RUN_DECISION = "decision";
    private static final String RUN_MODEL_ENABLED = "modelEnabled";
    private static final String RUN_CLARIFICATION = "clarification";
    private static final String RUN_SEARCH_EXPANSION = "searchExpansion";
    private static final List<String> MODEL_META_KEYS = List.of(
            "distanceMeters",
            "rating",
            "reviewCount",
            "available",
            "venueName",
            "timePreference",
            "timeMatch",
            "serviceDate",
            "startTime",
            "endTime",
            "suitableLevel",
            "sceneTags",
            "pros",
            "cons",
            "recommendScore",
            "scoreBreakdown",
            "recommendReasons",
            "budgetExpanded",
            "originalBudget",
            "budgetIncrease",
            "ragEvidence",
            "knowledgeHighlights",
            "knowledgeSources",
            "knowledgeScore"
    );
    /** 知识问答的系统提示词：只用检索到的证据，逐句标引用编号。 */
    private static final String KNOWLEDGE_SYSTEM_PROMPT = """
            你是「约个球」的资料问答助手，只能依据 citations 里的证据作答。
            1. 每条结论后面必须标注来源编号，格式如 [ref-001]；编号只能来自 citations，禁止虚构。
            2. citations 里没有写的信息，直接说「资料里没有写明」，不要用常识补全。
            3. 价格、可售时段、剩余名额这类实时信息只提示用户查看卡片，不要给出具体数字。
            4. 用中文回答，分点简洁，不要输出 JSON 或 Markdown 代码块。
            """;

    private static final String SYSTEM_PROMPT = """
            你是“约个球”平台的候选选择器，不负责创造业务事实。
            你只能从 cards 中选择 1 到 4 个 cardId，禁止返回不存在的 cardId。
            场所类问题有多个候选时应选择 2 到 3 个，优先选择带有真实可售团购的场所。
            优先考虑用户的运动、日期、时段、预算、距离和水平要求。
            recommendationReasons 必须为每个 selectedCardId 分别生成一句有差异的推荐理由。
            每条理由至少引用一个该卡片独有的信息，例如场馆名、价格、距离或项目特点；禁止只复述所有卡片共有的规则。
            理由只能使用该卡片中已有的时间、价格、距离、水平、场景、优缺点等事实，不能补充未提供的信息。
            如果卡片 budgetExpanded=true，必须明确说明原预算、需要增加的金额和商品现价，不能声称商品符合原预算。
            ragEvidence 是博客、场馆评价或装备心得的可追溯软知识；可以引用其标题和摘录，但不能把主观体验写成库存、价格或可售时段事实。
            约球卡片的 placeBinding=exact 表示这场局就在对应场地，可以说明「这个场所有人发起约球，可以一起参加」；
            placeBinding=city 只表示同城还有约球局，禁止说成在同一场地。
            只返回一个 JSON 对象，不要使用 Markdown，不要输出 JSON 以外的内容：
            {"selectedCardIds":["cardId"],"recommendationReasons":{"cardId":"该卡片的具体推荐理由"},"explanation":"本次选择的总体依据"}
            explanation 只概括总体选择依据；页面上的逐项理由来自 recommendationReasons。
            """;

    private final AgentProperties agentProperties;
    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final PlaceAgentTool placeTool;
    private final VenueProductAgentTool venueProductTool;
    private final ActivityAgentTool activityTool;
    private final EquipmentAgentTool equipmentTool;
    private final BookingRuleAgentTool bookingRuleTool;
    private final UserContext userContext;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final IAgentPersistenceService persistenceService;
    private final IAgentRequirementService requirementService;
    private final IAgentRagService ragService;
    private final AgentRecommendationScorer recommendationScorer;
    private final AgentGraphWorkflow agentGraphWorkflow;
    private final AgentIntentRouter intentRouter;
    /** 顾问子 Agent：模型绑定业务工具与 RAG 工具（安心保范式）。 */
    private final AgentAdvisorService advisorService;
    /** 路由模型兜底：只处理规则没有业务信号、也非人工/寒暄的模糊消息。 */
    private final AgentLlmIntentRouter llmIntentRouter;
    /** 知识检索器是可替换接缝：Milvus/PG 侧实现就绪后自动生效，缺失时走降级。 */
    private final ObjectProvider<IAgentKnowledgeRetriever> knowledgeRetrieverProvider;

    public AgentServiceImpl(AgentProperties agentProperties,
                            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
                            PlaceAgentTool placeTool,
                            VenueProductAgentTool venueProductTool,
                            ActivityAgentTool activityTool,
                            EquipmentAgentTool equipmentTool,
                            BookingRuleAgentTool bookingRuleTool,
                            UserContext userContext,
                            ObjectMapper objectMapper,
                            StringRedisTemplate redisTemplate,
                            IAgentPersistenceService persistenceService,
                            IAgentRequirementService requirementService,
                            IAgentRagService ragService,
                            AgentRecommendationScorer recommendationScorer,
                            AgentGraphWorkflow agentGraphWorkflow,
                            AgentIntentRouter intentRouter,
                            AgentAdvisorService advisorService,
                            AgentLlmIntentRouter llmIntentRouter,
                            ObjectProvider<IAgentKnowledgeRetriever> knowledgeRetrieverProvider) {
        this.agentProperties = agentProperties;
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.placeTool = placeTool;
        this.venueProductTool = venueProductTool;
        this.activityTool = activityTool;
        this.equipmentTool = equipmentTool;
        this.bookingRuleTool = bookingRuleTool;
        this.userContext = userContext;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.persistenceService = persistenceService;
        this.requirementService = requirementService;
        this.ragService = ragService;
        this.recommendationScorer = recommendationScorer;
        this.agentGraphWorkflow = agentGraphWorkflow;
        this.intentRouter = intentRouter;
        this.advisorService = advisorService;
        this.llmIntentRouter = llmIntentRouter;
        this.knowledgeRetrieverProvider = knowledgeRetrieverProvider;
    }

    @Override
    public boolean aiEnabled() {
        return safeChatClientBuilder() != null;
    }

    @Override
    public AgentChatResponse chat(AgentChatRequest request, String clientIp, String anonymousId) {
        return executeChat(request, clientIp, anonymousId, userContext.current().orElse(null), progress -> {
        });
    }

    @Override
    public SseEmitter chatStream(AgentChatRequest request, String clientIp, String anonymousId) {
        // UserContext 基于当前 HTTP 线程保存登录信息，必须在切换到虚拟线程之前取出。
        // 后续 Graph 使用这个不可变 LoginUser，避免新线程拿不到 ThreadLocal。
        LoginUser loginUser = userContext.current().orElse(null);
        SseEmitter emitter = new SseEmitter(120_000L);

        // 模型和高德调用可能持续数秒。使用虚拟线程可以立即释放 Tomcat 请求线程，
        // 并通过 SseEmitter 持续向浏览器发送执行阶段，而不是让连接静默等待。
        Thread.startVirtualThread(() -> {
            try {
                AgentChatResponse response = executeChat(request, clientIp, anonymousId, loginUser,
                        progress -> sendEvent(emitter, progress.event(), progress.data()));
                sendEvent(emitter, "done", response);
                emitter.complete();
            } catch (BusinessException ex) {
                sendEvent(emitter, "error", Map.of("code", ex.code(), "message", ex.getMessage()));
                emitter.complete();
            } catch (Exception ex) {
                log.error("Agent SSE request failed", ex);
                sendEvent(emitter, "error", Map.of("code", 500, "message", "AI 助手请求失败，请稍后重试"));
                emitter.complete();
            }
        });
        return emitter;
    }

    private AgentChatResponse executeChat(AgentChatRequest request,
                                          String clientIp,
                                          String anonymousId,
                                          LoginUser loginUser,
                                          Consumer<AgentGraphProgress> progress) {
        // 同步接口和 SSE 接口共用同一条 Graph，避免两套业务流程产生不同结果。
        return agentGraphWorkflow.execute(this,
                new AgentGraphRunContext(request, clientIp, anonymousId, loginUser, progress));
    }

    /** First graph node: protect the endpoint and persist the user's question in a short transaction. */
    @Override
    public void beginTurn(AgentGraphRunContext run) {
        if (!agentProperties.isEnabled()) {
            throw new BusinessException(503, "AI 助手暂未开启");
        }
        Long userId = run.getLoginUser() == null ? null : run.getLoginUser().getId();
        checkRateLimit(userId, run.getClientIp());
        run.emit(AgentGraphProgress.stage("理解需求", "正在理解你的运动、时间和预算要求"));
        AgentTurnContext turn = timed(run.getRequestId(), "persist-question",
                () -> persistenceService.beginTurn(userId, run.getAnonymousId(), run.getRequest()));
        run.put(RUN_TURN, turn);
        run.put(AgentGraphState.CONVERSATION_ID, turn.conversationId());
        run.emit(new AgentGraphProgress("conversation", Map.of("conversationId", turn.conversationId())));
    }

    /**
     * Graph 的需求理解节点。
     *
     * <p>先从 Redis/MySQL 加载上一轮结构化需求，再把本轮问题合并进去。
     * 如果装备筛选缺少预算，则生成澄清问题并暂停后续业务查询。</p>
     */
    @Override
    public void understandRequirement(AgentGraphRunContext run) {
        AgentTurnContext turn = run.require(RUN_TURN, AgentTurnContext.class);
        AgentRequirement previous = timed(run.getRequestId(), "memory-load",
                () -> requirementService.load(turn));
        AgentRequirement requirement = timed(run.getRequestId(), "requirement-merge",
                () -> requirementService.merge(previous, run.getRequest(), run.getLoginUser()));
        run.put(RUN_REQUIREMENT, requirement);
        run.put(RUN_CONTEXT, baseContext(run.getRequest(), run.getLoginUser(), requirement));
        AgentClarificationResolver.Clarification clarification =
                AgentClarificationResolver.budget(run.getRequest().getMessage(), requirement);
        if (clarification != null) {
            run.put(RUN_CLARIFICATION, clarification);
        }
    }

    /**
     * 分流节点：人工 / 寒暄 / 顾问子 Agent（兼容旧四路）。
     *
     * <p>advisor-enabled=true 且模型可用时用「规则优先 + 模型兜底」：人工、寒暄仍由确定性
     * 规则判定；带业务信号的请求直接交给顾问子 Agent（模型自行选工具，含 RAG 工具）；只有
     * 规则没把握的模糊消息才由 {@link AgentLlmIntentRouter} 兜底判一次。关闭开关或模型不可用时
     * 回退旧四路确定性图（CHITCHAT / RAG_QA / HUMAN / RECOMMEND）。</p>
     */
    @Override
    public AgentRouteIntent routeIntent(AgentGraphRunContext run) {
        AgentRequirement requirement = run.require(RUN_REQUIREMENT, AgentRequirement.class);
        String message = run.getRequest().getMessage();
        boolean advisorAvailable = agentProperties.isAdvisorEnabled() && safeChatClientBuilder() != null;
        AgentRouteIntent intent;
        if (advisorAvailable) {
            intent = advisorRoute(message, requirement);
        } else {
            intent = intentRouter.route(message, requirement);
            // 一键回退：关掉 AI_KNOWLEDGE_RAG_ENABLED 时，资料型问题回到改造前的推荐链路，
            // 保证任何阶段出问题都能用一行配置退回旧行为。
            if (intent == AgentRouteIntent.RAG_QA && !agentProperties.isKnowledgeRagEnabled()) {
                intent = AgentRouteIntent.RECOMMEND;
            }
        }
        if (intentRouter.isFocusReference(message) && notBlank(requirement.getFocusEntityId())) {
            run.put(AgentGraphState.FOCUS_ENTITY_TYPE, requirement.getFocusEntityType());
            run.put(AgentGraphState.FOCUS_ENTITY_ID, requirement.getFocusEntityId());
            run.put(AgentGraphState.FOCUS_ENTITY_LABEL, requirement.getFocusEntityLabel());
        }
        run.put(AgentGraphState.INTENT, intent);
        log.info("agent.route requestId={} intent={} advisorAvailable={} focus={}:{}",
                run.getRequestId(), intent.code(), advisorAvailable,
                requirement.getFocusEntityType(), requirement.getFocusEntityId());
        return intent;
    }

    /** 顾问模式路由：人工/寒暄硬规则优先，带业务信号直接进子 Agent，模糊消息交模型兜底。 */
    private AgentRouteIntent advisorRoute(String message, AgentRequirement requirement) {
        if (AgentIntentRouter.isHumanRequest(message)) {
            return AgentRouteIntent.HUMAN;
        }
        if (AgentIntentRouter.isSmallTalk(message)) {
            return AgentRouteIntent.CHITCHAT;
        }
        if (intentRouter.hasBusinessSignal(message, requirement)) {
            return AgentRouteIntent.ADVISOR;
        }
        AgentRouteIntent guessed = llmIntentRouter.classify(message);
        return guessed == null ? AgentRouteIntent.ADVISOR : guessed;
    }

    /**
     * 顾问子 Agent 节点：模型绑定业务工具与 RAG 工具，自行决定调用顺序与参数。
     *
     * <p>工具产出的卡片、引用与进度通过 {@code AdvisorTurn} 回写到本轮；这里只把结果归一进
     * 图状态，随后仍走统一的 {@code persistAnswer} 落库、写锚点与生成快捷追问。</p>
     */
    @Override
    public void advisorAgent(AgentGraphRunContext run) {
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        AgentRequirement requirement = context.requirement();
        String message = run.getRequest().getMessage();
        AgentAdvisorService.AdvisorOutcome outcome = advisorService.advise(
                run, requirement, context.city(), context.lng(), context.lat(), context.sportCodes(),
                intentRouter.isFocusReference(message),
                stringAttribute(run, AgentGraphState.FOCUS_ENTITY_TYPE),
                stringAttribute(run, AgentGraphState.FOCUS_ENTITY_ID),
                stringAttribute(run, AgentGraphState.FOCUS_ENTITY_LABEL));
        List<AgentCard> cards = outcome.cards() == null ? List.of() : outcome.cards();
        List<AgentKnowledgeCitation> citations = outcome.citations() == null ? List.of() : outcome.citations();
        run.put(RUN_CONTEXT, context.withCards(cards));
        run.put(RUN_DECISION, new AgentDecisionResult(outcome.answer(), cards));
        run.put(RUN_MODEL_ENABLED, safeChatClientBuilder() != null);
        run.put(AgentGraphState.SELECTED_COUNT, cards.size());
        run.put(AgentGraphState.CITATIONS, citations);
        run.put(AgentGraphState.RAG_HIT_COUNT, citations.size());
        run.put(AgentGraphState.RAG_EVIDENCE_COUNT, 0);
    }

    /** 闲聊路径：固定话术，不查库、不调模型，避免闲聊触发一轮无意义的业务查询。 */
    @Override
    public void answerChitchat(AgentGraphRunContext run) {
        completeWithoutCards(run, intentRouter.chitchatReply(run.getRequest().getMessage()));
    }

    /**
     * 人工路径。
     *
     * <p>没有工单表之前不做假承诺：写一条可追踪的日志（请求号、会话、用户、原话），
     * 回答里只给真实可达的人工入口。</p>
     */
    @Override
    public void humanHandoff(AgentGraphRunContext run) {
        AgentTurnContext turn = run.require(RUN_TURN, AgentTurnContext.class);
        Long userId = run.getLoginUser() == null ? null : run.getLoginUser().getId();
        log.info("agent.handoff requestId={} conversationId={} userId={} message={}",
                run.getRequestId(), turn.conversationId(), userId, run.getRequest().getMessage());
        run.emit(AgentGraphProgress.stage("转人工", "正在为你转接人工客服"));
        completeWithoutCards(run, "我已记录你的问题并转交人工客服（服务时间 9:00-21:00），"
                + "也可以在「我的 - 联系客服」里继续跟进。");
    }

    /**
     * 知识问答的检索节点。
     *
     * <p>检索器缺失、被开关关闭、超时或抛异常时都只降级为「无证据」，
     * 让下游的证据门禁接管，绝不让整轮对话 500。</p>
     */
    @Override
    public void retrieveKnowledge(AgentGraphRunContext run) {
        AgentRequirement requirement = run.require(RUN_REQUIREMENT, AgentRequirement.class);
        // 只有用户明确指代（「这个场地」「那家店」）时才按实体过滤检索；
        // 否则跨实体检索，避免把上一轮场馆的锚点套到「球拍拉多少磅」这种新问题上。
        boolean focusReference = intentRouter.isFocusReference(run.getRequest().getMessage());
        String query = knowledgeQuery(run.getRequest().getMessage(), focusReference ? requirement : null);
        run.put(AgentGraphState.RAG_QUERY, query);
        run.emit(AgentGraphProgress.stage("查阅资料", "正在核对场馆、商品与预约规则资料"));

        IAgentKnowledgeRetriever retriever = knowledgeRetriever();
        if (!agentProperties.isKnowledgeRagEnabled() || retriever == null) {
            degradeKnowledge(run, retriever == null ? "retriever-missing" : "disabled");
            return;
        }
        String entityType = focusReference ? stringAttribute(run, AgentGraphState.FOCUS_ENTITY_TYPE) : "";
        String entityId = focusReference ? stringAttribute(run, AgentGraphState.FOCUS_ENTITY_ID) : "";
        try {
            List<AgentKnowledgeHit> hits = callWithTimeout(run.getRequestId(), "knowledge-retrieve",
                    () -> retriever.retrieve(query, entityType.isBlank() ? null : entityType,
                            entityId.isBlank() ? null : entityId, knowledgeTopK()));
            List<AgentKnowledgeCitation> citations = citations(hits);
            run.put(AgentGraphState.CITATIONS, citations);
            run.put(AgentGraphState.RAG_HIT_COUNT, citations.size());
            if (!citations.isEmpty()) {
                run.emit(new AgentGraphProgress("citations", citations));
            }
        } catch (RuntimeException ex) {
            degradeKnowledge(run, "retrieve-failed");
        }
    }

    /**
     * 知识问答的作答节点。
     *
     * <p>证据门禁：没有任何可追溯引用时不允许模型自由发挥。预约规则这类有确定性数据源
     * 的问题直接用平台规则原文回答，其余问题如实说明没查到并给出下一步。</p>
     */
    @Override
    public void answerKnowledge(AgentGraphRunContext run) {
        AgentRequirement requirement = run.require(RUN_REQUIREMENT, AgentRequirement.class);
        List<AgentKnowledgeCitation> citations = citationsOf(run);
        if (citations.isEmpty()) {
            String answer = hasIntent(requirement, "BOOKING_RULES")
                    ? bookingRuleTool.queryPlatformBookingRules()
                    : knowledgeMissAnswer(requirement,
                            intentRouter.isFocusReference(run.getRequest().getMessage()));
            completeWithoutCards(run, answer);
            return;
        }
        run.emit(AgentGraphProgress.stage("整理答案", "正在依据查到的资料整理回答"));
        ChatClient.Builder builder = safeChatClientBuilder();
        String answer = builder == null
                ? localKnowledgeAnswer(citations)
                : modelKnowledgeAnswer(run, builder, citations);
        run.put(RUN_DECISION, new AgentDecisionResult(answer, List.of()));
        run.put(RUN_MODEL_ENABLED, builder != null);
        run.put(AgentGraphState.SELECTED_COUNT, 0);
        run.put(AgentGraphState.CITATIONS, citations);
        run.put(AgentGraphState.RAG_EVIDENCE_COUNT, citations.size());
    }

    /** 工具分发提示节点。
     *
     * <p>这里不执行查询，只根据意图向 SSE 推送“正在查询场所/约球/装备”，
     * 让前端可以及时展示进度。</p>
     */
    @Override
    public void dispatchTools(AgentGraphRunContext run) {
        if (clarification(run) != null) {
            run.emit(AgentGraphProgress.stage("补充预算", "还需要你的预算上限才能继续筛选"));
            return;
        }
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        if (shouldQuery(context, "PLACE")) {
            run.emit(AgentGraphProgress.stage("查询场所", "正在查询附近场所和真实可售时段"));
        }
        if (shouldQuery(context, "ACTIVITY")) {
            run.emit(AgentGraphProgress.stage("查询约球", "正在查找可以加入的约球活动"));
        }
        if (shouldQuery(context, "EQUIPMENT")) {
            run.emit(AgentGraphProgress.stage("查询装备", "正在按运动、预算和水平筛选装备"));
        }
        if (hasIntent(context, "BOOKING_RULES")) {
            run.emit(AgentGraphProgress.stage("读取规则", "正在读取平台预约、核销和退款规则"));
        }
    }

    /**
     * 场所分支：先从高德获得真实场所，再按场所顺序绑定本平台可售团购。
     *
     * <p>场所商品依赖真实场所的 placeRank，因此这两个查询必须在同一分支内按顺序执行。</p>
     */
    @Override
    public AgentPlaceBranchResult queryPlacesAndProducts(AgentGraphRunContext run) {
        if (clarification(run) != null) {
            return AgentPlaceBranchResult.empty();
        }
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        if (!shouldQuery(context, "PLACE")) {
            return AgentPlaceBranchResult.empty();
        }
        List<AgentCard> places = new ArrayList<>();
        List<AgentCard> products = new ArrayList<>();
        for (String sportCode : querySports(context)) {
            // 1. 先查询真实高德场所；结果太少时由 searchPlacesWithExpansion 自动扩大半径。
            List<AgentCard> found = searchPlacesWithExpansion(run, context, sportCode);

            // 2. 控制传给模型和手机端的候选数量，避免一次回答产生过多卡片。
            List<AgentCard> visiblePlaces = found.stream().limit(2).toList();
            places.addAll(visiblePlaces);

            // 3. 本平台场馆商品按 placeRank 绑定真实场所，必须等场所确定后才能查询。
            products.addAll(safeTool(run.getRequestId(), "venue-products:" + sportCode,
                    () -> venueProducts(visiblePlaces, sportCode, context.requirement())));
        }
        return new AgentPlaceBranchResult(places, products);
    }

    /**
     * 约球分支：按「场地」逐个扇出，回答「这个场地有人发起约球吗」。
     *
     * <p>场所卡片用的是高德 POI id，活动创建时会把同一个 id 写进 place_id，
     * 因此按 placeId 精确匹配，而不是按场馆名做模糊匹配（同名场馆会错配）。
     * 场地级一条都没有时才退回同城同球类，保持原有能力，并用 placeBinding=city
     * 标注「不是这块场地」，避免答案把同城活动说成就在眼前这个馆。</p>
     */
    @Override
    public List<AgentCard> queryActivities(AgentGraphRunContext run, List<AgentCard> places) {
        if (clarification(run) != null) {
            return List.of();
        }
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        if (!shouldQuery(context, "ACTIVITY")) {
            return List.of();
        }
        Long userId = run.getLoginUser() == null ? null : run.getLoginUser().getId();
        List<AgentCard> result = new ArrayList<>();
        for (String sportCode : querySports(context)) {
            List<AgentCard> sportPlaces = places.stream()
                    .filter(place -> matchesSport(place, sportCode))
                    .limit(MAX_ACTIVITY_PLACES)
                    .toList();
            List<AgentCard> bound = new ArrayList<>();
            for (AgentCard place : sportPlaces) {
                String placeId = placeIdOf(place);
                if (placeId.isBlank()) {
                    continue;
                }
                List<AgentCard> cards = safeTool(run.getRequestId(),
                        "activities:" + sportCode + ":" + abbreviate(placeId),
                        () -> activityTool.searchJoinableActivitiesAtPlace(sportCode, context.city(),
                                context.requirement().getLevel(),
                                context.requirement().getTargetDate(),
                                context.requirement().getStartTime(),
                                context.requirement().getEndTime(),
                                userId, placeId).stream().limit(1).toList());
                cards.forEach(card -> card.getMeta().put("placeTitle", place.getTitle()));
                bound.addAll(cards);
            }
            if (!bound.isEmpty()) {
                run.emit(AgentGraphProgress.stage("场地约球", "正在核对这些场地正在招募的约球局"));
                result.addAll(bound.stream().limit(MAX_ACTIVITY_CARDS).toList());
                continue;
            }
            List<AgentCard> cityWide = safeTool(run.getRequestId(), "activities:" + sportCode,
                    () -> activityTool.searchJoinableActivities(sportCode, context.city(),
                            context.requirement().getLevel(),
                            context.requirement().getTargetDate(),
                            context.requirement().getStartTime(),
                            context.requirement().getEndTime(),
                            userId).stream().limit(2).toList());
            cityWide.forEach(card -> card.getMeta().put("placeBinding", "city"));
            result.addAll(cityWide);
        }
        return distinctActivities(result).stream().limit(MAX_ACTIVITY_CARDS).toList();
    }

    /**
     * 装备分支：按球类、归一化类别和预算查询普通装备。
     * 只有用户明确提到“秒杀/特价/抢购”时，才额外查询秒杀装备。
     */
    @Override
    public List<AgentCard> queryEquipment(AgentGraphRunContext run) {
        if (clarification(run) != null) {
            return List.of();
        }
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        if (!shouldQuery(context, "EQUIPMENT")) {
            return List.of();
        }
        String message = run.getRequest().getMessage();

        // 快捷按钮的结构化 Command 已经完成品类、预算的校验与记忆合并，
        // 此处不能再解析展示文案，否则“不限预算”会被误当成商品搜索词。
        // 自由文本仍允许识别“鞋子/球拍”等新关键词；仅有预算的追问则复用上一轮品类。
        String keyword = EquipmentQueryNormalizer.resolveQueryKeyword(
                message,
                context.requirement().getEquipmentKeyword(),
                run.getRequest().getCommand() != null);
        List<AgentCard> result = new ArrayList<>();
        List<AgentCard> budgetFallbacks = new ArrayList<>();
        for (String sportCode : querySports(context)) {
            // 普通装备始终查真实商品表，并在工具层应用球类、品类和预算条件。
            List<AgentCard> exactMatches = safeTool(run.getRequestId(), "equipment:" + sportCode,
                    () -> equipmentTool.searchEquipment(sportCode, keyword, context.budget())
                            .stream().limit(2).toList());
            result.addAll(exactMatches);

            // 严格预算无结果时保持球类和品类不变，自动查找价格最接近的真实可购买商品。
            // 回答层会直接说明需要增加多少预算，避免用户再点一次更高预算。
            if (exactMatches.isEmpty() && context.budget() != null) {
                run.emit(AgentGraphProgress.stage("调整预算",
                        context.budget() + "元内暂无匹配，正在查找最接近预算的可买装备"));
                budgetFallbacks.addAll(safeTool(run.getRequestId(), "equipment-budget-fallback:" + sportCode,
                        () -> equipmentTool.searchClosestAboveBudget(sportCode, keyword, context.budget())));
            }

            // 秒杀是独立库存链路，只有用户明确表达优惠诉求时才查询，避免普通推荐
            // 被秒杀商品占满，也避免无意义的额外数据库/Redis 请求。
            if (containsAny(message, "秒杀", "特价", "抢购", "便宜")) {
                result.addAll(safeTool(run.getRequestId(), "seckill-equipment:" + sportCode,
                        () -> equipmentTool.searchSeckillEquipment(sportCode).stream().limit(2).toList()));
            }
        }
        if (result.isEmpty() && !budgetFallbacks.isEmpty()) {
            budgetFallbacks.stream()
                    .min(Comparator.comparing(
                            card -> decimalMeta(card, "budgetIncrease"),
                            Comparator.nullsLast(BigDecimal::compareTo)))
                    .ifPresent(result::add);
        }
        return result;
    }

    /** Merge node: normalize all parallel outputs into the single candidate set sent to the model. */
    @Override
    public void mergeCandidates(AgentGraphRunContext run,
                                List<AgentCard> places,
                                List<AgentCard> venueProducts,
                                List<AgentCard> activities,
                                List<AgentCard> equipment) {
        AgentContext base = run.require(RUN_CONTEXT, AgentContext.class);
        List<AgentCard> cards = new ArrayList<>();
        cards.addAll(places);
        cards.addAll(venueProducts);
        cards.addAll(activities);
        cards.addAll(equipment);
        assignCardIds(cards);
        AgentContext context = base.withSearchExpansion(searchExpansion(run))
                .withCards(cards.stream().limit(24).toList());
        run.put(RUN_CONTEXT, context);
        run.emit(new AgentGraphProgress("cards", context.cards()));
    }

    /**
     * 推荐路径的可选补充节点。
     *
     * <p>RAG 在这里只做「给候选卡片附证据」，不产出答案。开关关闭、超时或异常都视为本轮
     * 没有软知识：卡片和打分链路照常走，绝不因为检索失败中断推荐。</p>
     */
    @Override
    public void enrichKnowledge(AgentGraphRunContext run) {
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        if (routeIntentOf(run) != AgentRouteIntent.RECOMMEND
                || context.cards().isEmpty()
                || clarification(run) != null
                || !agentProperties.isRagEnabled()) {
            run.put(AgentGraphState.RAG_EVIDENCE_COUNT, 0);
            return;
        }
        run.emit(AgentGraphProgress.stage("检索体验", "正在核对相关评价、博客和装备心得"));
        try {
            List<AgentCard> enriched = callWithTimeout(run.getRequestId(), "rag",
                    () -> ragService.enrich(run.getRequest().getMessage(), context.city(),
                            context.requirement(), context.cards()));
            int evidenceCount = enriched.stream()
                    .mapToInt(card -> card.getMeta() != null && card.getMeta().get("ragEvidence") instanceof List<?> list
                            ? list.size() : 0)
                    .sum();
            run.put(RUN_CONTEXT, context.withCards(enriched));
            run.put(AgentGraphState.RAG_EVIDENCE_COUNT, evidenceCount);
        } catch (RuntimeException ex) {
            // 软知识是可选项：失败只留痕，不改变候选、不打分、不影响答案生成。
            log.warn("agent.rag degraded requestId={} reason={} message={}",
                    run.getRequestId(), ex.getClass().getSimpleName(), ex.getMessage());
            run.put(AgentGraphState.RAG_DEGRADED, true);
            run.put(AgentGraphState.RAG_EVIDENCE_COUNT, 0);
        }
    }

    /** Applies one explainable scoring policy after all hard facts and soft evidence are available. */
    @Override
    public void scoreCandidates(AgentGraphRunContext run) {
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);

        // 先由后端按距离、预算、时段、评分等硬指标排序。模型只能在这批真实、
        // 已排序候选中选择和解释，不能凭空创建商品或篡改价格库存。
        List<AgentCard> scored = recommendationScorer
                .scoreAndSort(context.cards(), context.requirement())
                .stream().limit(18).toList();
        run.put(RUN_CONTEXT, context.withCards(scored));
        run.put(AgentGraphState.SCORED_COUNT, scored.size());
    }

    /** Model node: choose existing card ids and attach validated, card-specific AI reasons. */
    @Override
    public void selectCandidates(AgentGraphRunContext run) {
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        AgentClarificationResolver.Clarification clarification = clarification(run);
        if (clarification != null) {
            AgentDecisionResult decision = new AgentDecisionResult(clarification.answer(), List.of());
            run.put(RUN_DECISION, decision);
            run.put(RUN_MODEL_ENABLED, safeChatClientBuilder() != null);
            run.put(AgentGraphState.SELECTED_COUNT, 0);
            return;
        }
        ChatClient.Builder chatClientBuilder = safeChatClientBuilder();
        run.emit(AgentGraphProgress.stage("生成建议", "正在核对候选并整理推荐依据"));

        // 模型应返回 selectedCardIds + explanation；callModelOrFallback 会校验 ID，
        // 无效 ID 被丢弃，模型不可用时则使用本地可解释摘要降级。
        AgentDecisionResult decision = timed(run.getRequestId(), "model",
                () -> callModelOrFallback(run.getRequest(), context, chatClientBuilder, run.getLoginUser()));
        run.put(RUN_DECISION, decision);
        run.put(RUN_MODEL_ENABLED, chatClientBuilder != null);
        run.put(AgentGraphState.SELECTED_COUNT, decision.cards().size());
    }

    /** Final graph node: persist the answer in a second short transaction and build the API response. */
    @Override
    public void persistAnswer(AgentGraphRunContext run) {
        AgentTurnContext turn = run.require(RUN_TURN, AgentTurnContext.class);
        AgentRequirement requirement = run.require(RUN_REQUIREMENT, AgentRequirement.class);
        AgentContext context = run.require(RUN_CONTEXT, AgentContext.class);
        AgentDecisionResult decision = run.require(RUN_DECISION, AgentDecisionResult.class);
        AgentRouteIntent intent = routeIntentOf(run);
        List<AgentKnowledgeCitation> citations = citationsOf(run);

        // 四条路径共用这一处：选中集合、跨轮锚点、结构化记忆保持一致。
        requirement.setLastSelectedCardIds(decision.cards().stream()
                .map(AgentCard::getCardId)
                .filter(cardId -> cardId != null && !cardId.isBlank())
                .toList());
        updateFocusEntity(requirement, decision.cards(), citations);

        // 外部模型和业务工具已经全部执行完毕，这里只开启一个短事务保存最终回答。
        // 避免在等待高德/大模型期间长期占用数据库连接和事务锁。
        timed(run.getRequestId(), "persist-answer", () -> {
            persistenceService.completeTurn(turn, decision.answer(), decision.cards(), requirement);
            return null;
        });

        // Redis 保存结构化短期记忆，用于下一轮“换成更近的”等追问快速继承条件；
        // MySQL 中的会话消息则负责历史记录和 Redis 失效后的恢复。
        requirementService.cache(turn, requirement);
        AgentContext selectedContext = context.withCards(decision.cards());
        AgentClarificationResolver.Clarification clarification = clarification(run);
        List<String> replies = clarification == null
                ? quickReplies(selectedContext, intent)
                : clarification.quickReplies();
        AgentChatResponse response = new AgentChatResponse(
                turn.conversationId(),
                decision.answer(),
                decision.cards(),
                replies,
                Boolean.TRUE.equals(run.getAttributes().get(RUN_MODEL_ENABLED)),
                citations);
        run.put(AgentGraphState.RESPONSE, response);
        log.info("agent.total requestId={} conversationId={} intent={} elapsedMs={} cards={} citations={}",
                run.getRequestId(), turn.conversationId(), intent.code(),
                elapsedMillis(run.getStartedNanos()), decision.cards().size(), citations.size());
    }

    @Override
    public List<AgentConversationView> conversations(Long userId, String anonymousId) {
        return persistenceService.conversations(userId, anonymousId);
    }

    @Override
    public List<AgentMessageView> messages(Long userId, String anonymousId, Long conversationId) {
        return persistenceService.messages(userId, anonymousId, conversationId);
    }

    @Override
    public void deleteConversation(Long userId, String anonymousId, Long conversationId) {
        persistenceService.deleteConversation(userId, anonymousId, conversationId);
        requirementService.evict(conversationId);
    }

    /** Builds immutable query parameters once; graph branches only add their own card outputs. */
    private AgentContext baseContext(AgentChatRequest request,
                                     LoginUser loginUser,
                                     AgentRequirement requirement) {
        List<String> sportCodes = requirement.getSportCodes() == null ? List.of() : requirement.getSportCodes();
        String city = firstNotBlank(requirement.getCity(), request.getCity(),
                loginUser == null ? null : loginUser.getCity(), "西安市");
        Double lng = request.getLng() != null ? request.getLng() : loginUser == null ? null : loginUser.getLongitude();
        Double lat = request.getLat() != null ? request.getLat() : loginUser == null ? null : loginUser.getLatitude();
        Integer budget = requirement.getMaxBudget() == null ? null : requirement.getMaxBudget().intValue();
        return new AgentContext(requirement, sportCodes, city, lng, lat, budget,
                timePreference(requirement), List.of(), null);
    }

    /** A missing intent means broad discovery; otherwise only the matching graph branch does work. */
    private boolean shouldQuery(AgentContext context, String intent) {
        AgentRequirement requirement = context.requirement();
        Set<String> intents = new HashSet<>(requirement.getIntents() == null ? List.of() : requirement.getIntents());
        boolean broad = intents.isEmpty();
        return broad || intents.contains(intent);
    }

    private List<String> querySports(AgentContext context) {
        return context.sportCodes().isEmpty() ? List.of("") : context.sportCodes();
    }

    private List<AgentCard> venueProducts(List<AgentCard> places,
                                          String requestedSport,
                                          AgentRequirement requirement) {
        List<AgentCard> result = new ArrayList<>();
        for (AgentCard place : places.stream().limit(2).toList()) {
            Integer placeRank = placeRankOf(place);
            String sportCode = firstNotBlank(stringMeta(place, "sportCode"), requestedSport);
            if (placeRank == null || sportCode.isBlank()) {
                continue;
            }
            List<AgentCard> products = venueProductTool
                    .searchVenueProducts(sportCode, placeRank, null, requirement)
                    .stream()
                    .limit(1)
                    .toList();
            products.forEach(product -> attachPlaceContext(product, place));
            result.addAll(products);
        }
        return result;
    }

    /**
     * Searches the requested radius first, then widens only when fewer than two real
     * places are available. Expansion stays inside 50 km and is recorded for the answer.
     */
    private List<AgentCard> searchPlacesWithExpansion(AgentGraphRunContext run,
                                                       AgentContext context,
                                                       String sportCode) {
        List<Integer> radii = AgentSearchRadiusPolicy.candidates(
                context.requirement().getMaxDistanceMeters());
        LinkedHashMap<String, AgentCard> merged = new LinkedHashMap<>();
        int initialCount = 0;
        int usedRadius = radii.getFirst();
        for (int index = 0; index < radii.size(); index++) {
            int radius = radii.get(index);
            if (index > 0) {
                run.emit(AgentGraphProgress.stage("扩大范围",
                        formatRadius(usedRadius) + "内结果较少，正在扩大到" + formatRadius(radius)));
            }
            List<AgentCard> found = safeTool(run.getRequestId(),
                    "places:" + sportCode + ":" + radius,
                    () -> placeTool.searchNearbyPlaces(sportCode, context.city(), context.lng(),
                            context.lat(), radius, null));
            if (index == 0) {
                initialCount = found.size();
            }
            for (AgentCard card : found) {
                merged.putIfAbsent(placeCandidateKey(card), card);
            }
            usedRadius = radius;
            if (merged.size() >= MIN_PLACE_RECOMMENDATIONS) {
                break;
            }
        }
        if (usedRadius > radii.getFirst()) {
            recordSearchExpansion(run, new SearchExpansion(
                    radii.getFirst(), usedRadius, initialCount, merged.size()));
        }
        return new ArrayList<>(merged.values());
    }

    private String placeCandidateKey(AgentCard card) {
        if (card.getAction() != null && card.getAction().getId() != null
                && !card.getAction().getId().isBlank()) {
            return card.getAction().getId();
        }
        return firstNotBlank(card.getTitle(), "unknown") + "|" + firstNotBlank(card.getSubtitle(), "");
    }

    private void recordSearchExpansion(AgentGraphRunContext run, SearchExpansion update) {
        run.getAttributes().compute(RUN_SEARCH_EXPANSION, (key, current) -> {
            if (!(current instanceof SearchExpansion previous)) {
                return update;
            }
            return new SearchExpansion(
                    Math.min(previous.initialRadiusMeters(), update.initialRadiusMeters()),
                    Math.max(previous.finalRadiusMeters(), update.finalRadiusMeters()),
                    previous.initialCount() + update.initialCount(),
                    previous.finalCount() + update.finalCount());
        });
    }

    private SearchExpansion searchExpansion(AgentGraphRunContext run) {
        Object value = run.getAttributes().get(RUN_SEARCH_EXPANSION);
        return value instanceof SearchExpansion expansion ? expansion : null;
    }

    private String formatRadius(int meters) {
        return meters % 1000 == 0 ? (meters / 1000) + "km" : meters + "m";
    }

    private List<AgentCard> safeTool(String requestId,
                                     String step,
                                     Supplier<List<AgentCard>> supplier) {
        try {
            return callWithTimeout(requestId, step, supplier);
        } catch (RuntimeException ex) {
            // 单个工具失败/超时只影响它自己的分支，不能把整轮推荐拖垮。
            log.warn("agent.step requestId={} step={} fallback=empty message={}",
                    requestId, step, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 在虚拟线程上执行一次外部调用，并把等待时间限制在 tool-timeout-seconds。
     * 与 {@link #safeTool} 的区别是：失败会抛出，由调用方决定是「空结果」还是「降级」。
     */
    private <T> T callWithTimeout(String requestId, String step, Supplier<T> supplier) {
        FutureTask<T> task = new FutureTask<>(() -> timed(requestId, step, supplier));
        Thread worker = Thread.ofVirtual().name("agent-" + step).start(task);
        try {
            return task.get(Math.max(1, agentProperties.getToolTimeoutSeconds()), TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            worker.interrupt();
            throw new IllegalStateException("step timeout after "
                    + agentProperties.getToolTimeoutSeconds() + "s: " + step, ex);
        } catch (InterruptedException ex) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("step interrupted: " + step, ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            throw new IllegalStateException("step failed: " + step + " (" + cause.getMessage() + ")", cause);
        }
    }

    private <T> T timed(String requestId, String step, Supplier<T> supplier) {
        long started = System.nanoTime();
        try {
            T value = supplier.get();
            int count = value instanceof List<?> list ? list.size() : -1;
            log.info("agent.step requestId={} step={} elapsedMs={} count={}",
                    requestId, step, elapsedMillis(started), count);
            return value;
        } catch (RuntimeException ex) {
            log.warn("agent.step requestId={} step={} elapsedMs={} status=failed message={}",
                    requestId, step, elapsedMillis(started), ex.getMessage());
            throw ex;
        }
    }

    private long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    // ---------------------------------------------------------------------
    // 分流、知识问答与跨轮锚点
    // ---------------------------------------------------------------------

    private AgentRouteIntent routeIntentOf(AgentGraphRunContext run) {
        Object value = run.getAttributes().get(AgentGraphState.INTENT);
        if (value instanceof AgentRouteIntent intent) {
            return intent;
        }
        return AgentRouteIntent.fromCode(value == null ? null : value.toString());
    }

    /** 无卡片路径（闲聊 / 人工 / 无证据问答）统一的收口。 */
    private void completeWithoutCards(AgentGraphRunContext run, String answer) {
        run.put(RUN_DECISION, new AgentDecisionResult(answer, List.of()));
        // aiEnabled 表示「模型是否可用」，不是「本轮是否用了模型」，否则前端徽标会误判。
        run.put(RUN_MODEL_ENABLED, safeChatClientBuilder() != null);
        run.put(AgentGraphState.SELECTED_COUNT, 0);
        run.put(AgentGraphState.CITATIONS, List.of());
        run.put(AgentGraphState.RAG_EVIDENCE_COUNT, 0);
    }

    private IAgentKnowledgeRetriever knowledgeRetriever() {
        if (knowledgeRetrieverProvider == null) {
            return null;
        }
        try {
            return knowledgeRetrieverProvider.getIfAvailable();
        } catch (BeansException ex) {
            return null;
        }
    }

    private int knowledgeTopK() {
        return Math.max(1, Math.min(agentProperties.getKnowledgeTopK(), 10));
    }

    /** 检索降级：记录原因、清空引用，由作答节点走证据门禁。 */
    private void degradeKnowledge(AgentGraphRunContext run, String reason) {
        log.info("agent.rag.retrieve degraded requestId={} reason={}", run.getRequestId(), reason);
        run.put(AgentGraphState.CITATIONS, List.of());
        run.put(AgentGraphState.RAG_HIT_COUNT, 0);
        run.put(AgentGraphState.RAG_DEGRADED, true);
    }

    /** 子块命中 → 引用条目：按分数过滤后重新编号，ref-001 一定是最高分那条。 */
    private List<AgentKnowledgeCitation> citations(List<AgentKnowledgeHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        double minScore = Math.max(0D, Math.min(1D, agentProperties.getKnowledgeMinScore()));
        int limit = knowledgeTopK();
        List<AgentKnowledgeCitation> result = new ArrayList<>();
        for (AgentKnowledgeHit hit : hits) {
            if (hit == null || hit.getScore() < minScore) {
                continue;
            }
            String refId = "ref-" + String.format("%03d", result.size() + 1);
            result.add(new AgentKnowledgeCitation(
                    refId,
                    hit.getEntityType(),
                    hit.getEntityId(),
                    hit.getDocTitle(),
                    hit.getDocType(),
                    hit.getSectionPath() == null ? List.of() : hit.getSectionPath(),
                    excerpt(hit.getContent(), 160),
                    Math.round(hit.getScore() * 1000D) / 1000D,
                    hit.getSourceFile(),
                    hit.getPageNo()));
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<AgentKnowledgeCitation> citationsOf(AgentGraphRunContext run) {
        Object value = run.getAttributes().get(AgentGraphState.CITATIONS);
        return value instanceof List<?> list ? (List<AgentKnowledgeCitation>) list : List.of();
    }

    /** 检索语句 = 用户原话 + 聚焦实体名，让「这个场地」也能召回实体绑定文档。 */
    private String knowledgeQuery(String message, AgentRequirement requirement) {
        String query = message == null ? "" : message.trim();
        String label = requirement == null ? null : requirement.getFocusEntityLabel();
        if (notBlank(label) && !query.contains(label)) {
            query = (query + " " + label).trim();
        }
        return query;
    }

    private String knowledgeMissAnswer(AgentRequirement requirement, boolean focusReference) {
        String label = focusReference ? requirement.getFocusEntityLabel() : null;
        if (notBlank(label)) {
            return "我暂时没有查到「" + label + "」相关的资料，不想凭空给你一个可能错的答案。"
                    + "可以补充具体项目或规则名称再问一次，也可以让我直接帮你找附近可订的场地。";
        }
        return "我暂时没有查到与这个问题直接相关的资料，不想凭空给你一个可能错的答案。"
                + "可以补充场馆名或商品名再问一次，也可以让我直接帮你找附近可订的场地。";
    }

    /** 模型不可用时的本地回答：只罗列证据原文，不做推断。 */
    private String localKnowledgeAnswer(List<AgentKnowledgeCitation> citations) {
        StringBuilder answer = new StringBuilder("我查到的资料如下：\n\n");
        for (AgentKnowledgeCitation citation : citations) {
            answer.append(citation.getRefId()).append(" 《")
                    .append(firstNotBlank(citation.getDocTitle(), "平台资料")).append("》");
            if (citation.getSectionPath() != null && !citation.getSectionPath().isEmpty()) {
                answer.append(" · ").append(String.join(" / ", citation.getSectionPath()));
            }
            answer.append("：").append(citation.getExcerpt()).append("\n\n");
        }
        return answer.append("以上内容来自平台文档，具体价格与可售时段请以场馆、商品卡片上的实时数据为准。")
                .toString();
    }

    private String modelKnowledgeAnswer(AgentGraphRunContext run,
                                        ChatClient.Builder builder,
                                        List<AgentKnowledgeCitation> citations) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userMessage", run.getRequest().getMessage());
        payload.put("citations", citations.stream().map(this::citationForModel).toList());
        try {
            String content = builder.build()
                    .prompt()
                    .system(KNOWLEDGE_SYSTEM_PROMPT)
                    .user(writeJson(payload))
                    .call()
                    .content();
            if (content != null && !content.isBlank()) {
                return content.trim();
            }
            log.warn("agent.rag.answer empty content requestId={}", run.getRequestId());
        } catch (RuntimeException ex) {
            log.warn("agent.rag.answer model failed requestId={} message={}",
                    run.getRequestId(), ex.getMessage());
        }
        return localKnowledgeAnswer(citations);
    }

    private Map<String, Object> citationForModel(AgentKnowledgeCitation citation) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("refId", citation.getRefId());
        data.put("docTitle", citation.getDocTitle());
        data.put("sectionPath", citation.getSectionPath());
        data.put("entityType", citation.getEntityType());
        data.put("entityId", citation.getEntityId());
        data.put("content", excerpt(citation.getExcerpt(), 300));
        return data;
    }

    private String excerpt(String content, int limit) {
        String text = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    /**
     * 写入跨轮锚点：优先场所，其次场馆团购，再次装备，最后约球；检索问答轮没有卡片时
     * 用首条引用兜底。没有新锚点时保留上一轮锚点，保证「这个场地几点关门」这种追问不断链。
     *
     * <p>为什么需要引用兜底：rag_qa 轮只有 citations 没有卡片，若这里只认卡片，
     * 「EQ-0003 质保多久」之后追问「这个保修范围包括什么」就丢失了锚点，
     * 实测会漂到同构的网球拍条款（EQ-0013）。</p>
     */
    private void updateFocusEntity(AgentRequirement requirement,
                                   List<AgentCard> selected,
                                   List<AgentKnowledgeCitation> citations) {
        AgentCard anchor = selected.stream()
                .filter(card -> AgentConstants.CARD_PLACE.equals(card.getType()))
                .findFirst()
                .or(() -> selected.stream()
                        .filter(card -> AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType()))
                        .findFirst())
                .or(() -> selected.stream()
                        .filter(card -> AgentConstants.CARD_EQUIPMENT.equals(card.getType())
                                || AgentConstants.CARD_SECKILL.equals(card.getType()))
                        .findFirst())
                .or(() -> selected.stream()
                        .filter(card -> AgentConstants.CARD_ACTIVITY.equals(card.getType()))
                        .findFirst())
                .orElse(null);
        if (anchor == null) {
            applyCitationFocus(requirement, citations);
            return;
        }
        String type = focusEntityType(anchor);
        String id = focusEntityId(anchor);
        if (type == null || id.isBlank()) {
            return;
        }
        requirement.setFocusEntityType(type);
        requirement.setFocusEntityId(id);
        requirement.setFocusEntityLabel(anchor.getTitle());
    }

    /**
     * 用检索引用兜底锚点。
     *
     * <p>只取首条：引用是按精排相关度排的，首条就是这一轮回答的主体条款。
     * 通用文档（GLOBAL / AF-xx 价格矩阵）跨实体共有，拿它当锚点没有区分度，
     * 反而会让下一轮把所有商品条款都过滤掉，所以跳过。</p>
     */
    private void applyCitationFocus(AgentRequirement requirement, List<AgentKnowledgeCitation> citations) {
        if (citations == null || citations.isEmpty()) {
            return;
        }
        for (AgentKnowledgeCitation citation : citations) {
            if (citation == null || citation.getEntityId() == null || citation.getEntityId().isBlank()) {
                continue;
            }
            String entityId = citation.getEntityId().trim();
            String entityType = citation.getEntityType();
            // 通用文档没有单一实体，不能当跨轮锚点。
            if ("global".equalsIgnoreCase(entityType) || "GLOBAL".equalsIgnoreCase(entityId)) {
                continue;
            }
            requirement.setFocusEntityType(entityType);
            requirement.setFocusEntityId(entityId);
            requirement.setFocusEntityLabel(citation.getDocTitle());
            return;
        }
    }

    private String focusEntityType(AgentCard card) {
        String type = card.getType();
        if (type == null) {
            return null;
        }
        return switch (type) {
            case AgentConstants.CARD_PLACE, AgentConstants.CARD_VENUE_PRODUCT -> "venue";
            case AgentConstants.CARD_EQUIPMENT, AgentConstants.CARD_SECKILL -> "product";
            case AgentConstants.CARD_ACTIVITY -> "activity";
            default -> null;
        };
    }

    private String focusEntityId(AgentCard card) {
        if (AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType())) {
            // 团购的锚点是它所在的真实场所，用户追问「这个场地」时指的是场馆而不是某个套餐。
            String placeId = card.getMeta() == null ? "" : String.valueOf(card.getMeta().getOrDefault("placeId", ""));
            if (notBlank(placeId)) {
                return placeId;
            }
        }
        return card.getAction() == null ? "" : firstNotBlank(card.getAction().getId(), "");
    }

    private boolean matchesSport(AgentCard place, String sportCode) {
        if (sportCode == null || sportCode.isBlank()) {
            return true;
        }
        String placeSport = stringMeta(place, "sportCode");
        return placeSport.isBlank() || placeSport.equals(sportCode);
    }

    private List<AgentCard> distinctActivities(List<AgentCard> cards) {
        LinkedHashMap<String, AgentCard> unique = new LinkedHashMap<>();
        for (AgentCard card : cards) {
            String key = card.getAction() == null || !notBlank(card.getAction().getId())
                    ? firstNotBlank(card.getTitle(), "") + "|" + firstNotBlank(card.getSubtitle(), "")
                    : card.getAction().getId();
            unique.putIfAbsent(key, card);
        }
        return new ArrayList<>(unique.values());
    }

    private String abbreviate(String value) {
        return value == null || value.length() <= 12 ? value : value.substring(0, 12);
    }

    private String stringAttribute(AgentGraphRunContext run, String key) {
        Object value = run.getAttributes().get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private String timePreference(AgentRequirement requirement) {
        if (requirement.getStartTime() == null) {
            return "";
        }
        int hour = requirement.getStartTime().getHour();
        if (hour < 12) return "MORNING";
        if (hour < 18) return "AFTERNOON";
        return "EVENING";
    }

    private void assignCardIds(List<AgentCard> cards) {
        for (AgentCard card : cards) {
            if (card.getCardId() != null && !card.getCardId().isBlank()) {
                continue;
            }
            String actionId = card.getAction() == null ? null : card.getAction().getId();
            String inventoryId = card.getMeta() == null ? null : String.valueOf(card.getMeta().getOrDefault("inventoryId", ""));
            String suffix = actionId == null || actionId.isBlank()
                    ? Integer.toUnsignedString(Objects.hash(card.getType(), card.getTitle()))
                    : actionId;
            card.setCardId(card.getType() + ":" + suffix + (inventoryId == null || inventoryId.isBlank() ? "" : ":" + inventoryId));
        }
    }

    private void sendEvent(SseEmitter emitter, String event, Object data) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(event).data(data));
            }
        } catch (IOException ignored) {
            // The browser may leave the page while a model call is in flight; persistence still completes safely.
        }
    }

    private AgentDecisionResult callModelOrFallback(AgentChatRequest request,
                                                    AgentContext context,
                                                    ChatClient.Builder builder,
                                                    LoginUser loginUser) {
        if (context.cards().isEmpty()) {
            return new AgentDecisionResult(groundedAnswer(context), List.of());
        }
        List<AgentCard> fallback = deterministicSelection(context.cards());
        if (builder == null) {
            AgentContext selected = context.withCards(finalizeSelection(fallback, context));
            bindRecommendationReasons(selected.cards(), Map.of(), "model-unavailable");
            return new AgentDecisionResult(groundedAnswer(selected), selected.cards());
        }
        try {
            // Model receives opaque cardId values and human-readable facts, never database actions.
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userMessage", request.getMessage());
            payload.put("requirement", context.requirement());
            payload.put("city", context.city());
            payload.put("cards", cardsForModel(context.cards()));
            payload.put("userPreference", userPreference(loginUser));
            String content = builder.build()
                    .prompt()
                    .system(SYSTEM_PROMPT)
                    .user(writeJson(payload))
                    .call()
                    .content();
            if (content == null || content.isBlank()) {
                AgentContext selected = context.withCards(finalizeSelection(fallback, context));
                bindRecommendationReasons(selected.cards(), Map.of(), "model-empty");
                return new AgentDecisionResult(groundedAnswer(selected), selected.cards());
            }
            AgentModelDecision modelDecision = objectMapper.readValue(stripJsonFence(content), AgentModelDecision.class);
            List<AgentCard> validated = validateSelection(modelDecision.getSelectedCardIds(), context.cards());
            if (validated.isEmpty()) {
                validated = fallback;
            }
            validated = finalizeSelection(validated, context);
            bindRecommendationReasons(validated, modelDecision.getRecommendationReasons(), "model");
            // Overall explanation remains diagnostic; user-facing reasons are bound to validated card ids above.
            log.debug("Agent model selection explanation: {}", modelDecision.getExplanation());
            AgentContext selected = context.withCards(validated);
            return new AgentDecisionResult(groundedAnswer(selected), validated);
        } catch (Exception ex) {
            log.warn("Agent structured model output failed, using deterministic ranking: {}", ex.getMessage());
            AgentContext selected = context.withCards(finalizeSelection(fallback, context));
            bindRecommendationReasons(selected.cards(), Map.of(), "model-failed");
            return new AgentDecisionResult(groundedAnswer(selected), selected.cards());
        }
    }

    private ChatClient.Builder safeChatClientBuilder() {
        try {
            return chatClientBuilderProvider.getIfAvailable();
        } catch (BeansException ex) {
            return null;
        }
    }

    private String groundedAnswer(AgentContext context) {
        String answer = groundedAnswerBody(context);
        SearchExpansion expansion = context.searchExpansion();
        if (expansion == null) {
            return answer;
        }
        String initialResult = expansion.initialCount() == 0
                ? "没有找到场所"
                : "只找到" + expansion.initialCount() + "个场所";
        String outcome = expansion.finalCount() == 0
                ? "扩大后仍没有符合条件的结果"
                : "现已基于扩大后的真实结果筛选";
        return "原先" + formatRadius(expansion.initialRadiusMeters()) + "范围内" + initialResult
                + "，我已自动扩大到" + formatRadius(expansion.finalRadiusMeters()) + "，" + outcome + "。\n\n"
                + answer;
    }

    private String groundedAnswerBody(AgentContext context) {
        if (hasIntent(context, "BOOKING_RULES")) {
            return bookingRuleTool.queryPlatformBookingRules();
        }
        if (context.cards().isEmpty()) {
            AgentClarificationResolver.Clarification equipmentNoResult =
                    AgentClarificationResolver.equipmentNoResult(context.requirement());
            if (equipmentNoResult != null) {
                return equipmentNoResult.answer();
            }
            if (hasIntent(context, "PLACE")) {
                return "暂时没有找到符合条件的真实场所。可以更换运动类型或场所关键词后再试。";
            }
            if (hasIntent(context, "ACTIVITY")) {
                return "当前城市暂时没有符合时间和水平要求、且仍可加入的约球活动。可以调整时间或水平要求。";
            }
            return "我暂时没有找到合适结果。请补充运动类型、时间或预算后再试一次。";
        }
        List<AgentCard> venueProducts = context.cards().stream()
                .filter(card -> AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType()))
                .limit(4)
                .toList();
        boolean hasPlace = context.cards().stream().anyMatch(card -> AgentConstants.CARD_PLACE.equals(card.getType()));
        if (!venueProducts.isEmpty() && (!context.timePreference().isBlank() || hasPlace)) {
            return groundedVenueProductAnswer(venueProducts, context.timePreference());
        }
        List<AgentCard> equipmentCards = context.cards().stream()
                .filter(card -> AgentConstants.CARD_EQUIPMENT.equals(card.getType()) || AgentConstants.CARD_SECKILL.equals(card.getType()))
                .limit(4)
                .toList();
        if (!equipmentCards.isEmpty()) {
            return groundedEquipmentAnswer(equipmentCards);
        }
        List<AgentCard> activityCards = context.cards().stream()
                .filter(card -> AgentConstants.CARD_ACTIVITY.equals(card.getType()))
                .limit(4)
                .toList();
        if (!activityCards.isEmpty()) {
            return groundedActivityAnswer(activityCards);
        }
        if (!venueProducts.isEmpty()) {
            return groundedVenueProductAnswer(venueProducts, context.timePreference());
        }
        List<AgentCard> placeCards = context.cards().stream()
                .filter(card -> AgentConstants.CARD_PLACE.equals(card.getType()))
                .limit(4)
                .toList();
        if (!placeCards.isEmpty()) {
            return groundedPlaceAnswer(placeCards);
        }
        long placeCount = context.cards().stream().filter(card -> AgentConstants.CARD_PLACE.equals(card.getType())).count();
        long activityCount = context.cards().stream().filter(card -> AgentConstants.CARD_ACTIVITY.equals(card.getType())).count();
        long venueProductCount = context.cards().stream().filter(card -> AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType())).count();
        long equipmentCount = context.cards().stream().filter(card -> AgentConstants.CARD_EQUIPMENT.equals(card.getType())).count();
        long seckillCount = context.cards().stream().filter(card -> AgentConstants.CARD_SECKILL.equals(card.getType())).count();
        List<String> parts = new ArrayList<>();
        if (placeCount > 0) {
            parts.add(placeCount + " 个附近场所");
        }
        if (venueProductCount > 0) {
            parts.add(venueProductCount + " 个场馆团购");
        }
        if (activityCount > 0) {
            parts.add(activityCount + " 个可加入约球");
        }
        if (equipmentCount > 0) {
            parts.add(equipmentCount + " 个装备选择");
        }
        if (seckillCount > 0) {
            parts.add(seckillCount + " 个限时抢购");
        }
        return "我根据你的需求找到了 " + String.join("、", parts) + "。下面的卡片可以直接查看详情或继续操作。";
    }

    private String groundedEquipmentAnswer(List<AgentCard> cards) {
        AgentCard expandedCard = cards.stream()
                .filter(card -> Boolean.TRUE.equals(card.getMeta().get("budgetExpanded")))
                .findFirst()
                .orElse(null);
        StringBuilder answer = new StringBuilder();
        if (expandedCard != null) {
            BigDecimal originalBudget = decimalMeta(expandedCard, "originalBudget");
            BigDecimal increase = decimalMeta(expandedCard, "budgetIncrease");
            answer.append("你设置的预算是 ¥")
                    .append(money(originalBudget))
                    .append("，当前没有符合条件的真实商品。你可以加一点预算，增加 ¥")
                    .append(money(increase))
                    .append(" 后选择下面这件 ")
                    .append(expandedCard.getPrice())
                    .append(" 的装备：\n\n");
        } else {
            answer.append("我只根据当前平台真实可购买装备为你筛选：\n\n");
        }
        for (int i = 0; i < cards.size(); i++) {
            AgentCard card = cards.get(i);
            answer.append(i + 1)
                    .append(". ")
                    .append("**").append(card.getTitle()).append("**")
                    .append(card.getPrice() == null ? "" : "（" + card.getPrice() + "）")
                    .append("：")
                    .append(firstNotBlank(card.getSubtitle(), "可点击商品卡片查看详情"));
            List<String> reasons = reasonTexts(card);
            if (!reasons.isEmpty()) {
                appendSentenceSeparator(answer);
                answer.append("**推荐理由：**").append(String.join("、", reasons));
            }
            appendSentenceSeparator(answer);
            answer.append("\n");
        }
        answer.append("\n需要看参数、加购或购买，请点击下方真实商品卡片。");
        return answer.toString();
    }

    private String groundedVenueProductAnswer(List<AgentCard> cards, String timePreference) {
        String timeText = "EVENING".equals(timePreference)
                ? "你提到的是晚间/今晚需求，我优先给你单场 1 小时或晚间可预约项目"
                : "MORNING".equals(timePreference)
                ? "你提到的是上午时段，我优先给你上午畅打或对应时段项目"
                : "我按可购买、价格和适合场景为你筛选了场馆团购";
        StringBuilder answer = new StringBuilder(timeText).append("：\n\n");
        for (int i = 0; i < cards.size(); i++) {
            AgentCard card = cards.get(i);
            String venueName = stringMeta(card, "venueName");
            answer.append(i + 1)
                    .append(". ")
                    .append("**").append(card.getTitle()).append("**")
                    .append(card.getPrice() == null ? "" : "（" + card.getPrice() + "）")
                    .append("：")
                    .append(venueName.isBlank() ? "" : venueName + "，")
                    .append(firstNotBlank(card.getSubtitle(), "可点击团购卡片查看详情"));
            Object timeMatch = card.getMeta().get("timeMatch");
            if (timeMatch != null) {
                appendSentenceSeparator(answer);
                answer.append("时段匹配：").append(timeMatch);
            }
            List<String> reasons = reasonTexts(card);
            if (!reasons.isEmpty()) {
                appendSentenceSeparator(answer);
                answer.append("**推荐理由：**").append(String.join("、", reasons));
            }
            appendSentenceSeparator(answer);
            answer.append("\n");
        }
        return answer.append("\n如果要下单，请点击对应团购卡片，前端会再让你确认。").toString();
    }

    /** Builds an activity-specific answer from validated card facts instead of a generic count. */
    private String groundedActivityAnswer(List<AgentCard> cards) {
        StringBuilder answer = new StringBuilder("为你找到以下仍可加入的约球活动：\n\n");
        for (int i = 0; i < cards.size(); i++) {
            AgentCard card = cards.get(i);
            answer.append(i + 1)
                    .append(". **").append(card.getTitle()).append("**：")
                    .append(firstNotBlank(card.getSubtitle(), "时间和场所以活动详情为准"));
            if (card.getTags() != null && !card.getTags().isEmpty()) {
                appendSentenceSeparator(answer);
                answer.append(String.join("、", card.getTags()));
            }
            List<String> reasons = reasonTexts(card);
            if (!reasons.isEmpty()) {
                appendSentenceSeparator(answer);
                answer.append("**可加入依据：**").append(String.join("、", reasons));
            }
            appendSentenceSeparator(answer);
            answer.append("\n");
        }
        return answer.append("\n点击活动卡片中的“加入”，确认后才会提交加入请求。").toString();
    }

    private String groundedPlaceAnswer(List<AgentCard> cards) {
        StringBuilder answer = new StringBuilder("我按距离、营业信息和场馆条件为你筛选：\n\n");
        for (int i = 0; i < cards.size(); i++) {
            AgentCard card = cards.get(i);
            answer.append(i + 1)
                    .append(". ")
                    .append("**").append(card.getTitle()).append("**")
                    .append("：")
                    .append(firstNotBlank(card.getSubtitle(), "可点击场所卡片查看详情"));
            List<String> reasons = reasonTexts(card);
            if (!reasons.isEmpty()) {
                appendSentenceSeparator(answer);
                answer.append("**推荐理由：**").append(String.join("、", reasons));
            }
            appendSentenceSeparator(answer);
            answer.append("\n");
        }
        return answer.append("\n团购和时段以场所卡片中的平台实时可售数据为准。").toString();
    }

    private void appendSentenceSeparator(StringBuilder answer) {
        if (answer.isEmpty()) {
            return;
        }
        char last = answer.charAt(answer.length() - 1);
        if ("。.!！?？；;".indexOf(last) < 0) {
            answer.append("。");
        }
    }

    private List<String> reasonTexts(AgentCard card) {
        Object resolvedReason = card.getMeta().get(AgentRecommendationReasonResolver.REASON_KEY);
        if (resolvedReason instanceof String text && !text.isBlank()) {
            return List.of(text);
        }
        Object aiReason = card.getMeta().get("aiRecommendReason");
        if (aiReason instanceof String text && !text.isBlank()) {
            return List.of(text);
        }
        Object reasons = card.getMeta().get("recommendReasons");
        if (reasons instanceof List<?> list) {
            return list.stream().map(String::valueOf).filter(text -> !text.isBlank()).limit(3).toList();
        }
        Object pros = card.getMeta().get("pros");
        if (pros instanceof List<?> list) {
            return list.stream().map(String::valueOf).filter(text -> !text.isBlank()).limit(3).toList();
        }
        return List.of();
    }

    private void bindRecommendationReasons(List<AgentCard> cards,
                                           Map<String, String> modelReasons,
                                           String stage) {
        AgentRecommendationReasonResolver.BindingResult result =
                AgentRecommendationReasonResolver.bind(cards, modelReasons);
        log.info("agent.reasons stage={} aiCount={} ruleFallbackCount={}",
                stage, result.aiCount(), result.ruleCount());
    }

    private List<String> quickReplies(AgentContext context, AgentRouteIntent intent) {
        // 非推荐/顾问路径没有卡片，按意图给能直接执行的下一步，而不是沿用卡片相关的追问。
        if (intent != AgentRouteIntent.RECOMMEND && intent != AgentRouteIntent.ADVISOR) {
            return intentQuickReplies(intent);
        }
        if (intent == AgentRouteIntent.ADVISOR && context.cards().isEmpty()) {
            return intentQuickReplies(intent);
        }
        List<String> replies = new ArrayList<>();
        if (hasCardType(context, AgentConstants.CARD_PLACE)) {
            addQuickReply(replies, "看看这些场所的团购");
            addQuickReply(replies, "帮我按距离重新筛");
        }
        if (hasCardType(context, AgentConstants.CARD_VENUE_PRODUCT)) {
            addQuickReply(replies, "哪一个团购最划算");
            addQuickReply(replies, "帮我看预约规则");
        }
        if (hasCardType(context, AgentConstants.CARD_ACTIVITY)) {
            addQuickReply(replies, "哪些局现在能加入");
            addQuickReply(replies, "帮我选适合新手的局");
        }
        if (hasCardType(context, AgentConstants.CARD_EQUIPMENT) || hasCardType(context, AgentConstants.CARD_SECKILL)) {
            if (context.cards().stream()
                    .anyMatch(card -> Boolean.TRUE.equals(card.getMeta().get("budgetExpanded")))) {
                addQuickReply(replies, "这件适合新手吗");
                addQuickReply(replies, "这款装备质保多久？");
                addQuickReply(replies, "看看这件的优缺点");
            } else {
                addQuickReply(replies, "帮我按预算筛装备");
                addQuickReply(replies, "这款装备质保多久？");
                addQuickReply(replies, "这几件适合新手吗");
            }
        }
        if (replies.isEmpty()) {
            AgentClarificationResolver.Clarification equipmentNoResult =
                    AgentClarificationResolver.equipmentNoResult(context.requirement());
            if (equipmentNoResult != null) {
                equipmentNoResult.quickReplies().forEach(reply -> addQuickReply(replies, reply));
            } else if (hasIntent(context, "PLACE")) {
                addQuickReply(replies, "换个运动类型试试");
                addQuickReply(replies, "换个场所关键词");
            } else if (hasIntent(context, "ACTIVITY")) {
                // 快捷追问必须携带可以被结构化解析器执行的真实条件，不能只给模糊操作名。
                String dayText = LocalTime.now(BUSINESS_ZONE).isBefore(DEMO_ACTIVITY_START_TIME) ? "今天" : "明天";
                addQuickReply(replies, "查看" + dayText + "19:00可加入的局");
                addQuickReply(replies, "不限水平查看" + dayText + "可加入的局");
            } else if (hasIntent(context, "BOOKING_RULES")) {
                addQuickReply(replies, "看看附近可订场所");
                addQuickReply(replies, "今晚附近能打球吗");
            } else {
                addQuickReply(replies, "补充运动类型");
                addQuickReply(replies, "补充预算范围");
            }
        } else if (!context.sportCodes().isEmpty()
                && (hasCardType(context, AgentConstants.CARD_PLACE)
                || hasCardType(context, AgentConstants.CARD_VENUE_PRODUCT))) {
            addQuickReply(replies, "换成离我更近的");
        }
        return replies.stream().limit(4).toList();
    }

    /** 非推荐路径的追问必须能被结构化解析器执行，不能只给模糊的操作名。 */
    private List<String> intentQuickReplies(AgentRouteIntent intent) {
        return switch (intent) {
            case CHITCHAT -> List.of("帮我找今晚附近的场地", "看看今晚有哪些约球局");
            case RAG_QA -> List.of("看看附近可订的场地", "今晚附近能打球吗");
            case ADVISOR -> List.of("看看附近可订的场地", "今晚附近能打球吗");
            case HUMAN -> List.of("先帮我找场地", "查看预约规则");
            case RECOMMEND -> List.of();
        };
    }

    private boolean hasCardType(AgentContext context, String cardType) {
        return context.cards().stream().anyMatch(card -> cardType.equals(card.getType()));
    }

    private boolean hasIntent(AgentContext context, String intent) {
        return hasIntent(context.requirement(), intent);
    }

    private boolean hasIntent(AgentRequirement requirement, String intent) {
        return requirement != null
                && requirement.getIntents() != null
                && requirement.getIntents().contains(intent);
    }

    private void addQuickReply(List<String> replies, String text) {
        if (!replies.contains(text)) {
            replies.add(text);
        }
    }

    private List<Map<String, Object>> cardsForModel(List<AgentCard> cards) {
        return cards.stream()
                .map(card -> {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("cardId", card.getCardId());
                    data.put("type", card.getType());
                    data.put("title", card.getTitle());
                    data.put("subtitle", card.getSubtitle());
                    data.put("price", card.getPrice());
                    data.put("tags", card.getTags());
                    if (card.getMeta() != null) {
                        for (String key : MODEL_META_KEYS) {
                            Object value = card.getMeta().get(key);
                            if (value != null) {
                                data.put(key, value);
                            }
                        }
                    }
                    return data;
                })
                .toList();
    }

    private List<AgentCard> validateSelection(List<String> selectedCardIds, List<AgentCard> candidates) {
        if (selectedCardIds == null || selectedCardIds.isEmpty()) {
            return List.of();
        }
        Map<String, AgentCard> byId = candidates.stream()
                .filter(card -> card.getCardId() != null && !card.getCardId().isBlank())
                .collect(java.util.stream.Collectors.toMap(
                        AgentCard::getCardId,
                        card -> card,
                        (left, right) -> left,
                        LinkedHashMap::new));
        return selectedCardIds.stream()
                .distinct()
                .map(byId::get)
                .filter(Objects::nonNull)
                .limit(4)
                .toList();
    }

    private List<AgentCard> deterministicSelection(List<AgentCard> cards) {
        return cards.stream()
                .sorted(Comparator.comparingInt(this::recommendScore).reversed())
                .limit(4)
                .toList();
    }

    private int recommendScore(AgentCard card) {
        Object value = card.getMeta() == null ? null : card.getMeta().get("recommendScore");
        return value instanceof Number number ? number.intValue() : 50;
    }

    /**
     * Applies backend business guarantees after the model chooses candidate ids.
     * The model may rank candidates, but it cannot shrink a place recommendation to one card
     * when multiple real places are available.
     */
    private List<AgentCard> finalizeSelection(List<AgentCard> selected, AgentContext context) {
        List<AgentCard> covered = ensurePlaceRecommendationCoverage(
                selected, context.cards(), context.requirement());
        return expandPlaceContext(covered, context.cards());
    }

    /**
     * Ensures place-oriented answers contain enough alternatives for comparison.
     * Places with a same-place, currently purchasable venue product are appended first.
     */
    private List<AgentCard> ensurePlaceRecommendationCoverage(List<AgentCard> selected,
                                                              List<AgentCard> candidates,
                                                              AgentRequirement requirement) {
        boolean placeIntent = requirement.getIntents() != null
                && requirement.getIntents().contains("PLACE");
        if (!placeIntent) {
            return selected;
        }
        List<AgentCard> placeCandidates = candidates.stream()
                .filter(card -> AgentConstants.CARD_PLACE.equals(card.getType()))
                .sorted(Comparator
                        .comparing((AgentCard place) -> hasVenueProduct(place, candidates)).reversed()
                        .thenComparing(Comparator.comparingInt(this::recommendScore).reversed()))
                .toList();
        int targetCount = Math.min(MIN_PLACE_RECOMMENDATIONS, placeCandidates.size());
        if (targetCount == 0) {
            return selected;
        }

        LinkedHashMap<String, AgentCard> completed = new LinkedHashMap<>();
        selected.forEach(card -> completed.putIfAbsent(card.getCardId(), card));
        Set<String> representedPlaces = new HashSet<>();
        selected.stream().map(this::placeIdOf).filter(id -> !id.isBlank()).forEach(representedPlaces::add);
        for (AgentCard place : placeCandidates) {
            if (representedPlaces.size() >= targetCount) {
                break;
            }
            String placeId = placeIdOf(place);
            if (!placeId.isBlank() && representedPlaces.add(placeId)) {
                completed.putIfAbsent(place.getCardId(), place);
            }
        }
        return completed.values().stream().limit(4).toList();
    }

    private boolean hasVenueProduct(AgentCard place, List<AgentCard> candidates) {
        String placeId = placeIdOf(place);
        return !placeId.isBlank() && candidates.stream()
                .filter(candidate -> AgentConstants.CARD_VENUE_PRODUCT.equals(candidate.getType()))
                .anyMatch(candidate -> Objects.equals(placeId, placeIdOf(candidate)));
    }

    private String placeIdOf(AgentCard card) {
        if (AgentConstants.CARD_PLACE.equals(card.getType()) && card.getAction() != null) {
            return firstNotBlank(card.getAction().getId(), "");
        }
        if (AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType()) && card.getMeta() != null) {
            return String.valueOf(card.getMeta().getOrDefault("placeId", ""));
        }
        return "";
    }

    /** Adds the real place card next to a selected venue product so the mobile card remains navigable. */
    private List<AgentCard> expandPlaceContext(List<AgentCard> selected, List<AgentCard> candidates) {
        LinkedHashMap<String, AgentCard> expanded = new LinkedHashMap<>();
        for (AgentCard card : selected) {
            if (AgentConstants.CARD_VENUE_PRODUCT.equals(card.getType()) && card.getMeta() != null) {
                String placeId = String.valueOf(card.getMeta().getOrDefault("placeId", ""));
                candidates.stream()
                        .filter(candidate -> AgentConstants.CARD_PLACE.equals(candidate.getType()))
                        .filter(candidate -> candidate.getAction() != null
                                && Objects.equals(candidate.getAction().getId(), placeId))
                        .findFirst()
                        .ifPresent(place -> expanded.putIfAbsent(place.getCardId(), place));
            }
            expanded.putIfAbsent(card.getCardId(), card);
            if (AgentConstants.CARD_PLACE.equals(card.getType()) && card.getAction() != null) {
                String placeId = card.getAction().getId();
                // 模型只选场所时，也附带同一真实场所的最佳可售团购；前端无需再次猜测或查询。
                candidates.stream()
                        .filter(candidate -> AgentConstants.CARD_VENUE_PRODUCT.equals(candidate.getType()))
                        .filter(candidate -> candidate.getMeta() != null
                                && Objects.equals(String.valueOf(candidate.getMeta().getOrDefault("placeId", "")), placeId))
                        .max(Comparator.comparingInt(this::recommendScore))
                        .ifPresent(product -> expanded.putIfAbsent(product.getCardId(), product));
            }
        }
        return expanded.values().stream().limit(6).toList();
    }

    private String stripJsonFence(String content) {
        String value = content == null ? "" : content.trim();
        if (value.startsWith("```")) {
            value = value.replaceFirst("^```(?:json)?\\s*", "")
                    .replaceFirst("\\s*```$", "");
        }
        int start = value.indexOf('{');
        int end = value.lastIndexOf('}');
        return start >= 0 && end > start ? value.substring(start, end + 1) : value;
    }

    private Map<String, Object> userPreference(LoginUser loginUser) {
        if (loginUser == null) {
            return Map.of();
        }
        Map<String, Object> preference = new LinkedHashMap<>();
        preference.put("city", loginUser.getCity());
        preference.put("level", loginUser.getLevel());
        return preference;
    }

    private void checkRateLimit(Long userId, String clientIp) {
        // 登录用户按 userId 限流，游客按 IP 限流；窗口时间由 Redis key TTL 控制。
        String key = userId != null && userId > 0
                ? RedisConstants.AGENT_RATE_USER_KEY + userId
                : RedisConstants.AGENT_RATE_IP_KEY + (clientIp == null ? "unknown" : clientIp);
        Long count = redisTemplate.opsForValue().increment(key);
        if (count != null && count == 1L) {
            redisTemplate.expire(key, RedisConstants.AGENT_RATE_TTL);
        }
        if (count != null && count > agentProperties.getRateLimitPerMinute()) {
            throw new BusinessException(429, "AI 助手访问太频繁，请稍后再试");
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new BusinessException("AI 助手数据序列化失败");
        }
    }

    private Integer placeRankOf(AgentCard place) {
        Object value = place.getMeta().get("placeRank");
        return value instanceof Number number ? number.intValue() : null;
    }

    private void attachPlaceContext(AgentCard product, AgentCard place) {
        if (product == null || place == null) {
            return;
        }
        Map<String, Object> meta = product.getMeta();
        meta.put("venueName", place.getTitle());
        meta.put("placeTitle", place.getTitle());
        meta.put("placeSubtitle", place.getSubtitle());
        meta.put("city", place.getMeta().get("city"));
        meta.put("placeRank", place.getMeta().get("placeRank"));
        meta.put("distanceMeters", place.getMeta().get("distanceMeters"));
        meta.put("placeSource", "amap");
        if (place.getAction() != null) {
            meta.put("placeId", place.getAction().getId());
        }
    }

    private String stringMeta(AgentCard card, String key) {
        Object value = card.getMeta().get(key);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).trim();
        if ("venueName".equals(key) && text.matches("\\d+")) {
            return "";
        }
        return text;
    }

    private BigDecimal decimalMeta(AgentCard card, String key) {
        if (card == null || card.getMeta() == null) {
            return null;
        }
        Object value = card.getMeta().get(key);
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        try {
            return value == null ? null : new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String money(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private AgentClarificationResolver.Clarification clarification(AgentGraphRunContext run) {
        Object value = run.getAttributes().get(RUN_CLARIFICATION);
        return value instanceof AgentClarificationResolver.Clarification clarification
                ? clarification
                : null;
    }

    private boolean containsAny(String message, String... keywords) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        for (String keyword : keywords) {
            if (text.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private String firstNotBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private record AgentContext(AgentRequirement requirement,
                                List<String> sportCodes,
                                String city,
                                Double lng,
                                Double lat,
                                Integer budget,
                                String timePreference,
                                List<AgentCard> cards,
                                SearchExpansion searchExpansion) {
        private AgentContext withCards(List<AgentCard> selectedCards) {
            return new AgentContext(requirement, sportCodes, city, lng, lat, budget,
                    timePreference, selectedCards, searchExpansion);
        }

        private AgentContext withSearchExpansion(SearchExpansion expansion) {
            return new AgentContext(requirement, sportCodes, city, lng, lat, budget,
                    timePreference, cards, expansion);
        }
    }

    private record SearchExpansion(int initialRadiusMeters,
                                   int finalRadiusMeters,
                                   int initialCount,
                                   int finalCount) {
    }

    private record AgentDecisionResult(String answer, List<AgentCard> cards) {
    }
}
