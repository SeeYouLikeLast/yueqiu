package com.hm.badminton.service.agent.impl;

import com.hm.badminton.common.BusinessException;
import com.hm.badminton.dto.agent.AgentKnowledgeDocument;
import com.hm.badminton.rag.ParentChunkRepository;
import com.hm.badminton.service.agent.IAgentKnowledgeDocumentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 知识文档全文读取实现：把 PG 父块按原文顺序组装成可预览的文档。
 *
 * <p>为什么不直接存一份全文缓存：语料重建（TASK-006 替换真实资料）会整表替换文档，
 * 按文档编码每次回查 PG 永远读的是当前生效版本，不会把旧内容展示在预览里。单份文档
 * 至多几十个父块，一次主键索引查询的开销可以忽略。</p>
 */
@Service
public class AgentKnowledgeDocumentService implements IAgentKnowledgeDocumentService {

    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeDocumentService.class);

    /** 现行语料编码形态（EQ-0001 / VN-0001 / AF-01 / KB-GEN-001）；放宽为通用安全字符集并限长。 */
    private static final Pattern DOC_CODE_PATTERN = Pattern.compile("[A-Z0-9][A-Z0-9_-]{1,39}");

    private final ParentChunkRepository repository;

    public AgentKnowledgeDocumentService(ParentChunkRepository repository) {
        this.repository = repository;
    }

    @Override
    public AgentKnowledgeDocument getDocument(String docCode) {
        String code = docCode == null ? "" : docCode.trim().toUpperCase(Locale.ROOT);
        if (!DOC_CODE_PATTERN.matcher(code).matches()) {
            throw new BusinessException(400, "文档编码不正确");
        }
        ParentChunkRepository.DocumentContent content;
        try {
            content = repository.findDocument(code);
        } catch (RuntimeException ex) {
            // PG 不可达时给用户可重试的提示，不把连接串/堆栈暴露到接口上。
            log.warn("knowledge.document read failed docCode={} reason={} message={}",
                    code, ex.getClass().getSimpleName(), ex.getMessage());
            throw new BusinessException(503, "资料服务暂时不可用，请稍后重试");
        }
        if (content == null) {
            throw new BusinessException(404, "未找到这份资料");
        }
        AgentKnowledgeDocument document = new AgentKnowledgeDocument();
        document.setDocCode(content.docCode());
        document.setTitle(content.title());
        document.setDocType(normalizeDocType(content.entityType()));
        document.setSourceFile(content.sourceFile());
        document.setSections(content.sections().stream()
                .map(section -> new AgentKnowledgeDocument.Section(
                        section.chunkNo(), section.clauseName(), section.sectionPath(), section.content()))
                .toList());
        log.info("knowledge.document docCode={} sections={} chars={}",
                document.getDocCode(), document.getSections().size(),
                document.getSections().stream().mapToInt(section -> section.getContent() == null ? 0 : section.getContent().length()).sum());
        return document;
    }

    /** 与检索结果 docType 保持同一口径：product / venue / global。 */
    private String normalizeDocType(String entityType) {
        if (entityType == null || entityType.isBlank()) {
            return "global";
        }
        return entityType.trim().toLowerCase(Locale.ROOT);
    }
}
