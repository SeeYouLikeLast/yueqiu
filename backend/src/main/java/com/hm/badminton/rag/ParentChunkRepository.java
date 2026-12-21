package com.hm.badminton.rag;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * PG 父块回查（只读）。
 *
 * <p>为什么不用 JPA / MyBatis：这里只有两条固定 SQL，且 PG 与业务主库 MySQL 是两个独立数据源，
 * 用 MyBatis 会把两套 Mapper 扫描混在一起。</p>
 *
 * <p>为什么按需建连、不注册成 DataSource Bean：项目主数据源是 Spring Boot 自动配置的 MySQL
 * HikariDataSource（{@code @ConditionalOnMissingBean(DataSource.class)}）。一旦多暴露一个
 * DataSource Bean，自动配置会整体退让，MySQL 侧直接坏掉。所以这里用非池化的
 * DriverManagerDataSource 自建 JdbcTemplate，单轮对话只有「解析实体 + 回查父块」两次查询，
 * 连接开销可以忽略，PG 挂掉时也只在 connectTimeout 内失败一次。</p>
 */
@Component
public class ParentChunkRepository {

    private static final Logger log = LoggerFactory.getLogger(ParentChunkRepository.class);

    private final KnowledgeProperties properties;
    private volatile JdbcTemplate jdbcTemplate;

    public ParentChunkRepository(KnowledgeProperties properties) {
        this.properties = properties;
    }

    /** 父块 + 所属文档的合并视图：一次 join 拿全，避免逐条回表。 */
    public record ParentChunk(String parentId,
                              String clauseName,
                              List<String> sectionPath,
                              String content,
                              String docCode,
                              String docTitle,
                              String entityType,
                              String dbEntityId,
                              String sourcePath) {
    }

    /** 文档编码 → 文档元数据，用于把业务编码解析成 Milvus 侧的 entity_id。 */
    public record DocumentRef(String docCode, String entityType, String dbEntityId) {
    }

    /** 全文预览用的一节（父块）：chunk_no 升序即原文顺序。 */
    public record DocumentSection(int chunkNo, String clauseName, List<String> sectionPath, String content) {
    }

    /** 一份文档的元数据 + 全部节，供「查看原文」弹层按原文顺序渲染。 */
    public record DocumentContent(String docCode, String title, String entityType,
                                  String sourceFile, List<DocumentSection> sections) {
    }

    /**
     * 按文档编码读取整份文档（元数据 + 按 chunk_no 排序的全部父块）。
     *
     * <p>父块就是按章节切出的完整正文，拼起来即整份文档；语料重建后 parent_id 会变，
     * 但 chunk_no / section_path 保持原文顺序，所以前端定位引用只依赖章节路径，不依赖内部 id。</p>
     */
    public DocumentContent findDocument(String docCode) {
        if (docCode == null || docCode.isBlank()) {
            return null;
        }
        String code = docCode.trim();
        List<DocumentContent> headers = template().query(
                "select doc_id, title, entity_type, source_path from rag_documents where doc_id = ?",
                (rs, rowNum) -> new DocumentContent(
                        rs.getString("doc_id"),
                        rs.getString("title"),
                        rs.getString("entity_type"),
                        rs.getString("source_path"),
                        List.of()),
                code);
        if (headers.isEmpty()) {
            return null;
        }
        DocumentContent header = headers.getFirst();
        List<DocumentSection> sections = template().query(
                "select p.chunk_no, p.clause_name, p.section_path, p.content"
                        + " from parent_chunks p join rag_documents d on d.id = p.document_id"
                        + " where d.doc_id = ? order by p.chunk_no",
                (rs, rowNum) -> new DocumentSection(
                        rs.getInt("chunk_no"),
                        rs.getString("clause_name"),
                        readTextArray(rs, "section_path"),
                        rs.getString("content")),
                code);
        return new DocumentContent(header.docCode(), header.title(), header.entityType(),
                header.sourceFile(), sections);
    }

    /** 按 parent_id 批量回查父块；查不到的 id 不会出现在返回 Map 里（已被清理的旧子块）。 */
    public Map<String, ParentChunk> findParents(Collection<String> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(parentIds));
        String placeholders = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
        String sql = "select p.id::text as parent_id, p.clause_name, p.section_path, p.content,"
                + " d.doc_id, d.title, d.entity_type, d.entity_id, d.source_path"
                + " from parent_chunks p join rag_documents d on d.id = p.document_id"
                + " where p.id::text in (" + placeholders + ")";
        Map<String, ParentChunk> result = new HashMap<>();
        template().query(sql, rs -> {
            ParentChunk chunk = new ParentChunk(
                    rs.getString("parent_id"),
                    rs.getString("clause_name"),
                    readTextArray(rs, "section_path"),
                    rs.getString("content"),
                    rs.getString("doc_id"),
                    rs.getString("title"),
                    rs.getString("entity_type"),
                    rs.getString("entity_id"),
                    rs.getString("source_path"));
            result.put(chunk.parentId(), chunk);
        }, ids.toArray());
        return result;
    }

    /** 按文档编码（EQ-0003 / VN-0003 / AF-02 …）批量解析实体，供实体过滤下推使用。 */
    public Map<String, DocumentRef> findDocuments(Collection<String> docCodes) {
        if (docCodes == null || docCodes.isEmpty()) {
            return Map.of();
        }
        List<String> codes = new ArrayList<>(new LinkedHashSet<>(docCodes));
        String placeholders = String.join(", ", java.util.Collections.nCopies(codes.size(), "?"));
        String sql = "select doc_id, entity_type, entity_id from rag_documents"
                + " where doc_id in (" + placeholders + ")";
        Map<String, DocumentRef> result = new HashMap<>();
        template().query(sql, rs -> {
            DocumentRef ref = new DocumentRef(
                    rs.getString("doc_id"), rs.getString("entity_type"), rs.getString("entity_id"));
            result.put(ref.docCode(), ref);
        }, codes.toArray());
        return result;
    }

    @PreDestroy
    public void close() {
        jdbcTemplate = null;
    }

    private JdbcTemplate template() {
        JdbcTemplate current = jdbcTemplate;
        if (current == null) {
            synchronized (this) {
                current = jdbcTemplate;
                if (current == null) {
                    current = createTemplate();
                    jdbcTemplate = current;
                }
            }
        }
        return current;
    }

    private JdbcTemplate createTemplate() {
        KnowledgeProperties.Pg pg = properties.getPg();
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(withTimeoutParams(pg));
        dataSource.setUsername(pg.getUsername());
        dataSource.setPassword(pg.getPassword());
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setQueryTimeout(Math.max(1, pg.getQueryTimeoutSeconds()));
        log.info("knowledge.pg initialized url={} queryTimeout={}s",
                maskUrl(pg.getUrl()), pg.getQueryTimeoutSeconds());
        return template;
    }

    /** 连接与读超时必须显式给，否则 PG 不可达时会挂满驱动默认值，拖垮图侧 5s 预算。 */
    private String withTimeoutParams(KnowledgeProperties.Pg pg) {
        String url = pg.getUrl();
        String separator = url.contains("?") ? "&" : "?";
        StringBuilder builder = new StringBuilder(url);
        if (!url.contains("connectTimeout")) {
            builder.append(separator).append("connectTimeout=")
                    .append(Math.max(1, pg.getConnectTimeoutSeconds()));
            separator = "&";
        }
        if (!url.contains("socketTimeout")) {
            builder.append(separator).append("socketTimeout=")
                    .append(Math.max(1, pg.getQueryTimeoutSeconds()) * 1000);
        }
        return builder.toString();
    }

    private String maskUrl(String url) {
        int index = url.indexOf('?');
        return index < 0 ? url : url.substring(0, index);
    }

    private List<String> readTextArray(ResultSet rs, String column) throws SQLException {
        Array array = rs.getArray(column);
        if (array == null) {
            return List.of();
        }
        Object raw = array.getArray();
        if (raw instanceof String[] values) {
            return List.of(values);
        }
        if (raw instanceof Object[] values) {
            List<String> list = new ArrayList<>(values.length);
            for (Object value : values) {
                if (value != null) {
                    list.add(String.valueOf(value));
                }
            }
            return list;
        }
        return List.of();
    }
}
