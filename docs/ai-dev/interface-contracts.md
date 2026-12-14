# 公共接口与数据结构约定

> **本文件是并行开发的契约源。** 任何会话不得擅自修改这里的签名或字段语义；
> 若必须改，先在交付记录提出建议，由主控 Agent 统一变更并通知所有并行会话。

## 一、知识检索接缝（本次并行开发的核心契约）

`com.hm.badminton.service.agent.IAgentKnowledgeRetriever`

```java
List<AgentKnowledgeHit> retrieve(String query, String entityType, String entityId, int topK);
```

| 参数 | 语义 | 空值处理 |
|---|---|---|
| `query` | 已改写的检索语句（原话 + 焦点实体名） | 由调用方保证非空 |
| `entityType` | `venue` / `product` / `activity` / `faq` | `null` = 跨实体检索 |
| `entityId` | 业务编号，如 `VN-001`、`EQ-003` | `null` = 不过滤 |
| `topK` | 父块条数上限，代码内已夹在 1~10 | — |

**实现方必须遵守**：

1. 实现为 Spring `@Component` 且标 `@ConditionalOnProperty(prefix="hm.agent", name="knowledge-rag-enabled", havingValue="true", matchIfMissing=true)` —— 这样配置关闭时 Bean 不存在，图自动走降级。
2. 异常必须内部消化并返回空列表（不要抛给图）；慢查询自己设超时，图侧也有一层超时兜底。
3. `entityId` 非空时**必须**下推到向量库标量过滤，不允许「先全量召回再内存过滤」—— 14 条验收已证明不加过滤会有同构干扰（新手拍→网球拍、球鞋→足球鞋）。
4. 返回的 `AgentKnowledgeHit.score` 写融合+精排后的 0~1 值，图侧用 `knowledge-min-score`（默认 0.35）做证据门禁。

## 二、检索结果 DTO

`AgentKnowledgeHit`（子块粒度，已带实体与章节信息）

| 字段 | 类型 | 说明 |
|---|---|---|
| `entityType` | String | 与语料 `entity_type` 对齐 |
| `entityId` | String | `VN-001` / `EQ-003`；通用文档可空 |
| `docTitle` | String | 文档标题 |
| `docType` | String | `product` / `venue` / `global` |
| `sectionPath` | List\<String\> | 章节路径，逐级 |
| `content` | String | 子块正文（已带「[文档标题｜编码] 章节标题」前缀） |
| `score` | double | 0~1 |
| `sourceFile` | String | PDF 文件名，用于回溯原文 |
| `pageNo` | Integer | 页码，可为空 |

`AgentKnowledgeCitation`（对外引用，`refId` 形如 `ref-001`）

字段 = hit 的 `entityType/entityId/docTitle/docType/sectionPath/score/sourceFile/pageNo`
+ `refId` + `excerpt`（截断后的证据摘录）。

## 三、图状态键（`AgentGraphState`）

新增键，**只增不改**：

```
INTENT, FOCUS_ENTITY_TYPE/ID/LABEL,
RAG_QUERY, CITATIONS, RAG_HIT_COUNT, RAG_DEGRADED
```

既有键保持原语义：`PLACE_CARDS` / `VENUE_PRODUCT_CARDS` / `ACTIVITY_CARDS` /
`EQUIPMENT_CARDS` / `CANDIDATE_COUNT` / `RAG_EVIDENCE_COUNT` / `SCORED_COUNT` /
`SELECTED_COUNT` / `RESPONSE`。

## 四、跨轮焦点字段（`AgentRequirement`）

```java
private String focusEntityType;   // venue / product / activity
private String focusEntityId;
private String focusEntityLabel;  // 实体可读名，检索时拼进 query
```

- 随需求 JSON 一起落 Redis + MySQL，`AgentRequirementService.copy` 已纳入复制
- 写入：`persistAnswer` 按「场所 > 场馆团购 > 装备 > 约球」取第一张卡片的锚点
- 读取：**仅当本轮出现指代**（这个/那个/这家/刚才说的）才用于检索过滤

## 五、HTTP 响应契约（`AgentChatResponse`）

新增：

```java
private List<AgentKnowledgeCitation> citations = new ArrayList<>();
```

SSE 新增事件 `citations`（payload 即上述列表）。前端旧分支会忽略未知事件，
所以后端先上线是安全的；但 `done` 事件的结构**不得变动**。

## 六、数据层约定

| 约定 | 内容 |
|---|---|
| 活动-场地绑定 | `sport_activities.place_id` = 高德 POI id，与场所卡片 `action.id` 同源；**不要**用 `venue_id` |
| 绑定标记 | 卡片 meta `placeBinding` = `exact` \| `city` |
| PG 库 | `hbadminton_rag`，账号 `insurance/insurance123`，127.0.0.1:5432 |
| PG 表 | `rag_documents`（29 行）、`parent_chunks`（965 行） |
| Milvus | `hbadminton_kb`，127.0.0.1:19530，1024 维 **L2**（原先误写 COSINE，TASK-001 实测索引 metric 为 L2；改度量需重建集合与全量入库，不得只改客户端） |
| 嵌入模型 | DashScope `text-embedding-v4`（本机无 Ollama，**不要**按旧方案写 Ollama 客户端） |
| 重建语料 | `python _ingest_rag.py`（全量约 60 秒，`--dry-run` 先验） |
