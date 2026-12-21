package com.hm.badminton.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 回答中可追溯的引用条目。
 *
 * <p>refId 形如 {@code ref-001}，模型只能引用这里出现过的编号；
 * 前端据此渲染「出处」卡片，缺少 refId 的文本一律视为无依据内容。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentKnowledgeCitation {
    private String refId;
    private String entityType;
    private String entityId;
    private String docTitle;
    private String docType;
    private List<String> sectionPath;
    private String excerpt;
    private double score;
    private String sourceFile;
    private Integer pageNo;
}
