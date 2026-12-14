package com.hm.badminton.service.agent.impl;

import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.rag.KnowledgeRetriever;
import com.hm.badminton.service.agent.IAgentKnowledgeRetriever;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识检索接缝的唯一实现，只做「边界防护 + 委托」。
 *
 * <p>为什么保留这一层而不直接把 {@link KnowledgeRetriever} 实现成接口：
 * 接缝是图与检索之间的稳定契约，检索内部怎么演进（换向量库、换精排）都不应该改到图的依赖；
 * 同时「异常绝不外抛」这条铁律必须钉在契约边界上——任何一层漏出的异常都会让整轮对话变成
 * 「服务异常」，而不是「我没查到」。</p>
 *
 * <p>{@code knowledge-rag-enabled=false} 时不注册该 Bean，图侧 ObjectProvider 取不到，
 * 自动走证据门禁降级（见 AgentServiceImpl#retrieveKnowledge），回退成本就是一行配置。</p>
 */
@Component
@ConditionalOnProperty(prefix = "hm.agent", name = "knowledge-rag-enabled",
        havingValue = "true", matchIfMissing = true)
public class AgentKnowledgeRetriever implements IAgentKnowledgeRetriever {

    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeRetriever.class);

    private final KnowledgeRetriever delegate;

    public AgentKnowledgeRetriever(KnowledgeRetriever delegate) {
        this.delegate = delegate;
    }

    @Override
    public List<AgentKnowledgeHit> retrieve(String query, String entityType, String entityId, int topK) {
        try {
            List<AgentKnowledgeHit> hits = delegate.retrieve(query, entityType, entityId, topK);
            return hits == null ? List.of() : hits;
        } catch (Exception ex) {
            // 契约要求：异常在接缝内消化，返回空列表由图的证据门禁决定怎么回答。
            log.warn("agent.knowledge.retrieve failed query={} reason={} message={}",
                    abbreviate(query), ex.getClass().getSimpleName(), ex.getMessage());
            return List.of();
        }
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 40 ? value : value.substring(0, 40) + "…";
    }
}
