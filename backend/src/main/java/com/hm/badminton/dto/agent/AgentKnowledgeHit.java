package com.hm.badminton.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条知识检索命中（子块粒度，已带实体与章节信息）。
 *
 * <p>只承载「证据」本身，不承载业务事实：价格、库存、可售时段仍然只来自 MySQL 工具。
 * 检索实现由后续的 Milvus + PG 侧提供，本 DTO 是图与检索之间的稳定契约。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentKnowledgeHit {
    /** venue / product / activity / faq，与语料的 entity_type 对齐。 */
    private String entityType;
    /** 业务实体编号，例如 VN-001、EQ-003；跨实体通用文档可为空。 */
    private String entityId;
    private String docTitle;
    private String docType;
    private List<String> sectionPath = new ArrayList<>();
    private String content;
    /** 融合/精排后的相关性，0~1。 */
    private double score;
    private String sourceFile;
    private Integer pageNo;
}
