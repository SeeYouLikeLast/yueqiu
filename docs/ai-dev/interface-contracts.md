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

## 七、文档原文预览接口（2026-12-21 新增，只增不改）

前端点击正文里的 `[ref-00x]` 徽标或出处条目时，按 `citation.entityId`（文档编码，如
`EQ-0001` / `VN-0001` / `AF-01` / `KB-GEN-001`）拉取整份文档，弹层展示全文并定位到
`citation.sectionPath` 对应章节、高亮 `citation.excerpt` 对应原文。

`GET /agent/knowledge/documents/{docCode}`（只读、允许匿名，与 `/agent/chat` 相同）

响应 `ApiResponse<AgentKnowledgeDocument>`：

| 字段 | 类型 | 说明 |
|---|---|---|
| `docCode` | String | 文档编码，与引用 `entityId` 同源 |
| `title` | String | 文档标题 |
| `docType` | String | `product` / `venue` / `global`，与引用 `docType` 同口径 |
| `sourceFile` | String | 语料源文件名（仅展示，不提供 PDF 下载） |
| `sections[]` | Array | 按 `chunkNo` 升序即原文顺序（PG `parent_chunks` 按 `chunk_no`） |
| `sections[].chunkNo` | int | 对应 `parent_chunks.chunk_no` |
| `sections[].clauseName` | String | 章节名（含编号） |
| `sections[].sectionPath` | List\<String\> | 与引用 `sectionPath` 逐项一致，定位主键 |
| `sections[].content` | String | 该节完整正文（父块原文，未截断） |

错误码：`400` 编码格式不合法、`404` 未找到该文档、`503` PG 不可用（`code/message` 走统一异常翻译，不暴露堆栈）。

**定位规则（前端 `src/utils/knowledgePreview.ts`）**：

1. 按 `sectionPath` 精确匹配章节；同一路径可能对应多个父块（超长章节续切），再用摘录在这些块里挑出被引用的那一块；
2. 章节路径对不上（语料重建后标题微调）时，全文里按摘录首次出现位置定位；
3. 摘录高亮区间由「折叠空白后的摘录」映射回原文下标，摘录被截断时退到前 24/12 字；仍找不到则只高亮章节并提示「未能在全文中定位引用段落」。

**约束**：不改既有 DTO / 图状态键 / 检索接缝；该接口失败只影响预览弹层，不影响对话链路。

## 八、顾问子 Agent 与工具契约（TASK-010，2026-12-21）

**路由与开关**

- `AgentRouteIntent` 新增 `ADVISOR("advisor")`（不动既有四值）。
- `AgentProperties.advisorEnabled`（`hm.agent.advisor-enabled`，环境变量 `AI_AGENT_ADVISOR_ENABLED`，默认 `true`）。
  `false` 或 ChatClient 不可用时回退旧四路确定性图（`CHITCHAT / RAG_QA / HUMAN / RECOMMEND`）与旧推荐链路。
- 顾问模式下路由 = 人工/寒暄硬规则优先 → 有业务信号（推荐词/资料词/指代/focus/领域名词/BOOKING_RULES）
  直接 `ADVISOR` → 其余模糊消息交 `AgentLlmIntentRouter`（模型 JSON `advisor|chitchat|human`，失败落 `ADVISOR`）。
- `AgentGraphNodeHandler` 新增 `advisorAgent(run)`；`AgentGraphWorkflow` 新增节点 `advisorAgent`
  与条件边 `ADVISOR → advisorAgent → persistAnswer`。`persistAnswer` / 响应契约 / 状态键语义不变。

**工具清单（Spring AI `@Tool`，模型自行决定是否/顺序调用；均通过 `ToolContext` 的 `advisorTurn` 取收集器）**

| 工具名 | 参数（除 ToolContext 外） | 行为 |
|---|---|---|
| `retrieveKnowledge` | `query`（必填）, `entityType`?, `entityId`? | 调用 `IAgentKnowledgeRetriever`（Milvus+PG 精排）；沿用 `knowledge-min-score` 证据门禁 / topK / 6 位编号引用；`ToolContext` 里的 `advisorTurn` 负责全局 ref 编号、去重与 SSE `citations` 事件。模型改写 query 非原话子串时丢弃，改用用户原话；指代轮/同轮单卡时自动补 focus 或卡片实体 |
| `searchNearbyPlaces` | `sportCode`?, `radiusMeters`? | 复用 `PlaceAgentTool.searchNearbyPlaces` + `AgentSearchRadiusPolicy` 半径扩展，返回前 2 个场所并绑定各自 `placeRank` 的真实团购（`VenueProductAgentTool`），卡片带 `placeId` 上下文 |
| `searchJoinableActivities` | `sportCode`?, `placeId`? | 复用 `ActivityAgentTool.searchJoinableActivitiesAtPlace`，场地级无结果时回退同城 `searchJoinableActivities` 并标 `placeBinding=city` |
| `searchEquipment` | `sportCode`?, `keyword`?, `maxPrice`? | 复用 `EquipmentAgentTool.searchEquipment` / `searchClosestAboveBudget`（超预算兜底） / `searchSeckillEquipment`（仅显式秒杀/特价/抢购/便宜） |
| `queryPlatformBookingRules` | 无 | 原样返回 `BookingRuleAgentTool.queryPlatformBookingRules()` 文本 |

**收集与护栏（`AdvisorTurn` / `AgentAdvisorService`）**

- 工具返回给模型的是卡片摘要 JSON（`cardId/type/title/price/id/facts`）与引用摘要（`refId/entity*/docTitle/sectionPath/excerpt`），
  不是原始 DB 行；卡片与引用同时登记到本轮收集器，最终只由 `persistAnswer` 统一落库与响应。
- 单轮最多回传 6 张卡片、8 条引用；`refId` 在整轮内连续编号（多次工具调用不重置）。
- 模型漏调 `retrieveKnowledge` 但消息命中资料诉求（含已查到卡片时的明确资料词）时，服务端直接调用同一
  RAG 工具补检索，并用证据门禁提示词重答（复用旧 `KNOWLEDGE_SYSTEM_PROMPT` 口径）。
- 输出前清洗本轮 `citations` 中不存在的 `[ref-xxx]` 标记；`token` 固定预算仍为 `spring.ai.dashscope.chat.options.max-tokens=1200`。
- SSE：`stage` 进度与 `citations` 事件仍经 `AgentGraphRunContext.emit` 下发；`done` 结构不变。
