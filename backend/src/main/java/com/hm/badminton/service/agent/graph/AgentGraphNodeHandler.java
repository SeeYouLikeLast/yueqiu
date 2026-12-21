package com.hm.badminton.service.agent.graph;

import com.hm.badminton.dto.agent.AgentCard;

import java.util.List;

/** Business operations executed by the nodes of the AI recommendation graph. */
public interface AgentGraphNodeHandler {

    void beginTurn(AgentGraphRunContext run);

    void understandRequirement(AgentGraphRunContext run);

    /** 四路分流的决策节点，返回结果同时写入状态键 {@link AgentGraphState#INTENT}。 */
    AgentRouteIntent routeIntent(AgentGraphRunContext run);

    /** 闲聊路径：固定话术，不查库、不调模型。 */
    void answerChitchat(AgentGraphRunContext run);

    /** 人工路径：记录转人工请求并给出可达的人工入口。 */
    void humanHandoff(AgentGraphRunContext run);

    /** 知识问答路径：按聚焦实体检索证据，结果写 {@link AgentGraphState#CITATIONS}。 */
    void retrieveKnowledge(AgentGraphRunContext run);

    /** 知识问答路径：证据门禁 + 带 [ref-00x] 作答。 */
    void answerKnowledge(AgentGraphRunContext run);

    /** 顾问子 Agent：模型绑定工具（业务工具 + RAG 工具）自行选择调用，产出答案/卡片/引用。 */
    void advisorAgent(AgentGraphRunContext run);

    /** 推荐路径：向 SSE 推送接下来要查哪些业务分支。 */
    void dispatchTools(AgentGraphRunContext run);

    AgentPlaceBranchResult queryPlacesAndProducts(AgentGraphRunContext run);

    /**
     * 约球分支依赖场所结果，由场地逐个扇出查询。
     *
     * @param places 场所分支产出并已确定的可展示场所（最多 3 个）
     */
    List<AgentCard> queryActivities(AgentGraphRunContext run, List<AgentCard> places);

    List<AgentCard> queryEquipment(AgentGraphRunContext run);

    void mergeCandidates(AgentGraphRunContext run,
                         List<AgentCard> places,
                         List<AgentCard> venueProducts,
                         List<AgentCard> activities,
                         List<AgentCard> equipment);

    /** 推荐路径的可选补充：只给候选卡片附软知识，不单独产出答案。 */
    void enrichKnowledge(AgentGraphRunContext run);

    void scoreCandidates(AgentGraphRunContext run);

    void selectCandidates(AgentGraphRunContext run);

    void persistAnswer(AgentGraphRunContext run);
}
