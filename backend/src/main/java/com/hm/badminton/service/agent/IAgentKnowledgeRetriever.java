package com.hm.badminton.service.agent;

import com.hm.badminton.dto.agent.AgentKnowledgeHit;

import java.util.List;

/**
 * 知识检索接缝。
 *
 * <p>图只依赖这个接口，不关心底层是 Milvus + PG 父子块，还是阶段性的本地实现。
 * 实现缺失时（Bean 不存在）图会走证据门禁的降级路径，而不是抛异常中断整轮对话。</p>
 */
public interface IAgentKnowledgeRetriever {

    /**
     * @param query      改写后的检索语句
     * @param entityType 聚焦实体类型，可为空（跨实体检索）
     * @param entityId   聚焦实体编号，可为空
     * @param topK       父块条数上限
     */
    List<AgentKnowledgeHit> retrieve(String query, String entityType, String entityId, int topK);
}
