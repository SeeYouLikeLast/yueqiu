package com.hm.badminton.service.agent.advisor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.graph.AgentGraphRunContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 顾问子 Agent：模型自行决定调用哪些工具（含 RAG 工具），再依据工具结果作答。
 *
 * <p>对应安心保的「路由 → 子 Agent → 模型选 RAG 工具」范式。与旧推荐链路相比：
 * 路由只负责把业务请求交给这里；这里绑定 {@link AdvisorBusinessTools}（场所/团购/约球/装备/
 * 规则）与 {@link AgentKnowledgeTool}（RAG 检索），模型在一轮内按需连续调用，工具把真实
 * 卡片与引用收集到 {@link AdvisorTurn}，最终由本服务统一回传给图侧落库与响应。</p>
 *
 * <p>失败降级：模型不可用或调用异常时返回兜底文案与空卡片（不编造），图侧仍会正常落库；
 * 需要完整旧行为时可关闭 {@code hm.agent.advisor-enabled} 回退旧四路图。</p>
 */
@Service
public class AgentAdvisorService {

    private static final Logger log = LoggerFactory.getLogger(AgentAdvisorService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final java.util.regex.Pattern CITATION_REF_PATTERN = java.util.regex.Pattern.compile("\\[(ref-\\d{3,})\\]");
    /** 单轮回传给前端的卡片上限：与旧推荐链路「最多 4~6 张」的展示规模对齐。 */
    private static final int MAX_RETURNED_CARDS = 6;

    private static final Pattern KNOWLEDGE_HINT_PATTERN = Pattern.compile(
            "质保|保修|保固|条款|规则|参数|规格|材质|磅数|型号|重量|尺寸|尺码|营业|开放时间|关门|几点|地址|电话"
                    + "|停车|淋浴|退款|退订|改期|取消|核销|有效期|注意事项|区别|怎么选|适合|能带|可以带|儿童|学生|包场"
                    + "|开胶|脱胶|开线|断|变形|维修|售后|换新|气压|硬度|配重|平衡点|拍面|线径|开课|私教|混用|水平"
                    + "|多少钱|价格|收费|费率|费用|退能退|退多少");

    /** 即使本轮已经查到了卡片，出现这些明确资料诉求时也必须有引用（不能用卡片字段代替条款）。 */
    private static final Pattern KNOWLEDGE_DEMAND_PATTERN = Pattern.compile(
            "质保|保修|保固|条款|规则|参数|规格|材质|磅数|型号|尺码|营业|开放时间|关门|几点|地址|电话"
                    + "|退款|退订|改期|核销|开胶|脱胶|开线|断框|断裂|气压|硬度|配重|平衡点|线径|开课|私教|混用"
                    + "|多少钱|价格|收费|费率|适合什么|什么水平|适合哪|哪款适合");

    private static final String GROUNDED_ANSWER_PROMPT = """
            你是「约个球」的资料问答助手，只能依据 citations 里的证据作答。
            1. 每条结论后面必须标注来源编号，格式如 [ref-001]；编号只能来自 citations，禁止虚构。
            2. citations 里没有写的信息，直接说「资料里没有写明」，不要用常识补全。
            3. 价格、可售时段、剩余名额这类实时信息只提示用户查看卡片，不要给出具体数字。
            4. 用中文回答，分点简洁，不要输出 JSON 或 Markdown 代码块。
            """;

    private static final String ADVISOR_SYSTEM_PROMPT = """
            你是「约个球」平台的智能顾问，需要先调用工具查询真实数据再回答。可用工具：
            - searchNearbyPlaces：查附近真实运动场所，并同时返回前两个场所当前可售的场馆团购/时段；
            - searchJoinableActivities：查可加入的公开约球局（可传场所 placeId 精确匹配）；
            - searchEquipment：查可立即购买的真实装备商品（预算内无结果会自动给出最接近预算的商品）；
            - queryPlatformBookingRules：读平台统一的预约、核销、退款规则；
            - retrieveKnowledge：查平台资料原文（商品条款书、场馆服务协议、通用规则与价格费率表）。

            必须遵守：
            1. 只能依据工具返回的真实卡片与引用回答，禁止编造场馆、商品、价格、库存、可售时段或条款。[ref-xxx] 编号只允许在调用 retrieveKnowledge 并拿到对应 refId 后使用；没有调用或没有返回引用时，严禁给卡片、商品或任何句子编造 [ref-xxx] 标记。
            2. 用户找场地/附近场馆/团购时调用 searchNearbyPlaces；问约球局时调用 searchJoinableActivities，问某个场地就把该场所的 id 作为 placeId 传入。没有查到就如实说明，不要编造。
            3. 用户问质保、保修、开胶/断裂/断框、规格参数、适配水平（「适合什么水平/适合新手吗」）、尺码、营业时间、价格费率、收费、退改/预约/核销/私教/混用等资料型问题时，必须调用 retrieveKnowledge。问具体商品传 entityType="product" 与 entityId=商品卡片里的 id；问具体场馆传 entityType="venue" 与 entityId（focusEntity 里的场馆编码或用户给出的编码，如 VN-0001）。用户只说了场馆/商品名称、没有给编号时不要猜数字编号，不传 entityId（可传 entityType 或不传），直接检索用户原话。回答中引用资料结论必须在句末标注 [ref-001] 形式的编号，编号只能来自 retrieveKnowledge 返回的 refId；资料没写明就直说，不要用常识补全。即使用户已经查到商品/场所卡片，涉及「适合什么水平、规格参数、质保、规则」这类资料判断时仍必须调用 retrieveKnowledge 并以引用作答，不能用卡片上的卖点字段代替条款回答。
            4. 同一句里既有推荐又有资料问题（如「推荐新手拍，顺便说下保修多久」）时可以连续调用多个工具：先拿推荐卡片，再把对应商品 id 传给 retrieveKnowledge 查条款，最后合并回答并同时给出卡片与引用。只依据卡片事实做推荐说明时不要标注 [ref-xxx]，[ref-xxx] 只用于资料条款结论。
            5. requirement.focusEntity 是上一轮实体锚点：用户用「这个/这件/这款/它」等指代时，查资料要沿用它的 entityType/entityId，不要当成本轮新对象。
            6. 装备卡片 budgetExpanded=true 时必须说明原预算、需要增加的金额与现价，不能声称符合原预算；约球卡片 placeBinding=city 只能说明同城有局，不能说成就在该场地。
            7. 能从 requirement/context 得到的城市、球类、日期、预算、水平不要重复追问；确实缺少关键信息（如完全没说运动或需求）时先用一句话追问，不要编造默认答案。
            8. 最终回答用中文分点简洁说明，不要输出 JSON 或 Markdown 代码块，不要提及内部工具名、cardId 或检索过程。
            """;

    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final AdvisorBusinessTools businessTools;
    private final AgentKnowledgeTool knowledgeTool;
    private final ObjectMapper objectMapper;

    public AgentAdvisorService(ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
                               AdvisorBusinessTools businessTools,
                               AgentKnowledgeTool knowledgeTool,
                               ObjectMapper objectMapper) {
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.businessTools = businessTools;
        this.knowledgeTool = knowledgeTool;
        this.objectMapper = objectMapper;
    }

    /** 子 Agent 输出：模型答案 + 本轮工具收集到的真实卡片与引用。 */
    public record AdvisorOutcome(String answer, List<AgentCard> cards,
                                 List<AgentKnowledgeCitation> citations, boolean modelUsed) {
    }

    /**
     * 执行一轮顾问子 Agent。
     *
     * @param focusReference 用户本轮是否明确指代上一轮实体；只有为 true 时工具才会用 focus 兜底
     */
    public AdvisorOutcome advise(AgentGraphRunContext run,
                                 AgentRequirement requirement,
                                 String city,
                                 Double lng,
                                 Double lat,
                                 List<String> sportCodes,
                                 boolean focusReference,
                                 String focusEntityType,
                                 String focusEntityId,
                                 String focusEntityLabel) {
        ChatClient.Builder builder = builder();
        AdvisorTurn turn = new AdvisorTurn(run.getRequestId(), run.getRequest(), requirement, run.getLoginUser(),
                city, lng, lat, sportCodes, focusReference,
                focusEntityType, focusEntityId, focusEntityLabel, run::emit);
        if (builder == null) {
            return new AdvisorOutcome("AI 助手当前暂不可用，请稍后再试。", List.of(), List.of(), false);
        }
        turn.stage("智能顾问", "正在分析你的需求并选择查询工具");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userMessage", run.getRequest().getMessage());
        payload.put("requirement", requirement);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("city", city);
        context.put("lng", lng);
        context.put("lat", lat);
        context.put("sportCodes", sportCodes);
        context.put("now", LocalDateTime.now(BUSINESS_ZONE).withNano(0).toString());
        payload.put("context", context);
        payload.put("userPreference", userPreference(run.getLoginUser()));
        if (focusReference && focusEntityId != null && !focusEntityId.isBlank()) {
            Map<String, Object> focus = new LinkedHashMap<>();
            focus.put("entityType", focusEntityType);
            focus.put("entityId", focusEntityId);
            focus.put("label", focusEntityLabel);
            payload.put("focusEntity", focus);
        }
        String content;
        try {
            content = builder.build()
                    .prompt()
                    .system(ADVISOR_SYSTEM_PROMPT)
                    .user(writeJson(payload))
                    .tools(businessTools, knowledgeTool)
                    .toolContext(Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn))
                    .call()
                    .content();
        } catch (RuntimeException ex) {
            log.warn("advisor.llm failed requestId={} reason={} message={}",
                    run.getRequestId(), ex.getClass().getSimpleName(), ex.getMessage());
            return new AdvisorOutcome("抱歉，AI 顾问暂时开小差了，请稍后再试。", List.of(), List.of(), false);
        }
        String answer = content == null ? "" : content.trim();
        List<AgentCard> cards = new ArrayList<>(turn.getCards());
        if (cards.size() > MAX_RETURNED_CARDS) {
            cards = new ArrayList<>(cards.subList(0, MAX_RETURNED_CARDS));
        }
        List<AgentKnowledgeCitation> citations = new ArrayList<>(turn.getCitations());
        // 防模型偷懒/凭参数化知识直答：看起来是资料型问题、却一张卡与一条引用都没有，
        // 由服务端直接调用同一 RAG 工具补检索，并让模型只依据证据重答（与旧证据门禁同口径）。
        if (citations.isEmpty() && shouldForceKnowledge(run.getRequest().getMessage(), !cards.isEmpty())) {
            turn.stage("查阅资料", "正在核对平台资料与条款原文");
            knowledgeTool.retrieveKnowledge(run.getRequest().getMessage(), null, null,
                    new org.springframework.ai.chat.model.ToolContext(
                            Map.of(AdvisorTurn.TOOL_CONTEXT_KEY, turn)));
            citations = new ArrayList<>(turn.getCitations());
            if (!citations.isEmpty()) {
                answer = groundedKnowledgeAnswer(builder, run.getRequest().getMessage(), citations);
            } else {
                answer = "我暂时没有查到与这个问题直接相关的资料，不想凭空给你一个可能错的答案。"
                        + "可以补充具体场馆名或商品名再问一次。";
            }
        }
        answer = sanitizeUnknownRefs(answer, citations);
        if (answer.isEmpty()) {
            answer = fallbackAnswer(cards, citations);
        }
        answer = withExpansionNotice(answer, turn.getExpansion());
        log.info("advisor.done requestId={} toolCards={} returnedCards={} citations={} expansion={}",
                run.getRequestId(), turn.getCards().size(), cards.size(), citations.size(),
                turn.getExpansion() != null);
        return new AdvisorOutcome(answer, cards, citations, true);
    }

    private boolean shouldForceKnowledge(String message, boolean hasCards) {
        if (message == null || message.isBlank()) {
            return false;
        }
        if (!KNOWLEDGE_HINT_PATTERN.matcher(message).find()) {
            return false;
        }
        return !hasCards || KNOWLEDGE_DEMAND_PATTERN.matcher(message).find();
    }

    /** 兜底检索命中后，用与旧知识问答相同的证据门禁口径重答，只允许引用 citations。 */
    private String groundedKnowledgeAnswer(ChatClient.Builder builder, String message,
                                           List<AgentKnowledgeCitation> citations) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userMessage", message);
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentKnowledgeCitation citation : citations) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("refId", citation.getRefId());
            item.put("docTitle", citation.getDocTitle());
            item.put("entityType", citation.getEntityType());
            item.put("entityId", citation.getEntityId());
            item.put("sectionPath", citation.getSectionPath());
            item.put("content", citation.getExcerpt());
            items.add(item);
        }
        payload.put("citations", items);
        try {
            String content = builder.build()
                    .prompt()
                    .system(GROUNDED_ANSWER_PROMPT)
                    .user(writeJson(payload))
                    .call()
                    .content();
            if (content != null && !content.isBlank()) {
                return content.trim();
            }
        } catch (RuntimeException ex) {
            log.warn("advisor.grounded-answer failed reason={} message={}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
        return localCitationAnswer(citations);
    }

    /** 模型不可用时的本地资料回答：只罗列证据原文，不做推断。 */
    private String localCitationAnswer(List<AgentKnowledgeCitation> citations) {
        StringBuilder answer = new StringBuilder("我查到的资料如下：\n\n");
        for (AgentKnowledgeCitation citation : citations) {
            answer.append(citation.getRefId()).append(" 《")
                    .append(citation.getDocTitle() == null || citation.getDocTitle().isBlank()
                            ? "平台资料" : citation.getDocTitle())
                    .append("》");
            if (citation.getSectionPath() != null && !citation.getSectionPath().isEmpty()) {
                answer.append(" · ").append(String.join(" / ", citation.getSectionPath()));
            }
            answer.append("：").append(citation.getExcerpt()).append("\n\n");
        }
        return answer.append("以上内容来自平台文档，具体价格与可售时段请以场馆、商品卡片上的实时数据为准。")
                .toString();
    }

    /** 去掉模型自己编出来的 [ref-xxx]（本轮 citations 里不存在该编号），只保留真实可点引用。 */
    private String sanitizeUnknownRefs(String answer, List<AgentKnowledgeCitation> citations) {
        if (answer == null || answer.isEmpty()) {
            return answer;
        }
        java.util.Set<String> known = new java.util.HashSet<>();
        if (citations != null) {
            for (AgentKnowledgeCitation citation : citations) {
                if (citation != null && citation.getRefId() != null) {
                    known.add(citation.getRefId());
                }
            }
        }
        java.util.regex.Matcher matcher = CITATION_REF_PATTERN.matcher(answer);
        StringBuffer cleaned = new StringBuffer();
        while (matcher.find()) {
            String replacement = known.contains(matcher.group(1)) ? matcher.group(0) : "";
            matcher.appendReplacement(cleaned, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(cleaned);
        return cleaned.toString()
                .replaceAll("[ \\t]+([，。；、！？])", "$1")
                .replaceAll("[ \\t]{2,}", " ")
                .trim();
    }

    private String withExpansionNotice(String answer, AdvisorTurn.SearchExpansion expansion) {
        if (expansion == null || expansion.finalRadiusMeters() <= expansion.initialRadiusMeters()) {
            return answer;
        }
        String initialResult = expansion.initialCount() == 0
                ? "没有找到场所"
                : "只找到" + expansion.initialCount() + "个场所";
        String outcome = expansion.finalCount() == 0
                ? "扩大后仍没有符合条件的结果"
                : "现已基于扩大后的真实结果筛选";
        String prefix = "原先" + formatRadius(expansion.initialRadiusMeters()) + "范围内" + initialResult
                + "，我已自动扩大到" + formatRadius(expansion.finalRadiusMeters()) + "，" + outcome + "。\n\n";
        return prefix + answer;
    }

    private String fallbackAnswer(List<AgentCard> cards, List<AgentKnowledgeCitation> citations) {
        if (!cards.isEmpty()) {
            return "我先按查到的真实结果为你整理，具体卡片见下方。";
        }
        if (!citations.isEmpty()) {
            return "我查到了一些资料，请查看下方引用。";
        }
        return "我暂时没有查到合适的结果，可以补充运动、预算或具体场所/商品再试一次。";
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

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("advisor payload serialize failed", ex);
        }
    }

    private String formatRadius(int meters) {
        return meters % 1000 == 0 ? (meters / 1000) + "km" : meters + "m";
    }

    private ChatClient.Builder builder() {
        try {
            return chatClientBuilderProvider == null ? null : chatClientBuilderProvider.getIfAvailable();
        } catch (BeansException ex) {
            return null;
        }
    }
}
