package com.hm.badminton.rag;

import java.util.ArrayList;
import java.util.List;

/**
 * 检索时要下推到向量库的实体范围。
 *
 * <p>为什么必须下推而不是召回后再过滤：18 份商品条款书结构完全同构，问答措辞几乎逐字相同，
 * 「新手拍能拉多少磅」这类问题纯语义分不开羽毛球拍与网球拍，召回后再过滤会把正确答案挤出
 * Top-K。所以实体条件必须以 expr 的形式进 Milvus。</p>
 *
 * <p>{@code entityIds} 里放的是 Milvus 侧的 {@code entity_id} 值（数据库数值主键的字符串，
 * 通用文档为 {@code GLOBAL}），不是业务编码；业务编码到数值主键的解析在
 * {@link KnowledgeEntityResolver} 里通过 PG 完成。</p>
 */
public record KnowledgeEntityScope(String entityType, List<String> entityIds) {

    /** 通用文档共用 entity_id=GLOBAL，按它过滤没有区分度，只能退化到 entity_type。 */
    private static final String GLOBAL_ID = "GLOBAL";
    private static final String GLOBAL_TYPE = "GLOBAL";

    public KnowledgeEntityScope {
        entityIds = entityIds == null ? List.of() : List.copyOf(entityIds);
    }

    public static KnowledgeEntityScope empty() {
        return new KnowledgeEntityScope(null, List.of());
    }

    /** 是否有任何可下推的条件；没有就做跨实体检索。 */
    public boolean isEmpty() {
        return blank(entityType) && effectiveIds().isEmpty();
    }

    /**
     * 拼 Milvus 标量过滤表达式，无条件时返回空串（调用方据此省略 filter 字段）。
     *
     * <p>entity_id 过滤必须有区分度才有意义：GLOBAL 是所有通用文档共用的值，
     * 加上它会误伤同批的另外两份通用文档，所以只保留 entity_type 条件。</p>
     */
    public String toMilvusExpr() {
        List<String> parts = new ArrayList<>();
        List<String> ids = effectiveIds();
        if (ids.size() == 1) {
            parts.add("entity_id == \"" + escape(ids.get(0)) + "\"");
        } else if (ids.size() > 1) {
            List<String> quoted = new ArrayList<>(ids.size());
            for (String id : ids) {
                quoted.add("\"" + escape(id) + "\"");
            }
            parts.add("entity_id in [" + String.join(", ", quoted) + "]");
        }
        if (!blank(entityType)) {
            parts.add("entity_type == \"" + escape(entityType) + "\"");
        }
        return String.join(" and ", parts);
    }

    /** 实际参与过滤的 id：去掉 GLOBAL 这种无区分度的共用值。 */
    public List<String> effectiveIds() {
        if (entityIds.isEmpty()) {
            return List.of();
        }
        if (entityIds.size() == 1 && GLOBAL_ID.equalsIgnoreCase(entityIds.get(0))) {
            return List.of();
        }
        List<String> result = new ArrayList<>(entityIds.size());
        for (String id : entityIds) {
            if (!blank(id) && !GLOBAL_ID.equalsIgnoreCase(id)) {
                result.add(id);
            }
        }
        return result;
    }

    /** 把 PG 里的大写 GLOBAL 与 Milvus 里的小写 product/venue 统一成 Milvus 实际存储值。 */
    public static String normalizeEntityType(String entityType) {
        if (blank(entityType)) {
            return null;
        }
        String value = entityType.trim();
        return GLOBAL_TYPE.equalsIgnoreCase(value) ? GLOBAL_TYPE : value.toLowerCase();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
