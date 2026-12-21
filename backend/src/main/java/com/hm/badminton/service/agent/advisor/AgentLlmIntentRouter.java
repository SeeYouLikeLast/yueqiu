package com.hm.badminton.service.agent.advisor;

import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 路由层的模型兜底：只在规则没有把握判断消息是否属于业务时调用。
 *
 * <p>与安心保「每条消息都让模型判意图」不同：这里人工、寒暄和带业务信号的消息仍由
 * {@code AgentIntentRouter} 的确定性规则直接判定（可单测、零成本），只有既不是人工/寒暄、
 * 又没有任何业务信号的模糊消息才让模型在 advisor / chitchat / human 三者中选一个。
 * 模型失败或输出无法解析时返回 null，调用方保守落到 advisor（子 Agent 会自行追问）。</p>
 */
@Component
public class AgentLlmIntentRouter {

    private static final Logger log = LoggerFactory.getLogger(AgentLlmIntentRouter.class);

    private static final String SYSTEM_PROMPT = """
            你是「约个球」运动平台的意图分流器。根据用户本轮消息判断应交给哪条路径，只能返回 JSON，不要输出其他内容：
            {"intent":"advisor|chitchat|human","reason":"一句话理由"}
            - advisor：与运动场馆、约球活动、运动装备、商品/场馆资料、价格规则相关的业务咨询或请求
            - human：投诉、纠纷、举报、维权或明确要求人工客服
            - chitchat：与业务无关的闲聊、寒暄、情绪表达或无法归入业务的消息
            判断口径保守：只要可能涉及找场地、约球、装备、运动资料或平台规则，一律选 advisor。
            """;

    /** 解析模型返回的 JSON 中的 intent 字段（模型偶尔带 markdown 代码块，正则更宽容）。 */
    private static final Pattern INTENT_PATTERN = Pattern.compile("\"intent\"\\s*:\\s*\"([A-Za-z_]+)\"");

    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;

    public AgentLlmIntentRouter(ObjectProvider<ChatClient.Builder> chatClientBuilderProvider) {
        this.chatClientBuilderProvider = chatClientBuilderProvider;
    }

    /**
     * @return advisor / chitchat / human；模型不可用或解析失败返回 null
     */
    public AgentRouteIntent classify(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        ChatClient.Builder builder = builder();
        if (builder == null) {
            return null;
        }
        try {
            String content = builder.build()
                    .prompt()
                    .system(SYSTEM_PROMPT)
                    .user(message.trim())
                    .call()
                    .content();
            AgentRouteIntent intent = parse(content);
            if (intent != null) {
                log.info("agent.route.llm intent={} message={}", intent.code(), abbreviate(message));
            }
            return intent;
        } catch (RuntimeException ex) {
            log.warn("agent.route.llm failed message={} reason={} error={}",
                    abbreviate(message), ex.getClass().getSimpleName(), ex.getMessage());
            return null;
        }
    }

    /** 把模型文本解析成三路意图；adv/rag/recommend 这类同义输出也归到 advisor。 */
    public static AgentRouteIntent parse(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        Matcher matcher = INTENT_PATTERN.matcher(content);
        if (!matcher.find()) {
            return null;
        }
        String value = matcher.group(1).toLowerCase(Locale.ROOT);
        return switch (value) {
            case "advisor", "adviser", "recommend", "recommendation", "rag", "rag_qa", "knowledge", "business" ->
                    AgentRouteIntent.ADVISOR;
            case "chitchat", "chat", "smalltalk" -> AgentRouteIntent.CHITCHAT;
            case "human", "handoff", "human_handoff" -> AgentRouteIntent.HUMAN;
            default -> null;
        };
    }

    private ChatClient.Builder builder() {
        try {
            return chatClientBuilderProvider == null ? null : chatClientBuilderProvider.getIfAvailable();
        } catch (BeansException ex) {
            return null;
        }
    }

    private String abbreviate(String value) {
        return value == null || value.length() <= 40 ? value : value.substring(0, 40) + "…";
    }
}
