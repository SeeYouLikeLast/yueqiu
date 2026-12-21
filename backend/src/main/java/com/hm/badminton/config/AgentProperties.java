package com.hm.badminton.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hm.agent")
public class AgentProperties {
    private boolean enabled = true;
    private int memoryTtlMinutes = 60;
    private int rateLimitPerMinute = 10;
    private int toolTimeoutSeconds = 5;
    private int toolThreads = 6;
    private int anonymousHistoryTtlDays = 7;
    private int anonymousMaxConversations = 30;
    private int anonymousMaxMessagesPerConversation = 100;
    private boolean ragEnabled = true;
    private boolean ragEmbeddingEnabled = true;
    private int ragCandidateLimit = 48;
    private int ragTopK = 3;
    private int ragEmbeddingCacheDays = 7;
    /** 知识问答链路。检索器 Bean 缺失时即使为 true 也会降级，不会中断对话。 */
    private boolean knowledgeRagEnabled = true;
    private int knowledgeTopK = 5;
    /** 证据门禁阈值：最高分低于该值视为「没有查到」，不允许模型自由发挥。 */
    private double knowledgeMinScore = 0.35d;
    /** Use the model only when deterministic rules report a complex or ambiguous message. */
    private boolean requirementModelExtractionEnabled = true;
    private int requirementModelMinLength = 24;
    private double requirementModelMinConfidence = 0.55d;
    /**
     * 路由 → 子 Agent → 模型选工具（含 RAG 工具）的新范式开关。
     * 关闭时回退旧的确定性四路图（CHITCHAT / RAG_QA / HUMAN / RECOMMEND）。
     */
    private boolean advisorEnabled = true;
}
