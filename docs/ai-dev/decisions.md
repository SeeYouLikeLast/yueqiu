# 技术决策记录

> 只记「为什么这么选」和「为什么不选另一个」，不记怎么实现（实现看代码）。

## D-01 分流用纯规则，不让模型选链路

**决策**：`AgentIntentRouter` 用关键词 + 句长 + 意图标签做规则判定，模型不参与选择。

**原因**：模型选链路是「不可解释 + 不可回归」的错误源；误判一次就是整轮答非所问，
且无法用单测锁住。规则可单测、可灰度、出错能精确定位。

**代价**：口语化长句的意图覆盖不完美。因此分母设为保守的 `recommend`——
宁可把资料问题当推荐处理（用户能看到真实卡片），也不要把推荐需求错判成闲聊（用户拿到一句废话）。

**待评估**：后续若规则误判率可测，可加「模型只做二分类复核」而非让模型直接选路。

## D-02 加空节点 `joinToolBranches` 做扇入屏障

**决策**：`queryPlacesAndProducts` ∥ `queryEquipment` 后先汇聚到空节点，再串行 `queryActivities`。

**原因**：`CompiledGraph` 校验「并行分支必须汇聚到同一节点」，分支各自通向不同节点会抛
`parallel node [...] must have only one target`。而约球必须知道「是哪个场地」，不能与场所并行。

**代价**：约球多等一次装备查询（MySQL，毫秒级）。换来的是约球一定拿得到 placeId。

**备选（已否）**：让约球也并行、事后按 placeId 过滤 —— 高德搜索与 MySQL 时序不确定，会漏活动。

## D-03 约球按 `place_id` 绑定，不用 `venue_id`

**决策**：`ActivityAgentTool.searchJoinableActivitiesAtPlace` 用 `sport_activities.place_id`
（高德 POI id）匹配场所卡片 `action.id`。

**原因**：`venue_id` 指向本地 `place` 表，场所卡片来自高德 POI，两套 id 不同源，硬关联 0 命中。

**兜底**：历史 `DEMO_*` 数据 `place_id` 匹配不到，退回「同城同球类」并标 `placeBinding=city`，
选择器提示词禁止把它说成同一场地。

## D-04 `enrichKnowledge` 降级为可选证据

**决策**：RAG 增补只在 recommend 路径执行，带超时，失败只记 `RAG_DEGRADED` + 0 条证据。

**原因**：RAG 是「软知识」（评价、心得），不该有能力阻断硬业务链路（价格、库存、可约时段）。
独立问答需求由 `retrieveKnowledge / answerKnowledge` 承担。

## D-05 focus 锚点仅在出现指代时用于过滤

**决策**：`focusEntityType/Id/Label` 跨轮持久化，但只有本轮消息含「这个/那个/这家」等指代时
才作为检索实体过滤条件。

**原因**：无条件套用会把上一轮场馆锚点套到「球拍拉多少磅」这种全新问题上，导致召回错误实体。

## D-06 `IAgentKnowledgeRetriever` 先留空接缝

**决策**：图改造阶段只定义接口，不实现；`knowledge-rag-enabled=false` 可一行回退。

**原因**：图改造与检索实现是两个独立风险面。先让图能在「无检索器」情况下正确降级，
再接真实检索 —— 这样任何一侧出问题都能单独定位，且回退成本是一行配置。

## D-07 语料里的技术参数与质保条款是编造的

**决策**：验收用编造语料，上线前必须替换真实资料。

**原因**：检索链路验证不需要真实参数；但编造内容一旦上线就是对外承诺风险。
**这是上线前必须清除的阻塞项**，已在 `development-plan.md` 列为 TASK-006。

## D-08 检索问答轮用首条引用兜底 focus 锚点

**决策**：`persistAnswer` 写跨轮锚点时，卡片优先；本轮无卡片但有 `citations` 时，取首条
非 GLOBAL 引用作为锚点（`entityId` 存业务编码如 `EQ-0003`，由 `KnowledgeEntityResolver` 解析）。

**原因**：集成验收实测发现缺陷 —— 「EQ-0003 质保多久」之后追问「这个保修范围包括什么」，
因 rag_qa 轮没有卡片、锚点从未写入，检索漂到同构的网球拍条款（`EQ-0013`）。补上兜底后
同一追问 5 条引用全部锁定 `EQ-0003`。

**代价**：若首条引用本身就是错的（同构干扰），错误会通过锚点传到下一轮。这与卡片锚点
的既有风险同级（卡片也由模型选择），可通过下一轮引用重新覆盖。

## D-09 质保追问放在推荐出装备之后，不放首屏

**决策**：首屏常见问题保留 4 条、`推荐新手装备` 置顶；「这款装备质保多久？」作为推荐出装备
（equipment / seckill 卡片）后的快捷追问，由后端 `quickReplies` 与前端 `buildAgentFollowUps`
同时下发。`FOCUS_REFERENCE_PATTERN` 补 `这件/这款/这套/这把/这支/这双/这顶/这台/这包` 等量词指代，
让追问能带上一轮装备的 focus 锚点。

**原因**：用户口径明确——「质保多久」是推荐完装备后的第二次提问（问推荐产品的质保），不是首屏
通用问题。没有量词指代时 `isFocusReference("这件适合新手吗")` 为 false，追问无法把上一轮
`equipment.id` 带进检索，会跨商品漂移。

**实现**：资料型快捷问题（`agentQuickReplyAsksKnowledge`）不包装成受控 `Command`（否则「球拍」
会被映射成 `RECOMMEND_EQUIPMENT`），也不弹球类选择器，交给路由层按资料问句判定。

## D-10 采用「路由 → 子 Agent → 模型选工具（含 RAG 工具）」范式

**决策**：新增 `AgentRouteIntent.ADVISOR` 与 `advisorAgent` 节点；`hm.agent.advisor-enabled=true`
（默认，环境变量 `AI_AGENT_ADVISOR_ENABLED`）且模型可用时，业务请求交给顾问子 Agent
（`AgentAdvisorService`），由模型通过 Spring AI Tool Calling 自主调用 `AdvisorBusinessTools`
（场所+团购、约球、装备、平台规则）与 `AgentKnowledgeTool.retrieveKnowledge`（RAG 工具）。
旧的 `retrieveKnowledge/answerKnowledge`、`dispatchTools → … → selectCandidates` 确定性图**保留**，
`advisor-enabled=false` 一行回退（实测回退后 `intent=rag_qa / recommend` 正常）。

**路由**：规则优先 + 模型兜底。人工/寒暄仍由 `AgentIntentRouter` 硬规则判定；带业务信号的请求
直接进子 Agent；只有既非人工/寒暄、又无业务信号的模糊消息才由 `AgentLlmIntentRouter` 让模型
结构化输出 `advisor / chitchat / human`（解析失败保守落 `advisor`）。

**为什么这样改**：RAG 从固定节点变成模型可自主调用的工具，复合问句（「推荐 X，顺便说下质保多久」）
可以在同一轮先查推荐卡片、再按商品 id 查条款，不需要固定四路拆分；数据源仍是既有
`IAgentKnowledgeRetriever` / 业务 Tool 与既有卡片结构，响应契约不变。

**护栏（实测发现的坑）**：
- 工具把卡片/引用登记到 `AdvisorTurn`；引用按全局顺序编号（ref-001…）并沿用 `knowledge-min-score` 证据门禁，
  同一节去重；工具异常一律返回空/降级，不抛给图。
- 模型会凭参数化知识直答或省略 `retrieveKnowledge`：`AgentAdvisorService` 对资料诉求（关键词/问句形态）
  且本轮 0 引用时，由服务端直接调用同一 RAG 工具补检索并强制用证据门禁重答。
- 模型会改写检索语句导致排序漂移（实测把「足球打多少气压」改成「羽毛球需要打气压吗」）：工具只接受
  用户原话或其原文子串作为检索 query，改写丢弃。
- 模型会漏传实体参数（含只传 `entityType`）：指代轮回退 focus 锚点；同轮复合问句从已收集卡片
  （标题命中或本轮唯一实体卡）推断实体，否则会退化跨实体召回，引到别的商品条款。
- 模型会给卡片说明编 `[ref-xxx]`：输出前清洗本轮 citations 中不存在的引用编号。
- 卡片沿旧规则最多回传 6 张，`persistAnswer` 仍统一落库、写 focus 与生成快捷追问。

**代价/风险**：每轮业务对话多一次模型工具循环调用（实测 3~15s），工具驱动链路依赖 qwen-plus 的
tool calling 稳定性；长回答仍受 `max-tokens: 1200` 约束；`place` 的 AMap 查询在部分网络环境报
`INVALID_USER_IP`（属外部 Key 白名单，非本次改动）。上线前仍受 TASK-006 编造语料阻塞。
