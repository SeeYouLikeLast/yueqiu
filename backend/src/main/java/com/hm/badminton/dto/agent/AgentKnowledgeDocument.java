package com.hm.badminton.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识文档全文预览。
 *
 * <p>由 PG 父块按 {@code chunk_no} 顺序拼出整份文档，供前端「查看原文」弹层展示。
 * 引用条目只带章节路径与摘录，不带全文；打开弹层时按文档编码（引用里的
 * {@code entityId}，如 {@code EQ-0001}）再取一次，避免每轮对话的响应体携带整份文档。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentKnowledgeDocument {

    /** 文档编码：与引用条目 entityId 同源（EQ-0001 / VN-0001 / AF-01 / KB-GEN-001）。 */
    private String docCode;
    private String title;
    /** 与引用条目 docType 一致：product / venue / global。 */
    private String docType;
    private String sourceFile;
    private List<Section> sections = new ArrayList<>();

    /** 文档的一节（一个父块）。sectionPath 与引用条目的 sectionPath 逐项一致，定位靠它。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Section {
        private int chunkNo;
        private String clauseName;
        private List<String> sectionPath;
        private String content;
    }
}
