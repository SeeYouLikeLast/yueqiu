package com.hm.badminton.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 实体解析：把「图侧传来的 entityId / 问题里写到的文档编码」翻译成 Milvus 能直接过滤的条件。
 *
 * <p>线上没有人手工指定实体，实体来源只有三处，优先级从高到低：</p>
 * <ol>
 *   <li>入参 {@code entityId}（跨轮焦点，最可靠）；</li>
 *   <li>query 里显式出现的文档编码（{@code EQ-0003} / {@code VN-0003} / {@code AF-02} / {@code KB-GEN-001}）；</li>
 *   <li>{@code entityType}（场馆名模糊匹配<b>不</b>强行下推——8 个馆都叫「通勤馆/训练中心」，
 *       按名字过滤会误锁实体，这种交给向量召回 + 精排）。</li>
 * </ol>
 *
 * <p>关键坑：Milvus 的 {@code entity_id} 存的是数据库数值主键（{@code 3}、{@code 13}、{@code 26}），
 * 通用文档是 {@code GLOBAL}，<b>不是</b>业务编码。编码→主键的唯一权威来源是 PG
 * {@code rag_documents}，所以这里必须回查一次；查不到时退化为按编码前缀推类型，
 * 只保留 entity_type 过滤，绝不去猜数值（场馆编码与主键不是顺序对应：VN-0003 对应 13）。</p>
 */
@Component
public class KnowledgeEntityResolver {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeEntityResolver.class);

    /** 现行语料只有这四类编码；不放宽到任意字母数字，避免把「EQ 系列」这种口语当成实体。 */
    private static final Pattern DOC_CODE =
            Pattern.compile("(EQ-\\d{4}|VN-\\d{4}|AF-\\d{2}|KB-GEN-\\d{3})");
    private static final Pattern NUMERIC_ID = Pattern.compile("^\\d{1,9}$");
    /** 一个问题里最多带几个实体编码，超出只取前几个，防止 expr 过长。 */
    private static final int MAX_CODES = 4;

    private final ParentChunkRepository repository;

    public KnowledgeEntityResolver(ParentChunkRepository repository) {
        this.repository = repository;
    }

    /**
     * @param query      已改写的检索语句
     * @param entityType 图侧聚焦实体类型，可为空
     * @param entityId   图侧聚焦实体 id，可为空
     */
    public KnowledgeEntityScope resolve(String query, String entityType, String entityId) {
        String type = KnowledgeEntityScope.normalizeEntityType(entityType);
        String id = entityId == null ? "" : entityId.trim();

        if (!id.isEmpty()) {
            return resolveFromEntityId(id, type, query);
        }
        return resolveFromCodes(extractDocCodes(query), type);
    }

    /** 从问题文本里抽文档编码，保留出现顺序并去重，便于单测直接断言。 */
    public List<String> extractDocCodes(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        // 编码可能被用户写成小写，统一大写后匹配；Milvus/PG 里都是大写。
        String text = query.toUpperCase(Locale.ROOT);
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        Matcher matcher = DOC_CODE.matcher(text);
        while (matcher.find() && codes.size() < MAX_CODES) {
            codes.add(matcher.group(1));
        }
        return new ArrayList<>(codes);
    }

    private KnowledgeEntityScope resolveFromEntityId(String id, String type, String query) {
        String upper = id.toUpperCase(Locale.ROOT);
        if (DOC_CODE.matcher(upper).matches()) {
            return resolveFromCodes(List.of(upper), type);
        }
        if (NUMERIC_ID.matcher(id).matches()) {
            // 数值主键跨类型会撞号（equipment.id=1 是 EQ-0001，venue.id=1 是 VN-0001），
            // 没有类型就不敢下推，交给向量召回，避免把场馆条款塞进商品答案。
            if (type == null) {
                log.debug("knowledge.entity numeric id without type, skip filter id={}", id);
                return KnowledgeEntityScope.empty();
            }
            return new KnowledgeEntityScope(type, List.of(id));
        }
        // 场所卡片传的是高德 POI id（B0FF…），语料里没有这份映射，只能按类型收敛。
        if (type == null) {
            return KnowledgeEntityScope.empty();
        }
        // 焦点实体是场所但问题里写了商品编码时，编码比 POI id 更能定位文档。
        List<String> codes = extractDocCodes(query);
        if (!codes.isEmpty()) {
            return resolveFromCodes(codes, type);
        }
        return new KnowledgeEntityScope(type, List.of());
    }

    private KnowledgeEntityScope resolveFromCodes(List<String> codes, String type) {
        if (codes.isEmpty()) {
            return type == null ? KnowledgeEntityScope.empty() : new KnowledgeEntityScope(type, List.of());
        }
        Map<String, ParentChunkRepository.DocumentRef> resolved = repository.findDocuments(codes);
        List<String> ids = new ArrayList<>();
        String resolvedType = null;
        boolean typeConflict = false;
        for (String code : codes) {
            ParentChunkRepository.DocumentRef ref = resolved.get(code);
            if (ref == null || ref.dbEntityId() == null || ref.dbEntityId().isBlank()) {
                continue;
            }
            ids.add(ref.dbEntityId().trim());
            String candidate = KnowledgeEntityScope.normalizeEntityType(ref.entityType());
            if (candidate != null) {
                if (resolvedType == null) {
                    resolvedType = candidate;
                } else if (!resolvedType.equals(candidate)) {
                    // 跨类型多编码（例如同时问商品和场馆）：类型条件会误杀，只保留 id 条件。
                    typeConflict = true;
                }
            }
        }
        String finalType = typeConflict ? null : (resolvedType != null ? resolvedType : type);
        if (ids.isEmpty()) {
            // PG 没解析出来（语料被重建或编码写错）：退化为按前缀推类型，不做数值猜测。
            String fallbackType = finalType != null ? finalType : typeByPrefix(codes.get(0));
            return fallbackType == null
                    ? KnowledgeEntityScope.empty()
                    : new KnowledgeEntityScope(fallbackType, List.of());
        }
        return new KnowledgeEntityScope(finalType, ids);
    }

    private String typeByPrefix(String code) {
        if (code.startsWith("EQ-")) {
            return "product";
        }
        if (code.startsWith("VN-")) {
            return "venue";
        }
        if (code.startsWith("AF-") || code.startsWith("KB-GEN-")) {
            return "GLOBAL";
        }
        return null;
    }
}
