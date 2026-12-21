package com.hm.badminton.service.agent;

import com.hm.badminton.dto.agent.AgentKnowledgeDocument;

/**
 * 知识文档全文读取：供前端点击引用后打开文档预览并定位原文。
 *
 * <p>只读，不参与对话链路；与 {@link IAgentKnowledgeRetriever} 分开是为了不改动
 * 既有检索接缝的签名，也不让预览失败影响任何一轮问答。</p>
 */
public interface IAgentKnowledgeDocumentService {

    /**
     * @param docCode 文档编码（EQ-0001 / VN-0001 / AF-01 / KB-GEN-001）
     * @return 全文（元数据 + 按原文顺序排列的全部节）
     */
    AgentKnowledgeDocument getDocument(String docCode);
}
