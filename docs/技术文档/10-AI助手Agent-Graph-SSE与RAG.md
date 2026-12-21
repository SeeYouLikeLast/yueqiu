# AI 助手 Agent、Graph、SSE 与 RAG

> 2026-12-21 更新：当前默认链路已切换为「路由 → 顾问子 Agent → 模型选工具（含 RAG 工具）」，
> 并接入 Milvus + PostgreSQL 知识库、引用展示与引用原文预览；旧确定性四路图保留为回退。

## 1. 功能与原则

AI 助手当前覆盖四类业务与两种收口：

- 附近场所与可购买场馆项目（团购/时段）。
- 可加入的约球活动。
- 真实可购买装备（含秒杀）。
- 平台资料问答：商品条款（质保、参数、适配水平、退换）、场馆协议（营业时间、预约/退改/核销、私教、混用）、通用规则与费率表；回答带引用并可打开原文预览。
- 闲聊固定话术、投诉/人工通道。

原则：

- 价格、库存、可售时段、活动人数等**硬事实**只能来自实时业务工具或数据库，模型不能编造。
- 资料型结论必须来自知识库检索结果并标注 `[ref-00x]`，证据不足时明确说“资料里没写明”。
- 模型不直接写业务库；购买、加购、加入活动仍需前端二次确认后调真实写接口。

## 2. HTTP 接口

| 方法 | 路径 | 作用 |
| --- | --- | --- |
| GET | `/api/agent/status` | AI 开关与模型可用状态 |
| POST | `/api/agent/chat` | 同步完整回答 |
| POST | `/api/agent/chat/stream` | SSE 阶段事件 + `citations` + 最终 `done` |
| GET | `/api/agent/conversations` | 登录或匿名会话历史 |
| GET | `/api/agent/conversations/{id}/messages` | 会话消息 |
| DELETE | `/api/agent/conversations/{id}` | 删除当前身份拥有的会话 |
| GET | `/api/agent/knowledge/documents/{docCode}` | 文档全文预览（只读公开，按文档编码如 `EQ-0001`/`VN-0001`/`AF-02`/`KB-GEN-001`） |

## 3. 路由：规则优先 + 模型兜底

请求进入后先由 `understandRequirement` 生成/合并结构化需求 `AgentRequirement`（快捷按钮的 `Command`、规则抽取、必要时模型 JSON 补全；跨轮保存球类、日期、时段、预算、距离、水平、意图、focus 锚点、上次选中的卡片）。

`routeIntent` 分两种模式：

**顾问模式（默认）**：`hm.agent.advisor-enabled=true`（环境变量 `AI_AGENT_ADVISOR_ENABLED`，默认 `true`）且 ChatClient 可用。

```text
routeIntent
  ├─ 明确投诉/人工       → HUMAN（规则硬判定）
  ├─ 整句寒暄            → CHITCHAT（规则硬判定）
  ├─ 有业务信号          → ADVISOR（推荐词/资料词/指代/focus/领域名词/BOOKING_RULES）
  └─ 其余模糊消息        → AgentLlmIntentRouter 让模型输出 JSON：
                           {"intent":"advisor|chitchat|human","reason":"..."}
                           失败/解析不合法 → 保守落 advisor
```

**回退模式**：`advisor-enabled=false` 或 ChatClient 不可用时，自动回退旧的确定性四路规则路由（`CHITCHAT / RAG_QA / HUMAN / RECOMMEND`），行为与改造前一致；`knowledge-rag-enabled=false` 时资料问题仍回退推荐分支。

独立 `Command`（如“查预约规则”“按预算筛装备”）会清理不相关的时间、距离、团购约束，避免误继承上一轮需求；但“质保多久”这类资料型快捷问题不包装成受控 Command，直接作为自由文本交给路由判断。

## 4. Graph 工作流

`AgentGraphWorkflow` 使用 Spring AI Alibaba `StateGraph`。当前拓扑：

```text
beginTurn → understandRequirement → routeIntent ─┬→ chitchatAnswer ───────────────┐
                                                  ├→ humanHandoff ─────────────────┤
                                                  ├→ advisorAgent（默认，工具循环）─┤
                                                  └→ [advisor-enabled=false 回退]   │
                                                       retrieveKnowledge → answerKnowledge
                                                       dispatchTools
                                                         ├ queryPlacesAndProducts ∥ queryEquipment
                                                         └ joinToolBranches → queryActivities
                                                       → mergeCandidates → enrichKnowledge
                                                       → scoreCandidates → selectCandidates ─┤
                                                                                             ↓
                                                                                  persistAnswer → END
```

- **两条短事务**：`beginTurn` 保存问题并建/恢复会话；`persistAnswer` 在外部调用全部完成后短事务保存回答、卡片、需求与 focus 锚点；`persistAnswer` 是所有分支的唯一出口。
- **焦点锚点**：`routeIntent` 在识别到指代词（这个/这件/这款/这把/这双…）时把上一轮 `focusEntityType/Id/Label` 注入本轮；`persistAnswer` 按「卡片 > 非 GLOBAL 引用」更新锚点。
- **顾问模式节点**：`advisorAgent` 一次执行模型工具循环，工具卡片/引用经 `AdvisorTurn` 收集后写回图状态；不再逐节点并行查询。
- **回退模式节点**：仍按 `dispatchTools → 并行查询 → mergeCandidates → enrichKnowledge → scoreCandidates → selectCandidates` 确定性链路执行。

## 5. 顾问子 Agent 与工具（默认路径）

`AgentAdvisorService` 构建 `ChatClient` 调用（DashScope `qwen-plus`），通过 Spring AI Tool Calling 绑定两类工具：

| 工具（`@Tool` 名） | 底层实现 | 行为要点 |
| --- | --- | --- |
| `retrieveKnowledge(query, entityType?, entityId?)` | `AgentKnowledgeTool` → `IAgentKnowledgeRetriever` → Milvus + PG | 知识库 RAG；沿用 `knowledge-top-k=5`、`knowledge-min-score=0.35` 证据门禁；引用按全局序号编号 `ref-001…`；命中即发 SSE `citations` |
| `searchNearbyPlaces(sportCode?, radiusMeters?)` | `AdvisorBusinessTools` → `PlaceAgentTool` + `VenueProductAgentTool` | 查附近真实场所并绑定前 2 个场所的真实可售团购/时段；结果不足时按 `AgentSearchRadiusPolicy` 自动扩大半径 |
| `searchJoinableActivities(sportCode?, placeId?)` | `ActivityAgentTool` | 可按场地精确匹配，场地无局时回退同城并标 `placeBinding=city` |
| `searchEquipment(sportCode?, keyword?, maxPrice?)` | `EquipmentAgentTool` | 装备查询；预算内无结果自动找最接近预算商品；显式秒杀/特价时附秒杀商品 |
| `queryPlatformBookingRules()` | `BookingRuleAgentTool` | 平台统一预约/核销/退款规则文本 |

工具只返回真实卡片摘要与引用摘要（不是数据库原始行）；卡片/引用登记到 `AdvisorTurn`，最终单轮最多回传 6 张卡片、8 条引用。`persistAnswer` 统一落库、写 focus 与生成快捷追问。

**已落地的护栏**

- 模型漏调 `retrieveKnowledge` 且问题命中资料诉求时，服务端直接补调同一 RAG 工具，并用证据门禁提示词重答（无法命中则如实说明）。
- 检索 `query` 只接受用户原话或其原文子串；模型改写/扩写会被丢弃，避免召回排序漂移。
- 模型漏传实体参数时：指代轮补 focus 锚点；同轮复合问句从已收集卡片（标题命中或本轮唯一实体卡）推断实体，防止跨实体引到别的商品条款。
- 输出前清洗本轮 `citations` 中不存在的 `[ref-xxx]` 标记；`refId` 整轮连续编号，同一节去重。
- 工具超时（默认 5s）、异常一律降级为空结果并返回提示，不抛穿整轮对话；模型调用异常时返回兜底文案。

旧的确定性推荐链路（`dispatchTools` 起）继续保留：模型只做候选选择与解释，适合 `advisor-enabled=false` 或需要回退时使用。

## 6. 知识库 RAG

**离线语料与入库**（Python，语料与脚本在离线区 `rag-corpus-v2/`）：

```text
29 份 PDF ─pypdf→ 按标题切父块(≤1800 字) → PostgreSQL parent_chunks(965 条)
                              └→ 子块(500 字/重叠 50) → DashScope text-embedding-v4(1024 维)
                                 → Milvus hbadminton_kb（dense + 服务端 BM25 sparse）
```

- 文档编码：`EQ-xxxx` 商品条款书（18 份）、`VN-xxxx` 场馆服务协议（8 份）、`AF-01/02` 与 `KB-GEN-001` 通用规则/费率（3 份）。
- 元数据表 `rag_documents` 保存 `doc_id`（文档编码）、`title`、`entity_type/entity_id`、`source_path`；父块 `parent_chunks` 保存 `clause_name`、`section_path`、`content`。

**在线检索**（`KnowledgeRetriever`）：

1. 解析实体过滤范围（`KnowledgeEntityResolver`）：支持业务编码（`EQ-0003`/`VN-0001`/`AF-02`）与数值主键（按类型下推），生成 Milvus 标量过滤表达式；跨运动同构文档依赖实体下推避免误召回。
2. DashScope 查询向量 → Milvus dense(L2) 与 sparse(BM25) 各召回 20 路 → RRF（k=60）融合。
3. DashScope `qwen3.7-text-rerank` 精排（默认开启；失败或超预算时回退归一化 RRF 分），同一父块去重，取 Top-K（默认 5）。
4. 按 `parent_id` 回查 PG 父块组装 `AgentKnowledgeHit`；证据门禁按 `knowledge-min-score=0.35` 过滤后形成 `AgentKnowledgeCitation`。
5. 总预算 `retrieve-budget-millis=4500`，PG 查询超时 2s；任何异常在接缝内吞掉并返回空引用，由回答层决定“没查到”。

**当前验收口径**（14 条知识问答，真实 Milvus+PG）：Top-1 12/14、Top-3 14/14、0 条无引用。未命中的第 2、3 条是跨运动同构导致（语料缺 sport 元数据，见 TASK-007）；语料真实性替换为上线前阻塞项（TASK-006）。

**知识库文档预览**：`GET /api/agent/knowledge/documents/{docCode}` 从 PG 按 `chunk_no` 顺序返回整份文档：

```json
{
  "docCode": "EQ-0001",
  "title": "YUDONG 轻羽 5U 新手羽毛球拍",
  "docType": "product",
  "sourceFile": "EQ-0001-轻羽 5U 新手羽毛球拍-商品条款书.pdf",
  "sections": [
    {"chunkNo": 1, "clauseName": "1.1 条款构成", "sectionPath": ["1 总则", "1.1 条款构成"], "content": "..."}
  ]
}
```

错误码：`400` 编码非法、`404` 无此文档、`503` PG 不可用（统一 `ApiResponse`）。

## 7. 两类 RAG 的区分

| | 知识库 RAG（主链路） | 推荐软知识 RAG（旧推荐链路内） |
| --- | --- | --- |
| 代码 | `rag/*`、`AgentKnowledgeTool`、`AgentKnowledgeRetriever` | `AgentRagService`（仅 `enrichKnowledge` 节点调用） |
| 数据 | 离线入库的 29 份平台条款/协议/规则 PDF（父块 PG + 子块 Milvus） | 实时读取 MySQL 中博客、装备心得、场馆评价 |
| 作用 | 回答质保/参数/规则等**资料事实**，产出 `citations` 与原文预览 | 为推荐卡片补充“环境/服务/体验”等**软证据**（`ragEvidence`） |
| 检索 | 实体过滤 → dense+BM25 → RRF → rerank → 父块回查；Top-5 | 词片段相似度 0.3 + Embedding 余弦 0.7，绑定 `targetCardIds` 按卡片取 Top-3；Embedding 用 Redis 按文本 SHA-256 缓存 |
| 状态 | 顾问默认路径使用；`knowledge-rag-enabled=false` 关闭 | 仅旧确定性链路使用；顾问默认路径暂未调用（后续可工具化） |

二者共享“证据只做参考、不能覆盖价格/库存/时段”的边界，但知识库 RAG 的条款结论属于可引用的官方资料，软知识 RAG 属于主观体验证据。

## 8. 引用与原文预览

- 响应 `citations`（`AgentKnowledgeCitation`）：`refId`、`entityType`、`entityId`（文档编码，如 `EQ-0001`）、`docTitle`、`docType`、`sectionPath`、`excerpt`（160 字内）、`score`、`sourceFile`、`pageNo`（语料无页码，恒为 `null`）。SSE 会单独推送 `citations` 事件。
- 前端把回答正文里的 `[ref-00x]` 渲染为可点击徽标，并在回答下方渲染“依据 N 份资料”折叠出处列表（未命中的编号保留原文，不生成空按钮）。
- 点击正文徽标或出处条目都会打开 `AgentKnowledgeDocumentModal`：按 `citation.entityId` 请求全文接口，自动滚动到引用章节、高亮 `excerpt` 对应原文区间：
  1. 按 `sectionPath` 精确匹配；同一路径被续切成多个父块时用摘录挑出真正被引用的块；
  2. 路径对不上时全文按摘录兜底；
  3. 摘录按折叠空白映射回原文下标，被截断时退到前 24/12 字；仍找不到只高亮章节并提示“已展示完整文档”。
- 预览展示的是 PG 入库的完整文本（不是 PDF 原件，也不提供 PDF 下载）；加载失败可重试，Esc/遮罩/关闭按钮可关闭。
- 已知限制：历史消息接口 `AgentMessageView` 暂未包含 `citations`，重新打开历史会话时出处列表不会回放（仅当轮回答可点引用与预览）。

## 9. SSE 流式交互

`chat/stream` 由 `AgentController` 返回 `SseEmitter(120s)`，在虚拟线程运行 Graph，前端用 `fetch` + `ReadableStream` 解析 `event:`/`data:`：

- `conversation`：会话已建立/恢复。
- `stage`：Graph 阶段进度（如“理解需求”“查阅资料”“调整预算”）。
- `citations`：知识检索命中后推送引用列表。
- `cards`：旧推荐链路合并候选时推送（前端尚未做增量渲染）。
- `done`：唯一可信的最终结果 `AgentChatResponse`（answer/cards/citations/quickReplies/aiEnabled）。
- `error`：业务或系统错误。

当前为**阶段流式**，不是逐 token 文本流。Nginx 需关闭 `proxy_buffering` 与缓存（见 `deploy/production/nginx`）。

## 10. 会话、记忆与限流

- 登录用户：MySQL `agent_conversation` / `agent_message` 持久化；游客：HttpOnly 匿名 Cookie + Redis 保存 7 天历史。
- 结构化需求：Redis `agent:conversation:requirement:*`，默认 60 分钟；`focus` 锚点随需求 JSON 落库。
- 限流：登录按 userId、游客按 client IP，Redis 计数默认每分钟 10 次（`hm.agent.rate-limit-per-minute`）。

## 11. 快捷问题与跨轮指代

- 首屏 4 条：`推荐新手装备`、`今晚附近能打球吗`、`帮我找能加入的局`、`50 元以内的场地`（推荐装备置顶）。
- 推荐出装备（`equipment`/`seckill` 卡片）后，快捷追问包含 **「这款装备质保多久？」**；它不包装成受控 Command，也不弹球类选择器，点击后带“这款”指代与 focus 锚点进入资料问答。
- `FOCUS_REFERENCE_PATTERN` 覆盖：这个/这件/这款/这套/这把/这支/这双/这顶/这台/这包、那个/那件/那款、该场地/该场馆/该商品、这家/那家、刚才说的/上面说的等。

## 12. 配置、降级与当前限制

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `hm.agent.advisor-enabled`（`AI_AGENT_ADVISOR_ENABLED`） | `true` | 顾问子 Agent 范式；`false` 回退旧四路确定性图 |
| `hm.agent.knowledge-rag-enabled`（`AI_KNOWLEDGE_RAG_ENABLED`） | `true` | 知识库 RAG 开关；关闭后 `retrieveKnowledge` 返回降级提示，旧路由资料问句回退推荐 |
| `hm.agent.knowledge-top-k` / `knowledge-min-score` | `5` / `0.35` | 引用条数与证据门禁 |
| `hm.agent.rag-enabled` | `true` | 旧推荐链路软知识 RAG 开关 |
| `hm.knowledge.milvus.uri`（`MILVUS_URI`）/ `collection` | `127.0.0.1:19530` / `hbadminton_kb` | Milvus 连接与集合 |
| `hm.knowledge.pg.url`（`RAG_PG_URL`）/ `username` / `password` | `jdbc:postgresql://127.0.0.1:5432/hbadminton_rag` | 知识库 PG（与业务 MySQL 独立数据源） |
| `hm.knowledge.retrieve-budget-millis` | `4500` | 单次检索总预算 |
| `spring.ai.dashscope.chat.options.model`（`AI_MODEL`） | `qwen-plus` | 对话/工具调用/需求抽取模型 |
| `hm.knowledge.embedding.model` / `rerank.model` | `text-embedding-v4` / `qwen3.7-text-rerank` | 知识检索嵌入与精排 |

**降级行为**

- 模型不可用：顾问模式不启用，自动回退旧四路图；旧推荐链路走确定性排序与本地模板回答。
- 顾问模型调用异常：返回道歉文案，不编造卡片/引用，正常落库。
- 知识检索失败/无命中：返回空 citations；服务端/模型按“没有查到/资料里没写明”收口，不跨实体硬凑。
- 工具超时或异常：该工具返回空结果，模型可继续调用其他工具或如实说明。
- 软知识 RAG 的 Embedding 失败：旧链路退化为关键词相似度检索。

**已知限制**

1. 语料中的技术参数与质保条款仍为演示内容（TASK-006，上线前阻塞）；跨运动同构问题待语料补 `sport` 元数据（TASK-007）。
2. 顾问默认路径暂未接入 `AgentRagService` 软知识，推荐卡片理由使用工具默认卖点，不经模型重写。
3. 引用原文预览依赖 PG（不提供 PDF 原件/页码）；历史消息不回放 citations。
4. SSE 仍为阶段流，非 token 流；高德 Key 若受 IP 白名单限制会在工具层报 `INVALID_USER_IP` 并降级为空场所，不影响知识问答。
5. 生产启用知识库 RAG 需额外部署 PostgreSQL 与 Milvus（或用环境变量指向可访问实例）；2GB 轻量 ECS 不建议同机运行。

## 13. 代码入口

- 接口：`controller/agent/AgentController`（含 `GET /agent/knowledge/documents/{docCode}`）
- 图与节点：`service/agent/graph/AgentGraphWorkflow`、`AgentRouteIntent`、`AgentGraphNodeHandler`
- 编排实现：`service/agent/impl/AgentServiceImpl`（`routeIntent` / `advisorAgent` / 旧分支节点 / `persistAnswer`）、`AgentIntentRouter`、`AgentRequirementService`
- 顾问子 Agent：`service/agent/advisor/AgentAdvisorService`、`AdvisorBusinessTools`、`AgentKnowledgeTool`、`AdvisorTurn`、`AgentLlmIntentRouter`
- 知识检索：`rag/KnowledgeRetriever`、`KnowledgeEntityResolver`、`MilvusSearchClient`、`ParentChunkRepository`、`service/agent/impl/AgentKnowledgeRetriever`、`AgentKnowledgeDocumentService`
- 旧推荐链路与软 RAG：`AgentRecommendationScorer`、`AgentRagService`、`service/agent/tools/*`
- 前端：`frontend/src/App.vue`、`frontend/src/components/AgentKnowledgeDocumentModal.vue`、`frontend/src/utils/knowledgePreview.ts`
