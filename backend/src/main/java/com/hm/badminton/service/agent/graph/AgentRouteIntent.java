package com.hm.badminton.service.agent.graph;

/**
 * 一轮对话的四个分流目标。
 *
 * <p>图里的条件边只认字符串，枚举负责把「业务含义」和「节点名」解耦：
 * 节点名可以改，路由语义（chitchat / rag_qa / human / recommend）不变。</p>
 */
public enum AgentRouteIntent {

    /** 寒暄、自我介绍、能力询问等与业务无关的短对话。 */
    CHITCHAT("chitchat"),
    /** 询问场地资料、商品参数、预约与退款规则，需要检索知识后作答。 */
    RAG_QA("rag_qa"),
    /** 投诉、纠纷、明确要求人工，交给人工通道。 */
    HUMAN("human"),
    /** 顾问子 Agent：模型绑定工具（含 RAG 检索），在本轮自行选工具作答（安心保范式）。 */
    ADVISOR("advisor"),
    /** 推荐场所 / 约球 / 装备，走原有的查询-合并-打分-选择链路（advisor-enabled=false 时回退）。 */
    RECOMMEND("recommend");

    private final String code;

    AgentRouteIntent(String code) {
        this.code = code;
    }

    /** 写入 StateGraph 状态、SSE 事件和日志的稳定字符串。 */
    public String code() {
        return code;
    }

    public static AgentRouteIntent fromCode(String code) {
        if (code != null) {
            for (AgentRouteIntent intent : values()) {
                if (intent.code.equals(code)) {
                    return intent;
                }
            }
        }
        return RECOMMEND;
    }
}
