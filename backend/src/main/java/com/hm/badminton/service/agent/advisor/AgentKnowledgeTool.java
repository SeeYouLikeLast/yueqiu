package com.hm.badminton.service.agent.advisor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.rag.KnowledgeEntityScope;
import com.hm.badminton.service.agent.IAgentKnowledgeRetriever;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识检索工具：把 RAG 接缝暴露成模型可自主调用的 {@code retrieveKnowledge}。
 *
 * <p>与旧 {@code retrieveKnowledge / answerKnowledge} 节点区别：旧链路是路由命中资料问句后
 * 直接调检索器；这里由顾问子 Agent 的模型决定何时调用、传什么 query 与实体过滤条件。
 * 复用同一个 {@link IAgentKnowledgeRetriever}（Milvus + PG 精排），证据门禁、超时/异常降级、
 * 引用编号规则保持一致；检索失败只返回空 citations，绝不抛异常中断对话。</p>
 *
 * <p>兜底：当用户用「这个/这件/这款…」指代上一轮实体而模型没传实体参数时，工具自动补上
 * 本轮 focus 锚点（与旧 rag_qa 行为一致），并把实体名拼进检索语句。</p>
 */
@Component
public class AgentKnowledgeTool {

    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeTool.class);

    private final ObjectProvider<IAgentKnowledgeRetriever> retrieverProvider;
    private final AgentProperties agentProperties;
    private final ObjectMapper objectMapper;

    public AgentKnowledgeTool(ObjectProvider<IAgentKnowledgeRetriever> retrieverProvider,
                              AgentProperties agentProperties,
                              ObjectMapper objectMapper) {
        this.retrieverProvider = retrieverProvider;
        this.agentProperties = agentProperties;
        this.objectMapper = objectMapper;
    }

    @Tool(name = "retrieveKnowledge",
            description = "查询「约个球」平台资料库的真实原文条款。资料包含：18 份商品条款书（质保/保修多久与范围、开胶/断裂/断框等故障处理、拉线磅数、材质规格、尺码、使用保养、除外责任）、8 份场馆服务协议（营业时间、地址、设施、预约/退改/核销/私教/混用规则）以及通用条款与价格费率表。凡用户问质保、保修、规格参数、营业时间、预约/退改规则、售后责任等资料型问题，必须先调用本工具，再依据返回的引用作答；引用时在句末标注对应 [ref-001] 形式的编号，只能使用本工具返回的 refId。")
    public String retrieveKnowledge(
            @ToolParam(description = "检索问题：用用户原话或改写后的完整问句（如「这款装备质保多久」「EQ-0003 拍框断了算谁的」「通勤馆几点开门」）") String query,
            @ToolParam(required = false, description = "实体类型：product（商品）或 venue（场馆）；不确定时可省略") String entityType,
            @ToolParam(required = false, description = "实体编号：商品传商品卡片里的 id 数字（如 1）；场馆传场馆编码（如 VN-0001）；不确定时可省略") String entityId,
            ToolContext toolContext) {
        AdvisorTurn turn = AdvisorTurn.from(toolContext);
        if (turn == null) {
            return error("缺少顾问上下文");
        }
        // 检索语句以用户原话为准：模型改写（扩写/换词）会改变向量与 BM25 的排序，
        // 实测把「足球打多少气压」改成「羽毛球需要打气压吗」直接检索到别的运动。只有
        // 模型传入的 query 是原话的原文子串（例如复合问句里摘出的一句）时才采用它。
        String raw = turn.getMessage() == null ? "" : turn.getMessage().trim();
        String provided = query == null ? "" : query.trim();
        String text;
        if (!provided.isEmpty() && !raw.isEmpty() && (raw.equals(provided) || raw.contains(provided))) {
            text = provided;
        } else if (!raw.isEmpty()) {
            text = raw;
        } else {
            text = provided;
        }
        if (text.isEmpty()) {
            return error("检索问题不能为空");
        }
        String type = blankToNull(entityType);
        String id = blankToNull(entityId);
        // 模型漏传实体参数且用户在指代上一轮实体：补回 focus 锚点；模型显式传了完整实体则以模型为准。
        // 只传了 entityType 而没传 entityId 不算完整实体（Milvus 侧只按类型过滤仍会跨实体召回）。
        boolean focusFilled = false;
        if (turn.isFocusReference() && id == null) {
            String focusType = blankToNull(turn.getFocusEntityType());
            String focusId = blankToNull(turn.getFocusEntityId());
            if (focusId != null && (type == null || type.equalsIgnoreCase(focusType))) {
                type = focusType != null ? focusType : type;
                id = focusId;
                focusFilled = true;
            }
        }
        if (focusFilled) {
            String label = turn.getFocusEntityLabel();
            if (label != null && !label.isBlank() && !text.contains(label)) {
                text = (text + " " + label).trim();
            }
        }
        // 同轮复合问句（先推荐再问条款）：模型可能没把刚查到的商品 id 传过来（甚至只传了
        // entityType=product），按本轮已收集的卡片推断实体；否则会退化成跨实体检索而引到别的商品条款。
        if (id == null) {
            AdvisorTurn.EntityAnchor anchor = turn.inferEntityAnchor(text);
            if (anchor != null && (type == null || type.equalsIgnoreCase(anchor.entityType()))) {
                type = blankToNull(anchor.entityType());
                id = blankToNull(anchor.entityId());
                String label = anchor.label();
                if (label != null && !label.isBlank() && !text.contains(label)) {
                    text = (text + " " + label).trim();
                }
            }
        }
        IAgentKnowledgeRetriever retriever = retriever();
        if (!agentProperties.isKnowledgeRagEnabled() || retriever == null) {
            return json(resultOf(List.of(), "资料检索当前不可用，请如实告知用户暂时查不到，不要编造答案。", true));
        }
        turn.stage("查阅资料", "正在核对平台资料与条款原文");
        try {
            int topK = Math.max(1, Math.min(agentProperties.getKnowledgeTopK(), 10));
            double minScore = Math.max(0D, Math.min(1D, agentProperties.getKnowledgeMinScore()));
            String normalizedType = KnowledgeEntityScope.normalizeEntityType(type);
            List<AgentKnowledgeHit> hits = retriever.retrieve(text, normalizedType, id, topK);
            List<AgentKnowledgeCitation> added = turn.addCitations(hits, topK, minScore);
            if (!added.isEmpty()) {
                turn.emit("citations", new ArrayList<>(turn.getCitations()));
            }
            String hint = added.isEmpty()
                    ? "没有检索到达到相关度门槛的资料。请如实说明资料里没有写明，不要用常识编造。"
                    : "引用这些内容时必须在句末标注对应的 [refId]（例如 [ref-001]）；价格、可售时段、剩余名额等实时信息只能提示用户查看卡片，不要给出具体数字。";
            return json(resultOf(added, hint, false));
        } catch (RuntimeException ex) {
            log.warn("advisor.knowledge failed requestId={} reason={} message={}",
                    turn.getRequestId(), ex.getClass().getSimpleName(), ex.getMessage());
            return json(resultOf(List.of(), "资料检索暂时失败，请如实告知用户暂时查不到，不要编造答案。", true));
        }
    }

    private Map<String, Object> resultOf(List<AgentKnowledgeCitation> citations, String hint, boolean degraded) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentKnowledgeCitation citation : citations) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("refId", citation.getRefId());
            item.put("entityType", citation.getEntityType());
            item.put("entityId", citation.getEntityId());
            item.put("docTitle", citation.getDocTitle());
            item.put("sectionPath", citation.getSectionPath());
            item.put("excerpt", citation.getExcerpt());
            items.add(item);
        }
        result.put("citations", items);
        result.put("hint", hint);
        if (degraded) {
            result.put("degraded", true);
        }
        return result;
    }

    private String error(String message) {
        return json(Map.of("citations", List.of(), "error", message));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return "{\"citations\":[],\"error\":\"检索结果序列化失败\"}";
        }
    }

    private IAgentKnowledgeRetriever retriever() {
        if (retrieverProvider == null) {
            return null;
        }
        try {
            return retrieverProvider.getIfAvailable();
        } catch (BeansException ex) {
            return null;
        }
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
