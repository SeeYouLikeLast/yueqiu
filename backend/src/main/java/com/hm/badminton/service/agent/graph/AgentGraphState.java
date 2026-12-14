package com.hm.badminton.service.agent.graph;

/** Shared key names used by the StateGraph and the request-scoped run context. */
public final class AgentGraphState {

    public static final String REQUEST_ID = "requestId";
    public static final String CONVERSATION_ID = "conversationId";
    public static final String REQUIREMENT_READY = "requirementReady";
    /** 本轮分流结果，取值见 {@link AgentRouteIntent#code()}。条件边按它选目标节点。 */
    public static final String INTENT = "intent";
    /** 跨轮指代锚点，随本轮请求带出上一轮选中的实体。 */
    public static final String FOCUS_ENTITY_TYPE = "focusEntityType";
    public static final String FOCUS_ENTITY_ID = "focusEntityId";
    public static final String FOCUS_ENTITY_LABEL = "focusEntityLabel";
    public static final String PLACE_CARDS = "placeCards";
    public static final String VENUE_PRODUCT_CARDS = "venueProductCards";
    public static final String ACTIVITY_CARDS = "activityCards";
    public static final String EQUIPMENT_CARDS = "equipmentCards";
    public static final String CANDIDATE_COUNT = "candidateCount";
    public static final String RAG_EVIDENCE_COUNT = "ragEvidenceCount";
    /** 知识问答路径：改写后的检索语句、引用列表、命中数与降级标记。 */
    public static final String RAG_QUERY = "ragQuery";
    public static final String CITATIONS = "citations";
    public static final String RAG_HIT_COUNT = "ragHitCount";
    public static final String RAG_DEGRADED = "ragDegraded";
    public static final String SCORED_COUNT = "scoredCount";
    public static final String SELECTED_COUNT = "selectedCount";
    public static final String RESPONSE = "response";

    private AgentGraphState() {
    }
}
