# Agent 高级知识学习指南：HMDP、Graph、RAG、SSE 与 GSSC

本文是 [10-AI 助手 Agent、Graph、SSE 与 RAG](10-AI助手Agent-Graph-SSE与RAG.md) 的完整学习版。第 10 篇用于快速了解功能，本篇用于从源码理解项目为什么这样设计、一次请求如何执行、各模块如何协作，以及面试时如何准确表达。

> 2026-12-21 现状同步：默认链路已改为「规则优先路由 → 顾问子 Agent（Spring AI Tool Calling）→ 模型自主选工具（含 `retrieveKnowledge` RAG 工具）」，知识库为 Milvus + PostgreSQL；旧的确定性四路图与推荐软知识 RAG 保留为回退/旧链路。

本文只描述当前项目真实存在的能力。项目已接入向量数据库（Milvus）、BM25、精排与 Tool Calling；仍未实现 MCP、多 Agent 协作、强化学习、逐 token 输出，这些会明确标注为“未实现”或“后续方向”。

## 1. 初学者阅读路线

建议按以下顺序阅读：

1. 先读第 2～4 节，理解 HMDP 基础、Agent 定位和完整请求链路。
2. 再读第 5～7 节，理解记忆、上下文工程和 GSSC。
3. 阅读第 8～10 节，理解 Graph、业务工具、防幻觉和 RAG。
4. 阅读第 11 节，沿着 Vue、Nginx、Spring MVC 理解 SSE。
5. 最后阅读第 12～15 节，理解稳定性、能力边界、面试问答和练习题。

推荐一边阅读本文，一边在 IDE 中按照链接打开源码。不要先背术语，先追踪一条真实请求的数据如何变化。

## 2. 术语表

| 术语 | 在本项目中的含义 |
| --- | --- |
| Agent | 能理解需求、维护状态、调用业务工具并生成可执行结果的 AI 助手 |
| Graph | 使用 Spring AI Alibaba Graph 编排节点的状态图；默认 `routeIntent → advisorAgent`，旧四路图与推荐链路保留为回退 |
| Command | 前端快捷按钮发送的结构化指令，绕过不必要的自然语言猜测 |
| Requirement | 从本轮输入、历史状态和用户资料合并出的结构化需求 |
| Tool | 顾问子 Agent 可调用的能力：场所/团购、约球、装备、平台规则，以及知识检索 `retrieveKnowledge` |
| Hard Fact | 价格、库存、时段、距离、活动人数、订单状态等实时业务事实 |
| Soft Knowledge | 环境、服务、训练感受、装备体验等主观知识（博客/评价/心得） |
| 知识库 RAG | 离线入库的条款/协议/规则文档检索（Milvus dense+BM25 → 精排 → PG 父块），产出 `[ref-00x]` 引用与原文预览 |
| 软知识 RAG | 旧推荐链路内的 `AgentRagService`：候选卡片绑定的博客/评价/心得混合检索 |
| RAG | 检索外部证据增强回答或推荐解释；本项目分“知识库 RAG”和“软知识 RAG”两类 |
| Embedding | 将文本转换为向量（DashScope `text-embedding-v4`，1024 维）用于 Milvus 检索或软知识余弦相似度 |
| Advisor | 顾问子 Agent：模型通过 Spring AI Tool Calling 自主选择知识检索与业务工具完成一轮回答 |
| Citation | 知识库返回的引用条目（`refId`/`entityId`/`sectionPath`/`excerpt` 等），前端可点击打开原文预览 |
| Candidate | 业务工具查出的真实候选卡片，模型只能在其中选择 |
| GSSC | Gather、Select、Structure、Compress 四阶段上下文构建流水线 |
| SSE | 服务端通过一个长连接向浏览器持续推送阶段事件 |
| 降级 | 模型、Embedding 或某个工具失败后，使用确定性逻辑继续返回结果 |

## 3. 从 HMDP 到业务 Agent

### 3.1 HMDP 提供了什么基础

这个项目不是从空白开始搭建 Agent，而是在 HMDP 本地生活业务基础上继续扩展。HMDP 中已经存在的工程思想包括：

- MySQL 保存用户、博客、订单和商品等最终业务数据。
- Redis 保存登录态、热点缓存、Feed、限流状态和短期会话。
- `ThreadLocal` 在一次请求内传递当前用户。
- 缓存穿透、逻辑过期、分布式锁等高并发保护。
- 博客、关注、点赞和 Feed 形成可供 RAG 使用的社区内容。

对应源码入口：

- [RefreshTokenInterceptor.java](../../backend/src/main/java/com/hm/badminton/interceptor/RefreshTokenInterceptor.java)：从 Redis 恢复登录状态。
- [UserContext.java](../../backend/src/main/java/com/hm/badminton/utils/UserContext.java)：通过 `ThreadLocal` 保存当前用户。
- [CacheClient.java](../../backend/src/main/java/com/hm/badminton/utils/CacheClient.java)：缓存空值解决穿透；第 76 行附近实现逻辑过期。
- [BlogService.java](../../backend/src/main/java/com/hm/badminton/service/community/impl/BlogService.java)：社区 Feed；博客内容后来成为 Agent 的软知识来源之一。

### 3.2 Agent 继承了什么，又增加了什么

普通 HMDP 接口通常是一条确定链路：

```text
Controller -> Service -> Redis/MySQL -> DTO -> 前端
```

Agent 在此基础上增加了需求理解、状态合并、工具编排、知识检索、候选评分和自然语言解释：

```text
自然语言或 Command
  -> 合并结构化需求（Redis 跨轮记忆）
  -> Graph 路由（人工/寒暄硬规则；业务信号直进子 Agent；模糊消息模型兜底）
  -> 默认：顾问子 Agent —— 模型自主调用工具
       ├ 业务工具：场所/团购、约球、装备、平台规则 → 真实卡片
       └ 知识库 RAG 工具 retrieveKnowledge → 引用 citations
  -> [回退 advisor-enabled=false] 旧确定性链路：并行查询 → 软知识 RAG → 评分 → 模型选卡
  -> 后端校验/护栏（实体推断、证据门禁、未知引用清洗、旧路径 ID 校验）
  -> SSE 返回阶段、citations 与最终结果
```

因此它不是“把聊天记录交给模型回答”的普通聊天框，而是一个**受到业务数据和后端规则约束的业务 Agent**。

### 3.3 为什么不让模型直接查询数据库

模型擅长理解口语和生成解释，但不应成为价格、库存和订单状态的事实来源。直接让模型决定业务结果会带来：

- 编造数据库中不存在的场馆或装备。
- 把过期时段描述为可预约。
- 忽略库存、预算、距离或人数限制。
- 同一个问题多次生成不一致结果。
- 生成结果无法直接映射到前端操作。

所以项目把职责拆成：

```text
模型：理解复杂表达；默认路径下选择调用哪些工具，并在旧路径下选择候选、生成解释
工具：查询价格、库存、时段、距离、人数等硬事实
知识库 RAG：检索条款/协议/规则的原文，产出必须标注的引用
软知识 RAG（旧链路）：补充评价、体验、环境等主观证据
后端：合并状态、路由兜底、证据门禁、实体/引用校验和降级
```

## 4. 一次 Agent 请求的完整代码链路

以用户发送“帮我找一个适合新手、环境比较好，而且今晚有空场的羽毛球馆”为例。

### 4.1 前端发起流式请求

前端调用 `streamApi`，使用 `fetch` 发送 POST JSON，并读取响应流：

- [client.ts](../../frontend/src/api/client.ts) 的 `streamApi`：建立 `fetch` 请求。
- `client.ts`：读取 `ReadableStream`。
- `client.ts`：解析 SSE 的 `event:` 与 `data:`。
- [App.vue](../../frontend/src/App.vue)：消费 `conversation`/`stage`/`citations`/`done`/`error`，更新聊天界面与引用预览。

> 当模型走顾问路径时，工具调用循环在 `advisorAgent` 节点内完成，同一请求的 SSE 仍只发阶段、`citations` 与最终 `done`。

### 4.2 Controller 建立 SSE 连接

[AgentController.java](../../backend/src/main/java/com/hm/badminton/controller/agent/AgentController.java) 暴露 `/agent/chat/stream`，接收：

- 用户消息。
- 可选的结构化 Command。
- 会话 ID。
- 当前城市、经纬度等上下文。
- 登录令牌或匿名会话标识。

Controller 自身不执行 Agent 逻辑，只把请求、客户端 IP 和匿名 ID 交给 `AgentServiceImpl.chatStream(...)`。

### 4.3 Service 启动虚拟线程

[AgentServiceImpl.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java) 创建超时为 120 秒的 `SseEmitter`，并在虚拟线程中运行 Graph。

这里必须先捕获当前登录用户。原因是 `UserContext` 使用 `ThreadLocal`，新线程不会自动继承原请求线程的数据。捕获后再显式放入运行上下文，能够避免异步线程中用户丢失或串号。

### 4.4 Graph 节点与两条链路

`AgentGraphWorkflow` 使用 Spring AI Alibaba `StateGraph`，节点定义见 [AgentGraphWorkflow.java](../../backend/src/main/java/com/hm/badminton/service/agent/graph/AgentGraphWorkflow.java)。

默认（顾问模式，`hm.agent.advisor-enabled=true`）：

```text
START -> beginTurn -> understandRequirement -> routeIntent
  ├─ CHITCHAT -> chitchatAnswer ─┐
  ├─ HUMAN    -> humanHandoff ───┤
  └─ ADVISOR  -> advisorAgent ───┤  (模型绑定工具循环，收集卡片/引用)
                                 ↓
                           persistAnswer -> END
```

回退（`advisor-enabled=false` 或 ChatClient 不可用）时沿用旧四路图：

```text
routeIntent
  ├─ chitchat -> chitchatAnswer
  ├─ rag_qa   -> retrieveKnowledge -> answerKnowledge
  ├─ human    -> humanHandoff
  └─ recommend-> dispatchTools -> queryPlacesAndProducts ∥ queryEquipment
                -> joinToolBranches -> queryActivities -> mergeCandidates
                -> enrichKnowledge -> scoreCandidates -> selectCandidates
                                                                      ↓
                                                              persistAnswer -> END
```

各阶段作用：

1. `beginTurn`：限流、创建或恢复会话、保存用户问题（短事务 A）。
2. `understandRequirement`：加载上一轮结构化需求并合并本轮输入，必要时调用模型补全 JSON。
3. `routeIntent`：规则优先路由；顾问模式下人工/寒暄硬判定，带业务信号直接 `ADVISOR`，其余模糊消息交 `AgentLlmIntentRouter`（模型输出 `advisor/chitchat/human`，失败落 `advisor`）；识别指代词时注入 focus 锚点。
4. `advisorAgent`（默认）：`AgentAdvisorService` 调 ChatClient + Tool Calling；工具用 `AdvisorTurn` 回写卡片、引用与进度，模型可在一轮内连续调用多个工具。
5. `retrieveKnowledge` / `answerKnowledge`（回退）：旧的固定检索 + 证据门禁回答。
6. `dispatchTools` 起（回退）：旧推荐链路，并行查场所/装备、约球按场地扇出、合并、软知识 RAG、评分、模型选卡。
7. `persistAnswer`：所有路径唯一出口，保存回答/卡片/需求/锚点（短事务 B）；`citations` 来自图状态 `CITATIONS`。

参考源码（不再逐行号绑定，行号会随迭代变化）：[AgentServiceImpl.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java)、[AgentAdvisorService.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentAdvisorService.java)、[AdvisorBusinessTools.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java)、[AgentKnowledgeTool.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentKnowledgeTool.java)。

### 4.5 为什么保存问题和保存答案使用两个短事务

高德、数据库工具、Embedding 和大模型调用都可能较慢。如果从用户提问开始一直持有一个数据库事务，会让连接和锁占用时间过长。

当前设计先用短事务保存问题，外部调用结束后再用第二个短事务保存答案。这样即使模型调用耗时几秒，也不会长期占用数据库事务资源。

## 5. 意图识别与结构化需求

### 5.1 需求识别、路由与顾问模式

```text
快捷按钮
  -> 结构化 Command，直接执行（资料型快捷问题除外，它们按自由文本进资料路由）

自由文本
  -> 基础规则快速识别
  -> 复杂或低置信度时调用模型提取 JSON
  -> 合并 AgentRequirement（Redis 跨轮）
  -> routeIntent 规则优先路由
       ├ 人工 / 寒暄：硬规则直接判定
       ├ 带业务信号：直接进 advisorAgent
       └ 无业务信号模糊消息：AgentLlmIntentRouter（advisor/chitchat/human，失败落 advisor）
  -> 默认：advisorAgent 模型绑定业务工具 + retrieveKnowledge 自主作答
  -> 回退：旧四路规则路由 + 确定性推荐链路
```

Command 适合“查看预约规则”“按距离重新筛选”“不限预算装备”等明确动作。它不应该再次让模型猜意图，也不应错误继承与本动作无关的时间、距离或商品类型。

自由文本先使用规则，是因为“今晚”“500 元以内”“羽毛球”“附近”等高频表达可以快速、稳定解析。规则置信度不足时，才由 [AgentRequirementModelExtractor.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementModelExtractor.java) 提取 JSON。

路由本身也坚持“规则优先 + 模型兜底”：`AgentIntentRouter` 用整句规则拦截人工/寒暄，用推荐词、资料词、领域名词、`BOOKING_RULES`、指代词判断是否存在业务信号；有信号直接进 `ADVISOR`，只有无业务信号的模糊消息才调用 `AgentLlmIntentRouter`，避免每条消息都多一次模型调用。`FOCUS_REFERENCE_PATTERN` 覆盖“这个/这件/这款/这套/这把/这支/这双…”等指代，只有指代轮才把 focus 锚点带进检索或工具。顾问模式下模型拿到 `requirement/context/focusEntity` 后自行决定调哪些工具。

### 5.2 结构化需求保存什么

[AgentRequirement.java](../../backend/src/main/java/com/hm/badminton/dto/agent/AgentRequirement.java) 保存的不是自然语言摘要，而是后续工具可以直接使用的字段，例如：

- 运动类型。
- 日期、开始和结束时间。
- 预算上限。
- 距离上限。
- 用户水平。
- 当前意图和目标类型。
- 偏好标签与避雷标签。
- 是否允许扩大范围。

[AgentRequirementService.load](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementService.java) 读取上一轮状态，[merge](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementService.java) 合并本轮变化。

### 5.3 为什么不能只拼接聊天历史

原始对话中会混有已经失效的信息。例如用户先说“今晚打球”，下一轮点击“查看预约规则”，如果只把历史全部拼给模型，规则查询可能错误继承“今晚 + 羽毛球馆推荐”。

结构化状态允许按字段更新、清空和隔离：

```text
上一轮：intent=FIND_VENUE, sport=badminton, time=tonight
本轮：command=VIEW_BOOKING_RULES
结果：直接查询规则，不携带 time、distance、groupBuy 等筛选条件
```

这也是项目从“能回答”升级为“能够稳定执行业务”的关键一步。

## 6. 记忆系统与上下文工程

### 6.1 项目中的四类上下文

项目没有照搬某个通用 Memory 框架，而是按业务生命周期拆分存储。

| 类型 | 项目实现 | 生命周期 | 用途 |
| --- | --- | --- | --- |
| 请求工作记忆 | `AgentGraphRunContext` | 单次 Graph 执行 | 节点之间传递用户、需求、候选、耗时和结果 |
| 结构化短期记忆 | Redis `agent:conversation:requirement:{id}` | 默认约 60 分钟 | 记住球类、时间、预算、距离、水平和偏好 |
| 会话长期记录 | MySQL `agent_conversation`、`agent_message` | 持久化 | 登录用户的历史会话管理和消息恢复 |
| 匿名历史 | HttpOnly Cookie + Redis List/String/ZSet | 默认 7 天 TTL | 游客继续会话、查看和删除历史 |
| 外部知识记忆 | Milvus + PostgreSQL 知识库（29 份条款/协议/规则）；博客、场馆评价、装备心得（旧链路软知识） | 离线重建 / 跟随业务数据 | 知识库 RAG 产出可引用条款；软知识 RAG 补充体验证据 |

持久化入口位于：

- [AgentPersistenceService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentPersistenceService.java)：开始一轮会话。
- [AgentPersistenceService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentPersistenceService.java)：完成并保存回答。
- [AgentPersistenceService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentPersistenceService.java)：读取会话列表。
- [AgentPersistenceService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentPersistenceService.java)：读取消息。

Redis Key 集中定义在 [RedisConstants.java](../../backend/src/main/java/com/hm/badminton/constants/RedisConstants.java)。

### 6.2 长期记忆究竟保存在哪里

需要区分“历史记录”和“用户语义记忆”：

- 登录用户的历史对话长期保存在 MySQL。
- 本轮到下一轮需要复用的结构化条件保存在 Redis，并设置 TTL。
- 游客不写入 `userId=0` 的永久 MySQL 历史，而是使用匿名 Cookie 关联 Redis 数据，同时开放历史查看和删除。
- 条款/协议/规则（PG + Milvus）与博客/评价都属于外部知识，不是某个用户的私人长期记忆；知识库更新靠重新入库，不随会话变化。

当前项目**没有**自动执行“工作记忆 -> 情景记忆 -> 语义记忆”的总结沉淀，也没有 Neo4j 知识图谱和多模态感知记忆。若面试被问到，应该如实说明。

### 6.3 上下文的推荐优先级

当不同来源发生冲突时，推荐按以下顺序处理：

```text
System 与安全规则
  > 当前结构化 Command
  > 实时工具返回的硬事实
  > 知识库条款原文（必须带引用）
  > 当前用户输入
  > 结构化会话状态
  > 用户资料和长期偏好
  > 软知识 RAG（评价/博客/心得）
  > 未结构化的原始历史
```

例如评价说“价格便宜”，但实时工具返回当前价格为 89 元，回答中必须使用 89 元；软知识只能说明体验，知识库条款也必须用 `[ref-00x]` 标出来源，二者都不能覆盖实时价格、库存与可售时段。

## 7. 项目中的分布式 GSSC 流水线

### 7.1 GSSC 是什么

通用 `ContextBuilder` 常把上下文工程拆成：

```text
Gather -> Select -> Structure -> Compress
收集      选择       结构化       压缩
```

当前项目没有一个名字叫 `ContextBuilder` 的集中类，但四个阶段真实存在，并分布在需求服务、持久化服务、Graph、业务工具、RAG、评分器和模型适配代码中。因此更准确的说法是：

> 约个球 Agent 实现了一条由多个业务组件共同完成的“分布式 GSSC 流水线”。

### 7.2 Gather：收集上下文

收集阶段的输入包括：

1. 本轮用户问题和结构化 Command。
2. 当前城市、经纬度和客户端上下文。
3. 登录用户的城市、水平和偏好。
4. Redis 中上一轮结构化需求。
5. MySQL 或匿名 Redis 中的会话和消息。
6. 高德附近场所结果。
7. 场馆商品、可售日期和时段。
8. 可加入的约球活动。
9. 普通装备和秒杀装备。
10. Milvus + PostgreSQL 知识库（29 份条款/协议/规则的父块与子块、整份文档全文）。
11. 社区博客、装备心得和场馆评价（旧推荐链路软知识 RAG）。

对应组件：

```text
AgentRequirementService   -> 上一轮需求 + 本轮输入 + 用户资料
AgentPersistenceService   -> 会话、消息和匿名历史
PlaceAgentTool            -> 真实附近场所
VenueProductAgentTool     -> 场馆商品、库存和时段
ActivityAgentTool         -> 约球活动和人数
EquipmentAgentTool        -> 装备、价格和库存
BookingRuleAgentTool      -> 独立预约规则
AgentKnowledgeTool        -> Milvus + PostgreSQL 知识库检索（默认顾问路径）
AgentRagService           -> 博客、评价和装备心得（旧推荐链路软知识）
```

这里与“把最近五轮聊天记录全部拼进去”最大的区别，是每类上下文都有明确来源、生命周期和可信等级。

### 7.3 Select：选择真正相关的内容

Gather 并不意味着所有内容都送给模型。Select 阶段通过以下规则减少无关信息：

- Command 优先于自由文本猜测；资料型快捷问题不包装成 Command，交路由判断。
- 高频明确表达先用规则解析，低置信度才调用模型提取 JSON。
- 顾问模式下由模型在工具清单中选择调用（场所/团购、约球、装备、平台规则、知识检索），工具只返回摘要 JSON，不把数据库行整表塞进 Prompt。
- 旧回退链路仍由 `dispatchTools` 按意图启用查询分支；场所、活动、装备先做城市、球类、时间、预算等业务过滤。
- 卡片回传有上限：旧链路合并候选最多 24、模型选 4 并补齐关联场所；顾问路径单轮最多回传 6 张卡片、8 条引用。
- 知识库 RAG 只在模型调用 `retrieveKnowledge` 或服务端资料兜底时触发；证据按 `knowledge-min-score=0.35` 门禁并按父块去重。
- 旧链路的软知识 RAG 只在出现“环境、服务、适合新手、体验、灯光、地板”等主观需求时启用，用关键词+语义混合评分按卡片保留 TopK。
- 旧链路 `AgentRecommendationScorer` 再按硬条件、偏好与软证据统一排序；顾问路径直接以工具返回的真实数据与模型组织回答为准。

Select 的目的不只是节省 token，更重要的是阻止无关历史污染当前业务动作。

### 7.4 Structure：组织为模型可用的结构

项目没有把上下文组织成长篇自然语言，而是使用明确对象：

- `AgentRequirement`：用户真正想要什么。
- `AgentGraphRunContext`：本次 Graph 执行状态。
- `AgentContext`：城市、时间偏好、结构化需求和候选卡片。
- `AgentCard`：统一表示场所、团购、活动、装备或规则。
- `AgentRagEvidence`：绑定到候选卡片的软知识证据。

最终送给模型的 JSON 主要包含：

```json
{
  "userMessage": "帮我找适合新手且今晚有空场的羽毛球馆",
  "requirement": {
    "sport": "羽毛球",
    "date": "今天",
    "time": "今晚",
    "level": "新手"
  },
  "city": "西安市",
  "cards": [
    {
      "cardId": "venue-product:123",
      "title": "羽毛球晚间黄金单场 1 小时",
      "price": 58,
      "availableTime": "19:00-20:00",
      "distanceKm": 4.6,
      "ragEvidence": ["用户评价认为灯光均匀，对新手友好"]
    }
  ],
  "userPreference": {
    "preferenceTags": ["适合新手", "环境好"],
    "avoidTags": []
  }
}
```

模型被要求只返回：

```json
{
  "selectedCardIds": ["venue-product:123"],
  "recommendationReasons": {
    "venue-product:123": "今晚 19:00 有库存，价格符合预算，评价中多次提到灯光均匀。"
  },
  "explanation": "优先选择时段匹配且更适合新手的场馆项目。"
}
```

这种结构让后端可以校验 ID，也让每张卡片获得不同推荐理由。

顾问路径送给模型的上下文结构不同：`{userMessage, requirement, context:{city,lng,lat,sportCodes,now}, userPreference, focusEntity?}`，模型通过 `ToolContext` 中的 `AdvisorTurn` 调用工具；工具只回传卡片/引用摘要 JSON，真实卡片与引用由服务端收集，不走 `selectedCardIds` 协议。

### 7.5 Compress：压缩而不丢失关键约束

项目当前没有精确的 tokenizer 和全局 `max_tokens` 预算器，但已经通过业务裁剪完成实用的压缩：

- 用结构化需求替代重复聊天历史。
- 顾问路径：工具只向模型回传摘要 JSON（不含数据库实体）；单轮最多回传 6 张卡片、8 条引用；引用摘录 160 字；系统提示限定回答只依据工具结果并清洗未知 `[ref]`。
- 旧推荐链路：合并候选最多 24 张卡片；每张卡片软知识证据默认 Top 3（最大 5）；[cardsForModel](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java) 只保留决策字段；模型最多选 4 个结果再补齐必要关联卡片。
- 价格、库存、时段和 ID 等硬事实优先保留，装饰性字段优先删除。

所以这里的 Compress 不是简单截断字符串，而是“先理解业务重要性，再裁剪字段和数量”。

### 7.6 与通用 ContextBuilder 框架的异同

| 通用框架 | 约个球项目 |
| --- | --- |
| PDF、Word 等文件离线入库与通用 Chunk | 知识库 RAG：29 份平台 PDF → 按标题切父块（PG）+ 500/50 子块（Milvus）；软知识 RAG（旧链路）实时读 MySQL 博客/评价，无通用切块 |
| Qdrant 向量库 | 知识库 RAG 用 Milvus（dense+BM25 sparse，1024 维 L2）+ PostgreSQL 父块；软知识 RAG 用 Redis 缓存文本向量 + Java 内存余弦 |
| Working/Episodic/Semantic/Perceptual 四类 Memory | 单次运行上下文、Redis 结构化需求、MySQL/Redis 会话历史、PostgreSQL 知识库文档与业务知识 |
| `ContextPacket[]` 统一评分 | 顾问路径由模型自选工具；旧路径由 `dispatchTools` 与评分器分散选择和裁剪 |
| 通用相关性 + 新鲜度 | 知识检索 = 实体过滤 + dense/BM25 RRF + 精排 + 证据门禁；旧链路 = 业务硬约束 + 推荐评分 + 软证据相似度 |
| 自动记忆巩固 | 当前未实现 |

两者的共同点是都在做 Gather、Select、Structure、Compress；不同点是本项目更强调实时业务约束和可执行卡片，而通用框架更强调多源文档与通用记忆。补充：顾问默认路径暂未调用 `AgentRagService` 软知识，软证据目前只在旧推荐链路中出现。

### 7.7 后续可演进为集中式 ContextBuilder

可新增统一的数据包：

```java
public record ContextPacket(
        String source,
        String type,
        Object content,
        double relevance,
        Instant timestamp,
        int priority,
        int estimatedTokens,
        boolean hardFact,
        String entityId
) {}
```

再由统一组件执行：

```java
class AgentContextBuilder {
    List<ContextPacket> gather(...);
    List<ContextPacket> select(...);
    ModelContext structure(...);
    ModelContext compress(...);
}
```

升级时应优先增加：

1. 全局 token 预算和每类上下文配额。
2. 来源优先级与冲突检测。
3. 新鲜度和实体一致性评分。
4. Prompt 版本、上下文快照和可回放日志。
5. 统计每个上下文包是否真正影响最终选择。

## 8. Spring AI Alibaba Graph 编排

### 8.1 为什么使用 Graph

如果所有逻辑都写在一个 Service 方法中，代码会变成大量条件分支，很难回答：当前执行到哪里、哪个工具超时、哪些查询能够并行、失败后如何降级。

Graph 将流程拆成职责清晰的节点，并显式声明边：

- 节点便于单独计时、测试和替换；顾问模式把工具循环收敛在一个节点内，便于与旧链路按开关切换。
- 默认路径：`routeIntent → advisorAgent → persistAnswer`；回退路径：四路图 + 旧推荐链路（并行查询、软知识、评分、选卡）。
- 旧链路中 RAG 只能发生在候选合并以后，模型选择只能发生在后端评分以后；顾问路径由工具与护栏约束证据边界。
- SSE 可以在节点切换、工具检索命中与最终完成时推送进度/引用。

节点注册和边定义位于 [AgentGraphWorkflow.java](../../backend/src/main/java/com/hm/badminton/service/agent/graph/AgentGraphWorkflow.java)。

### 8.2 哪些步骤真正并行

默认顾问路径不做 Graph 层并行：`advisorAgent` 内部的工具按模型调用顺序执行（模型可在一轮内连续调用 `searchEquipment → retrieveKnowledge` 等多个工具）。

旧回退链路（`advisor-enabled=false`）仍保留并行：`dispatchTools` 后场所/装备分支先并行，约球在场所产出后按场地扇出；场所分支内部“查场所 → 查该场所可售商品”存在数据依赖，不能盲目并行。Graph 的价值不是让所有步骤都并行，而是明确哪些步骤独立、哪些步骤有先后依赖。

### 8.3 这是不是多 Agent

当前仍是**单 Agent 系统**，但默认路径已经是「带工具调用循环的顾问子 Agent」：`advisorAgent` 是一个节点内运行的 ReAct 式工具调用 Agent（模型自主决定调 `retrieveKnowledge`、业务工具或反问），不是多个拥有独立目标、记忆和协商协议的 Agent 集群。旧回退链路是确定性 Graph 工作流（多个节点共享运行上下文，工具在节点内确定性调用）。

如果未来按场馆/约球/装备拆成独立规划、记忆、协商的子 Agent，或增加多 Agent 路由协作，才更接近多 Agent 系统。

## 9. 业务工具、硬事实与防幻觉

### 9.1 工具列表

| 工具（`@Tool` 名） | 作用 | 事实来源 |
| --- | --- | --- |
| [AgentKnowledgeTool.retrieveKnowledge](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentKnowledgeTool.java) | 检索 29 份平台资料原文（条款/协议/规则）、产出 `citations` | Milvus + PostgreSQL `hbadminton_rag` |
| [AdvisorBusinessTools.searchNearbyPlaces](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java) | 附近真实场所 + 前两个场所可售团购/时段（含半径扩展） | 高德 + `PlaceAgentTool` / `VenueProductAgentTool` |
| [AdvisorBusinessTools.searchJoinableActivities](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java) | 可加入约球活动（可按场地精确/同城回退） | `ActivityAgentTool` → MySQL |
| [AdvisorBusinessTools.searchEquipment](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java) | 普通装备、超预算兜底、秒杀装备 | `EquipmentAgentTool` → MySQL/Redis |
| [AdvisorBusinessTools.queryPlatformBookingRules](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java) | 平台预约/核销/退款规则文本 | `BookingRuleAgentTool` |
| 底层 [PlaceAgentTool](../../backend/src/main/java/com/hm/badminton/service/agent/tools/PlaceAgentTool.java) / `VenueProductAgentTool` / `ActivityAgentTool` / `EquipmentAgentTool` / `BookingRuleAgentTool` / `UserPreferenceAgentTool` | 旧回退链路与 advisor 包装器共用的真实数据查询 | 高德 / MySQL / Redis / 规则配置 |

当前有两层工具形态：

- **顾问默认路径**：`AdvisorBusinessTools` 与 `AgentKnowledgeTool` 上的 `@Tool` 方法由模型通过 Spring AI Tool Calling 实际调用（DashScope `qwen-plus` 内部工具循环）。包装器内部复用既有业务工具与 `AgentSearchRadiusPolicy`，统一做 5s 超时/异常降级，并把卡片与引用登记到 `AdvisorTurn`。
- **旧回退链路**：`PlaceAgentTool` 等类上的 `@Tool` 注解同时保留，但 Graph 在节点里**确定性直接调用**它们，不让模型自由选工具；`@Tool` 只是同一能力的描述形式。

### 9.2 硬事实、平台资料与软知识的边界

```text
硬事实（实时工具）：
价格、库存、可售日期/时段、距离、活动人数、订单状态

平台资料（知识库 RAG，必须带 [ref-00x] 引用）：
质保/保修范围与期限、参数与适配水平、营业时间、预约/退改/核销规则、售后责任、除外责任

软知识（旧推荐链路的软知识 RAG）：
环境怎么样、服务如何、灯光和地板如何、装备手感如何、是否适合新手等主观体验
```

用户问“适合新手、环境好，而且今晚有空场的羽毛球馆”时：

- 旧推荐链路由软知识 RAG 补充“适合新手、环境和用户评价如何”，场所/库存工具给出“今晚有没有空场、价格和库存”。
- 顾问默认路径用工具卡片字段与知识库条款回答（资料结论必须带引用），当前不自动调用软知识 RAG。
- 用户问“这款装备质保多久”时走知识库 RAG：返回 `EQ-xxxx` 条款摘录与引用，前端可点引用打开原文并定位到对应章节。

一句话概括：**工具提供硬事实，知识库 RAG 提供可引用的平台条款，软知识 RAG 只补充主观体验且不能覆盖硬事实。**

### 9.3 防幻觉护栏

1. **真实数据只来自工具/知识库**：顾问路径虽然由模型选工具，但卡片与引用只由工具返回并登记到 `AdvisorTurn`；旧路径由业务工具先查真实候选。
2. **检索入口受控**：`query` 只接受用户原话或原文子串（模型改写会被丢弃）；实体过滤下推到 Milvus；证据门禁 `knowledge-min-score=0.35`；同一节去重、整轮连续编号 `ref-001…`。
3. **实体与引用兜底**：指代轮补 focus 锚点；同轮复合问句从已收集卡片（标题命中或唯一实体卡）推断实体；模型漏调 `retrieveKnowledge` 的资料问句由服务端补检索并按证据重答；输出前清洗本轮 `citations` 中不存在的 `[ref-xxx]`。
4. **旧路径候选约束**：`cardsForModel` 只发送白名单字段；模型只能返回 `selectedCardIds`；`validateSelection` 校验 ID 存在性与数量；失败时退回后端排序与本地模板。
5. **降级不编造**：模型异常/不可用返回道歉或回退旧链路；工具超时返回空；检索失败返回空引用并明确“没查到/资料里没写明”。

顾问路径下模型是“工具选择与回答组织者”，旧路径下是“候选选择器和解释器”，两者都不允许成为业务事实数据库。

## 10. RAG 的类型、完整流程与代码

### 10.1 两类 RAG 的分工

项目现在有两套 RAG，服务目标不同，不要混为一谈：

| | 知识库 RAG（主链路） | 软知识 RAG（旧推荐链路） |
| --- | --- | --- |
| 代码 | `rag/KnowledgeRetriever`、`KnowledgeEntityResolver`、`MilvusSearchClient`、`ParentChunkRepository`、`AgentKnowledgeTool`、`AgentKnowledgeDocumentService` | `AgentRagService`（仅 `enrichKnowledge` 节点调用） |
| 数据源 | 离线入库的 29 份平台 PDF：父块 965 条在 PostgreSQL `parent_chunks`，子块/索引在 Milvus `hbadminton_kb` | 实时读取 MySQL 的社区博客、装备心得、场馆评价 |
| 检索方式 | 实体过滤 → Milvus dense(L2) + BM25 sparse 各 20 路 → RRF(k=60) → DashScope 精排 → 父块回查 Top-K（默认 5）→ 0.35 证据门禁 | 中文词片段相似度 0.3 + DashScope Embedding 余弦 0.7；绑定 `targetCardIds` 按卡片取 Top-3；Embedding 用 Redis 按文本 SHA-256 缓存 7 天 |
| 产出 | `AgentKnowledgeCitation`（refId/docTitle/sectionPath/excerpt/score…）、SSE `citations`、引用原文预览 | 卡片 `meta.ragEvidence/knowledgeHighlights/knowledgeSources/knowledgeScore` |
| 默认路径 | 顾问子 Agent 的工具 `retrieveKnowledge`（模型调用，含服务端补检索兜底） | 仅 `advisor-enabled=false` 的旧推荐链路；顾问默认路径暂未接入 |

### 10.2 知识库 RAG 完整流程

**离线入库**（离线语料目录 `rag-corpus-v2/_ingest_rag.py`，不随 Java 服务启动）：

1. 29 份 PDF（商品条款 18、场馆协议 8、通用规则/费率 3）用 pypdf 抽文本，去掉页眉页脚。
2. 按标题切父块（≤1800 字），`parent_chunks` 保存 `clause_name`/`section_path`/`content`/`chunk_no`；超长父块续切仍共享 `section_path`。
3. 父块内按 500 字/重叠 50 切子块，子块前缀写入「文档标题 + 编码 + 章节路径」。
4. 子块经 DashScope `text-embedding-v4`（1024 维）写入 Milvus `hbadminton_kb`；sparse 由服务端 BM25 function 自动生成。
5. 文档元数据写入 `rag_documents`（`doc_id` 即业务编码 `EQ-0001`/`VN-0003`/`AF-02`/`KB-GEN-001`）。

**在线检索**（`KnowledgeRetriever.retrieve`）：

1. `KnowledgeEntityResolver` 解析实体过滤：模型传入的 `entityType/entityId`、用户原话里的编码、旧路径 focus 锚点；业务编码先查 PG 解析成 Milvus `entity_id` 数值主键；只给 `entityType` 时只按类型过滤。跨运动同构文档依赖实体下推避免误召回。
2. `MilvusSearchClient.hybridSearch`：查询向量 + 原 query 分别走 dense(L2) 与 sparse(BM25)，各取 20 路后 RRF(k=60) 融合。
3. 精排：`qwen3.7-text-rerank` 取 `topN = min(2*limit, candidates)`；精排关闭/失败/超预算时退回归一化 RRF 分（保证靠前结果能过 0.35 门禁）。
4. 同一父块去重后按 `parent_id` 回查 PG 父块；回查不到（语料重建）直接丢弃，不用子块残缺正文冒充条款。
5. 返回 `AgentKnowledgeHit`；`AdvisorTurn.addCitations`/旧 `citations()` 按 `knowledge-min-score=0.35` 过滤、截取 160 字摘录、编号 `ref-001…`。
6. `knowledge-top-k=5`、总预算 `retrieve-budget-millis=4500`；任何异常在接缝内消化为空引用。

**文档全文预览**：`GET /agent/knowledge/documents/{docCode}` 按 `chunk_no` 返回整份文档的节列表（`clauseName/sectionPath/content`），供前端弹层定位与高亮引用原文。

**验收口径**：14 条资料问题离线验收 **Top-1 12/14、Top-3 14/14、0 条无引用**；未命中的第 2/3 条是语料缺 `sport` 元数据导致的跨运动同构（TASK-007）；语料真实性替换为上线前阻塞项（TASK-006）。

### 10.3 软知识 RAG（旧推荐链路）属于哪一种 RAG

> 本节及 10.3.1~10.3.3 描述的是旧推荐链路中的软知识 RAG（`AgentRagService`）；顾问默认路径暂未调用它。

当前软知识实现最准确的定义是：

> **候选约束的轻量模块化混合 RAG。**

它具有高级 RAG 和模块化 RAG 的部分特征：

- 使用 Embedding 语义检索，不只匹配关键词。
- 组合关键词与语义相似度。
- 软知识 RAG 是旧推荐链路中可启停的可选节点（`enrichKnowledge`）。
- 文档证据与具体候选卡片绑定。
- 检索结果经过 TopK、后端评分和模型选择。
- 模型选择结果再次由后端校验。

它不是完整的现代模块化 RAG，因为**软知识这条链路**没有通用离线文档清洗、Chunk、独立向量数据库、BM25、多查询扩展、HyDE、Cross-Encoder 重排、自我反思和系统化检索评测；这些能力（离线切块、Milvus、BM25、精排）已在 10.2 的知识库 RAG 中实现。

### 10.3.1 为什么不是朴素 RAG

朴素 RAG 通常是：

```text
用户问题 -> 关键词找几篇文档 -> 全文拼进 Prompt -> 模型回答
```

本项目是候选优先：

```text
业务工具先查真实候选
  -> RAG 只检索与候选有关的软知识
  -> 证据绑定到 cardId
  -> 后端评分
  -> 模型只能选择真实 cardId
  -> 后端再次校验
```

即使 RAG 找到无关内容，也不能生成一个数据库中不存在的商品或覆盖实时库存。

### 10.3.2 完整十二步流程

#### 第 1 步：判断是否需要 RAG

[AgentRagService.enrich](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java) 会检查：

- RAG 是否启用。
- 候选卡片是否为空。
- 问题中是否包含环境、服务、新手、体验、灯光、地板、稳定、舒适等主观词。
- 用户是否存在偏好或避雷标签。

只问“现在价格多少”时没有必要调用 Embedding；问“适不适合新手”时才需要软知识。

#### 第 2 步：先获得真实业务候选

Graph 先通过场所、活动和装备工具获得 `AgentCard`。RAG 不负责发现可售库存，只负责为已经存在的卡片补充知识。

#### 第 3 步：收集知识文档

[collectDocuments](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java) 收集：

- 状态正常的社区博客和装备心得，按点赞数和创建时间排序。
- 对应场所的用户评价。
- 博客的 `relatedType`、`relatedId` 与装备或场馆商品建立实体关系。

内部使用：

```java
RagDocument(
    sourceType,
    sourceId,
    title,
    searchText,
    targetCardIds
)
```

`targetCardIds` 很关键，它让证据能够绑定到具体候选，而不是成为全局模糊描述。

#### 第 4 步：构建检索 Query

检索 Query 不只包含本轮问题，还会加入 `preferenceTags` 和 `avoidTags`。例如：

```text
用户问题：推荐一个适合新手的羽毛球馆
偏好：灯光好、交通方便
避雷：地板滑

检索 Query：推荐一个适合新手的羽毛球馆 灯光好 交通方便 地板滑
```

正向和负向标签都进入检索，后续评分再区分偏好命中和避雷命中。

#### 第 5 步：关键词相似度

[lexicalSimilarity](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java) 会统一小写、移除标点并生成中文二元词片段，再根据两个集合交集计算相似度：

```text
lexical = intersection / sqrt(leftTokenCount * rightTokenCount)
```

这属于轻量关键词匹配，不是 BM25 或 TF-IDF。它对“灯光”“新手”“地板”等字面相同表达有效。

#### 第 6 步：生成和缓存 Embedding

[embeddings](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java) 通过 Spring AI `EmbeddingModel` 调用 DashScope Embedding：

1. 对 Query 和文档文本计算 SHA-256，形成稳定 Key。
2. 先读取 Redis `agent:rag:embedding:{hash}`。
3. 只批量请求缓存缺失的文本向量。
4. 将 `float[]` 序列化为 JSON 写回 Redis。
5. 默认 TTL 为 7 天。

配置入口位于 [application.yml](../../backend/src/main/resources/application.yml)，Key 定义位于 [RedisConstants.java](../../backend/src/main/java/com/hm/badminton/constants/RedisConstants.java)。

Redis 在这里的作用是**缓存 Embedding 结果，减少重复 Embedding API 调用和响应时间**，不是 Redis Vector Search，也不是完整向量数据库。

#### 第 7 步：计算语义相似度

[cosine](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java) 在 Java 内存中计算 Query 向量与文档向量的余弦相似度。

语义检索的体现是：即使用户说“适合刚开始学的人”，文档写的是“新手友好、容错高”，字面不完全相同，Embedding 向量仍可能较接近。

#### 第 8 步：混合检索评分

Embedding 可用时：

```text
retrievalScore = 0.30 * lexical + 0.70 * semantic
```

如果文档明确绑定当前卡片，再增加实体绑定奖励，最终分数上限为 1。Embedding 不可用时退化为纯关键词相似度。

这样既保留精确词命中，又能召回语义相近表达。

#### 第 9 步：按卡片保留 TopK 证据

证据不是全局取 TopK，而是按每张候选卡片聚合并保留 TopK。默认值为 3，代码限制最大为 5，见 [AgentRagService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java)。

每张卡片会得到：

- `ragEvidence`。
- 证据数量。
- 高亮摘要。
- 来源类型。
- `knowledgeScore`。

#### 第 10 步：进入统一推荐评分

[AgentRecommendationScorer.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRecommendationScorer.java) 不只看 RAG，还统一考虑：

- 运动类型匹配。
- 时段与库存可用性。
- 预算匹配。
- 距离。
- 用户水平。
- 偏好命中和避雷项。
- 卡片类型权重。
- RAG `knowledgeScore`。

知识证据只占一部分权重，不能让一条好评覆盖“无库存”这样的硬条件。

#### 第 11 步：将证据安全地交给模型

`cardsForModel` 只发送模型决策所需字段，并在系统提示中明确：

- 软知识只能用于推荐解释。
- 不得把评价推断为实时价格、库存或时段。
- 每个已选卡片必须生成不同的推荐理由。
- 只能返回候选列表中的 `cardId`。

#### 第 12 步：校验并降级

模型返回 `selectedCardIds` 后，后端通过 `validateSelection` 校验。模型不可用、响应为空、JSON 解析失败或 ID 非法时，直接使用后端排序和本地模板生成可信回答。

### 10.3.3 RAG 的目标是增强推荐还是降低耗时

两者都有，但主次不同：

- **关键词 + 语义混合检索的首要目标是增强推荐质量和语义召回。**
- **Redis 缓存文本向量的目标是减少重复 Embedding 调用、成本和响应耗时。**

若只描述旧推荐链路的软知识 RAG，简历可写为（主链路知识库 RAG 的表述见 10.2）：

> 基于场馆评价、社区博客和装备心得构建关键词与语义混合检索，通过 DashScope Embedding 提升语义召回，并使用 Redis 缓存向量以降低重复调用耗时。

### 10.4 当前 RAG 的不足与升级方向

知识库 RAG 已具备离线切块、Milvus 向量 + BM25、精排与文档预览，剩余问题集中在语料与评测：

| 当前不足 | 建议升级 | 影响 |
| --- | --- | --- |
| 语料技术参数/质保条款仍是演示内容（TASK-006） | 替换真实商品资料并重新运行 `_ingest_rag.py` | 上线前必须完成 |
| 语料缺 `sport` 元数据，跨运动同构问题 Top-1 漂移（TASK-007） | 写元数据 + 按球类过滤，与 TASK-006 共用一次重建 | 14 条验收 Top-1 可升至 13~14/14 |
| 软知识 RAG 仍是实时读库 + 内存余弦，且顾问默认路径未接入 | 抽成 `@Tool`（如 `searchExperiences`）或并入统一索引 | 推荐理由可带评价/体验证据，回答更自然 |
| 每次知识检索 2~3 次外调（embedding + Milvus + rerank） | 查询/结果缓存、热题预热与失效策略 | 降低 P95 与费用；需处理语料版本失效 |
| PG 未池化（按需 DriverManager 建连） | 独立只读连接池 | 降低高并发建连开销 |
| 缺少系统化检索评测集 | 固定问题集 + Recall@K/MRR/NDCG/引用正确率，纳入回归 | 语料与权重调整有客观依据 |

以下问题主要属于**旧推荐链路的软知识 RAG**：每轮实时收集业务文档、无通用 Chunk、词片段相似度无 BM25、Java 内存余弦、固定 0.3/0.7 权重、无 Cross-Encoder、无查询重写/HyDE、无检索评测。若保留该链路，可逐步迁移到统一检索基础设施；若顾问路径补齐软知识工具，可评估下线独立实现。

## 11. SSE 通信如何建立

### 11.1 为什么使用 SSE

一次 Agent 请求会经历需求理解、多个工具查询、RAG、评分和模型调用。如果只使用普通 HTTP，用户会在几秒内看不到任何变化。

SSE 允许服务端在同一个 HTTP 响应上持续推送：

```text
正在理解需求
正在查询附近场所
正在查询可售时段
正在补充评价
正在生成建议
最终结果
```

它适合服务端单向推送；用户发送消息仍使用普通 POST。

### 11.2 为什么前端用 fetch，而不是 EventSource

原生 `EventSource` 更适合 GET，难以携带当前项目需要的 JSON 请求体和自定义认证头。项目使用：

```text
fetch POST + application/json + Accept: text/event-stream
```

然后手动读取 `response.body.getReader()`，通过 `TextDecoder` 解码，并按空行切分 SSE 事件。

### 11.3 完整网络链路

```text
Vue 页面
  -> HTTPS POST /api/agent/chat/stream
  -> ECS Nginx
  -> HTTP /agent/chat/stream
  -> Spring MVC AgentController
  -> SseEmitter
  -> 虚拟线程运行 Graph
  -> 多次 emitter.send(...)
  -> Nginx 不缓冲，立即转发
  -> 浏览器 ReadableStream 逐段解析
```

生产 Nginx 配置位于 [hm-badminton.conf](../../deploy/production/nginx/hm-badminton.conf)，关键项包括：

```nginx
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
proxy_read_timeout 120s;
proxy_send_timeout 120s;
add_header X-Accel-Buffering no;
```

如果未关闭 Nginx 缓冲，后端虽然逐次 `send`，浏览器仍可能等到缓冲区积满后一次性收到，看起来就像没有流式效果。

### 11.4 后端如何发送事件

`AgentGraphRunContext.emit` / `sendEvent` 把 `AgentGraphProgress` 转发给 `SseEmitter`：

```java
emitter.send(SseEmitter.event().name(event).data(data));
```

线上数据格式类似：

```text
event: stage
data: {"code":"查阅资料","message":"正在核对平台资料与条款原文"}

event: citations
data: [{"refId":"ref-001","entityId":"EQ-0003","docTitle":"...","sectionPath":[...],"excerpt":"..."}]

event: done
data: {"conversationId":12,"answer":"...[ref-001]...","cards":[...],"citations":[...],"quickReplies":[...],"aiEnabled":true}
```

当前事件类型：

- `conversation`：会话已建立/恢复。
- `stage`：Graph 阶段或工具进度（`code` + `message`）。
- `citations`：知识检索命中后的引用列表（顾问 `retrieveKnowledge` 与旧 `retrieveKnowledge` 节点都会发）。
- `cards`：旧推荐链路 `mergeCandidates` 发出的候选卡片事件；顾问模式不发送，卡片随 `done` 返回。
- `done`：唯一可信最终结果 `AgentChatResponse`（answer/cards/citations/quickReplies/aiEnabled）。
- `error`：业务或系统错误。

前端当前处理 `conversation`、`stage`、`citations`、`done`、`error`；`cards` 尚未做增量渲染。

### 11.5 连接如何结束

- 正常完成：发送 `done`，然后 `emitter.complete()`。
- 执行异常：发送 `error`，然后完成连接。
- 浏览器离开页面：发送可能抛出异常，后端停止继续推送，但已经开始的持久化仍应安全完成。
- 超过 120 秒：`SseEmitter` 或代理超时关闭连接。

### 11.6 当前 SSE 的真实边界

当前实现是**阶段流式**，不是大模型逐 token 流式。用户能看到“执行到哪里”，最终自然语言回答仍在 `done` 中整体返回。

后续可以增加：

- 模型 token 增量事件。
- `cards` 事件的前端即时渲染。
- `AbortController`，页面离开时取消后端任务。
- 心跳事件，避免长时间无数据被代理关闭。
- 事件 ID、重连和 `Last-Event-ID`。
- 断连感知和任务取消，避免无效模型调用继续消耗资源。
- 历史消息回放 `citations`（`AgentMessageView` 目前不含 citations，历史会话只保留正文与卡片）。

## 12. 降级、超时、并发与安全

### 12.1 降级分层

```text
模型不可用 / advisor 关闭 -> 回退旧四路确定性图；旧路径选卡失败退确定性排序 + 本地模板
知识检索失败/无命中       -> 返回空 citations；资料问题明确说“没查到/资料里没写明”
工具失败/超时             -> 包装器捕获并返回空结果/错误提示，模型如实说明；旧链路单分支返回空候选
软知识 RAG（旧链路）      -> Embedding 失败退化为关键词检索；异常只留痕（ragDegraded）
```

降级的目标不是让所有异常都静默，而是在非关键依赖失败时仍返回不编造的结果，并同时记录日志和指标。

### 12.2 超时和并发

- 顾问模式：`advisorAgent` 内部工具按模型调用顺序执行（同一轮可能连续调用多个工具），工具包装器默认 `tool-timeout-seconds=5`；知识检索总预算 `retrieve-budget-millis=4500`，PG 连接/查询超时 2s，Milvus/Embedding/Rerank 各有独立超时。
- 旧推荐链路：场所/装备分支可并行（`tool-threads=6`），约球在场所之后扇出；每个工具调用同样受 5s 超时保护。
- SSE：`SseEmitter` 超时 120s，在虚拟线程运行 Graph；Nginx 关闭缓冲与缓存。

需要监控：

- 每个工具/包装器的耗时、超时率、空结果率。
- 顾问日志：`advisor.done`（toolCards/returnedCards/citations/expansion）、`agent.route`（intent/advisorAvailable/focus）、`agent.route.llm`（兜底意图）、`knowledge.retrieve`（expr/candidates/hits/elapsedMs）、补检索兜底次数。
- 模型失败率、Embedding/Rerank 失败率、证据门禁过滤后的无引用比例。
- SSE 完成率与客户端断连率。

这些指标能区分慢在高德、MySQL、Redis、Milvus、PG、Embedding/Rerank 还是模型，而不是只看到“AI 很慢”。

### 12.3 熔断和告警

当某个外部依赖连续超时，可以短时间停止请求该依赖并走降级，避免线程不断堆积。告警应包含：

- 依赖名称。
- 请求量、P95/P99 耗时和超时率。
- 熔断状态和持续时间。
- 使用了哪种降级结果。
- 关联 `requestId`，便于追踪完整 Graph。

### 12.4 安全边界

- Cookie 中的匿名 ID 只用于定位匿名会话，不信任前端传入的用户 ID；登录身份从后端认证上下文获取。
- Tool 输入仍需校验：实体编码格式、检索 query 规范化、城市/距离/预算/分页上限。
- 模型输出校验：旧路径验证 `selectedCardIds` 存在且限量；顾问路径只接受工具登记的卡片/引用，输出前清洗不存在的 `[ref-xxx]`。
- RAG 文本属于不可信数据，只作为证据，不能覆盖系统规则或触发任意工具；模型改写检索语句会被丢弃（只认用户原话或原文子串）。
- 知识库文档预览接口只读、公开，按文档编码查询，不返回服务端文件路径以外的敏感信息。
- 日志避免记录完整令牌、Cookie 和敏感用户信息。

## 13. 对照 HelloAgents 第三部分高级知识扩展

参考章节：

- [第八章：记忆与检索](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter8/%E7%AC%AC%E5%85%AB%E7%AB%A0%20%E8%AE%B0%E5%BF%86%E4%B8%8E%E6%A3%80%E7%B4%A2.md)
- [第九章：上下文工程](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter9/Chapter9-Context-Engineering.md)
- [第十章：智能体通信协议](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter10/%E7%AC%AC%E5%8D%81%E7%AB%A0%20%E6%99%BA%E8%83%BD%E4%BD%93%E9%80%9A%E4%BF%A1%E5%8D%8F%E8%AE%AE.md)
- [第十一章：Agentic RL](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter11/%E7%AC%AC%E5%8D%81%E4%B8%80%E7%AB%A0%20Agentic-RL.md)
- [第十二章：智能体性能评估](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter12/%E7%AC%AC%E5%8D%81%E4%BA%8C%E7%AB%A0%20%E6%99%BA%E8%83%BD%E4%BD%93%E6%80%A7%E8%83%BD%E8%AF%84%E4%BC%B0.md)

### 13.1 第八章：记忆与检索

项目已实现：

- 单轮工作记忆 `AgentGraphRunContext`。
- Redis 结构化短期需求。
- MySQL 登录会话历史。
- Redis 匿名会话历史。
- Milvus + PostgreSQL 知识库检索（29 份条款/协议/规则文档、引用与全文预览）。
- 博客、评价和装备心得检索（旧推荐链路软知识 RAG）。

项目未实现：

- 自动记忆重要性判断。
- 工作记忆向情景记忆、语义记忆的自动巩固。
- 知识图谱关系记忆。
- 图像、音频等感知记忆。

### 13.2 第九章：上下文工程

这是当前项目实现最完整的部分之一：

- Command、规则和模型 JSON 提取共同完成需求理解；路由坚持规则优先、模型只做模糊消息兜底。
- 原始历史被压缩为结构化 Requirement，focus 锚点随需求 JSON 持久化。
- 默认入口由顾问子 Agent 通过 Tool Calling 自主选工具；旧入口按意图分支查询，不把所有数据交给模型。
- 卡片、证据和模型上下文都有数量/字段限制：顾问路径 6 卡/8 引用，旧路径 24 候选/4 选择/白名单字段。
- 硬事实、平台条款与软知识设置不同可信等级（条款必须带引用）。
- GSSC 虽然分布在多个类中，但逻辑完整存在；advisor 的 payload 与工具摘要也遵循同一取舍。

### 13.3 第十章：通信协议

项目已使用：

- Spring AI `@Tool` 形式描述工具，并且在顾问子 Agent 中由模型通过 Tool Calling 实际调用（`AdvisorBusinessTools` + `AgentKnowledgeTool`）；旧回退链路仍由 Graph 确定性调度同一批底层业务工具。
- HTTP JSON 作为前端请求协议。
- SSE 作为服务端进度协议。

项目未使用：

- MCP 工具协议。
- A2A、ANP 等 Agent 间通信协议。
- 多 Agent 协商和任务转交。

所以面试中不应把 `@Tool` 直接描述成 MCP。

### 13.4 第十一章：Agentic RL

当前项目没有强化学习。`AgentRecommendationScorer` 是人工规则和权重构成的确定性评分器，不存在奖励模型、轨迹采样、策略更新或在线学习。

如果未来引入 RL，可将用户点击、下单、加入活动、取消和负反馈构造成奖励信号，但必须解决偏差、探索风险和线上安全问题。

### 13.5 第十二章：性能评估

项目当前具备的可观测基础：

- Graph 节点计时。
- 工具超时日志。
- 模型和 Embedding 降级日志。
- 最终候选数量和旧链路 RAG 证据数量。
- 顾问路径：`agent.route` 路由意图/是否走顾问/focus、`agent.route.llm` 兜底判定、`advisor.done` 工具卡片数/回传卡片数/引用数/是否扩圈、`knowledge.retrieve` 的过滤表达式/候选数/命中数/耗时、补检索兜底次数。

尚缺少：

- 推荐层的固定测试问题集与标准候选；知识检索已有 14 条资料问题验收基线（Top-1 12/14、Top-3 14/14、0 无引用），仍需扩充与版本化。
- 意图识别准确率、字段抽取 F1。
- RAG Recall@K、MRR、NDCG。
- 推荐命中率和非法 cardId 率。
- LLM-as-Judge 与人工一致性校验。
- 端到端 P50/P95/P99 延迟和成本报表。

## 14. 当前缺陷与升级路线

### 14.1 上下文工程

当前 GSSC 分散在多个服务中，调试时难以还原“最终给模型看了什么”。建议先增加统一上下文快照和 token 预算，再决定是否抽象 `AgentContextBuilder`。

好处是可追踪、可回放、便于控制成本；坏处是增加对象转换和日志存储量，且抽象过早可能让简单业务变复杂。

### 14.2 RAG

知识库 RAG 已使用离线切块、Milvus（dense + BM25）、RRF 与精排，取代了内存余弦检索；剩余重点是语料真实性与 `sport` 元数据（TASK-006/TASK-007 共用一次重建）、软知识工具化、检索评测集与 PG 连接池，详见 10.4。旧推荐链路的软知识 RAG 仍保持轻量实现，适合作为回退但不再是默认路径。

### 14.3 Graph

默认路径已是「规则路由 → 顾问子 Agent（模型选工具）」，旧确定性 Graph 保留为回退。优点是复合问句可在一轮内跨工具完成（先查推荐卡片，再按商品 id 查条款），缺点是每轮业务对话多一次模型工具循环（实测约 3~15 秒）、行为依赖模型工具调用稳定性，因此增加补检索、实体推断、引用清洗等护栏。后续可评估：带最大次数的有界回跳（evaluator 节点 + attempts 状态键）、节点级重试/执行恢复、Prompt/Graph 版本记录；不应为了“更像 Agent”取消必要的业务约束。

### 14.4 SSE

当前只能展示阶段，不能逐 token 输出。若改为模型原生流式，需要同时解决 token 事件协议、断连取消、答案持久化和前端消息合并，不能只替换一个接口。

### 14.5 评测

最优先建立三组数据集：

1. 结构化需求抽取集：球类、日期、时段、预算、距离、水平、Command。
2. 工具与推荐集：给定数据库快照，期待调用分支和候选 ID。
3. RAG 证据集：问题、相关实体、标准证据和应避免的错误事实。知识库 RAG 已有 14 条资料问题初步验收（Top-1 12/14、Top-3 14/14、0 无引用），旧软知识 RAG 与工具选择还缺固定评测集。

评测建立后，权重、Prompt 和模型升级才有客观依据。

## 15. 面试追问与一分钟回答

### 15.1 这个 Agent 和普通聊天机器人有什么区别

**回答：**这个项目里的 AI 不是直接把问题交给大模型回答，而是一个受业务约束的 Agent。请求进入 `AgentController` 后，由 `AgentGraphWorkflow` 执行。默认链路是“路由 → 顾问子 Agent → 模型选工具（含 RAG 工具）”：规则先拦截人工/寒暄并判断是否有业务信号，其余进入 `advisorAgent`，由模型通过 Spring AI Tool Calling 自主调用场所/团购、约球、装备、平台规则与 `retrieveKnowledge` 知识检索工具；工具查出的真实卡片和引用登记到 `AdvisorTurn`，由 `persistAnswer` 统一落库。旧的四路确定性链路（并行查询 → 软知识 RAG → 评分 → 模型选卡 → 校验）保留，可用 `advisor-enabled=false` 回退。无论哪条路径，价格、库存、时段等事实只来自真实业务数据，资料结论必须带引用。

### 15.2 为什么不把全部聊天历史直接交给模型

**回答：**全部拼接历史会带来 token 增长和状态污染，例如上一轮查今晚场馆，下一轮点击“预约规则”，旧的时间和场馆条件可能被错误继承。项目用 `AgentRequirementService` 把球类、日期、时间、预算、距离、水平和偏好结构化保存在 Redis。本轮先识别 Command，再按字段合并或清空状态，只有低置信度口语才调用模型提取 JSON。这样历史不再是一段不可控文本，而是工具可以直接使用、能够覆盖和验证的业务状态。

### 15.3 项目的短期记忆和长期记忆保存在哪里

**回答：**单次请求的工作记忆保存在 `AgentGraphRunContext`，只在 Graph 执行期间存在；跨轮的结构化需求保存在 Redis，例如球类、预算、时间和 focus 锚点，默认约一小时 TTL。登录用户的会话和消息长期保存在 MySQL 的 `agent_conversation`、`agent_message`；游客由 HttpOnly 匿名 Cookie 关联 Redis 会话，保留约七天。外部知识分两类：Milvus + PostgreSQL 中的 29 份条款/协议/规则（知识库 RAG）和博客/评价/心得（软知识 RAG），都不等于用户记忆。项目暂时没有自动把历史总结成用户语义画像，这属于后续能力。

### 15.4 如何防止大模型幻觉

**回答：**分三层护栏。工具层：卡片与引用只由真实工具和知识库返回并登记在 `AdvisorTurn`，模型不能直接写数据库或凭空造卡；旧路径还保留 `cardsForModel` 白名单、`selectedCardIds` 协议与 `validateSelection` 校验。知识层：`retrieveKnowledge` 只接受用户原话或原文子串，实体过滤下推到 Milvus，0.35 证据门禁、同节去重、整轮连续编号 `ref-001…`；模型漏调检索时服务端补检索并按证据重答，输出前清洗本轮不存在的 `[ref-xxx]`。体验层：模型不可用/出错时回退旧链路、确定性排序或返回道歉文案，工具超时返回空结果，而不是编造。

### 15.5 项目中的 RAG 是怎么实现的

**回答：**项目有两套 RAG。主链路是知识库 RAG：29 份平台 PDF 离线切父块（PostgreSQL `parent_chunks`）与 500/50 子块（Milvus `hbadminton_kb`，DashScope `text-embedding-v4` 1024 维 + 服务端 BM25 sparse）；检索先做实体过滤（业务编码/数值主键下推），dense 与 BM25 各 20 路 RRF(k=60) 融合，`qwen3.7-text-rerank` 精排，按父块去重回查 PG，0.35 门禁后输出 Top-5 citations，模型通过 `retrieveKnowledge` 工具调用并标注 `[ref-00x]`，前端可点击引用打开 PG 全文并定位高亮。另一套是旧推荐链路的软知识 RAG（`AgentRagService`）：实时收集博客/评价/心得，词片段 0.3 + Embedding 余弦 0.7，绑定 `targetCardIds` 按卡片取 Top-3，Redis 缓存向量，Embedding 失败退化关键词。顾问默认路径目前只用知识库 RAG，软知识待工具化。

### 15.6 为什么使用 Graph，而不是一个大 Service 方法

**回答：**两条路径各有取舍。默认的顾问子 Agent 适合工具组合与复合问句（“推荐顺便问质保”可在一轮内先查卡片再查条款），但依赖模型工具调用稳定性、耗时更高；旧 Graph 把需求、并行查询、评分、选卡、持久化显式拆节点，便于超时降级、单测与回退。我们用 `hm.agent.advisor-enabled` 保留双路径：默认走顾问子 Agent，异常或效果回归时可一行切回旧确定性图；两条路径共用 `persistAnswer` 单一出口与 SSE 阶段进度。

### 15.7 SSE 是如何建立的

**回答：**前端使用 `fetch` POST JSON 到 `/api/agent/chat/stream`，因为原生 `EventSource` 不方便携带请求体和认证头。Nginx 关闭 `proxy_buffering` 和缓存，把连接转发给 Spring MVC。Controller 返回超时 120 秒的 `SseEmitter`，Service 在虚拟线程中运行 Graph：先发 `conversation`，节点/工具进度发 `stage`，知识检索命中发 `citations`，完成发 `done`（旧推荐链路还会发 `cards`），异常发 `error`。前端通过 `ReadableStream.getReader()` 与 `TextDecoder` 按 SSE 空行协议解析，`done` 是唯一可信最终结果。目前是阶段级流式，不是模型逐 token 流式。

### 15.8 这是不是多 Agent，是否使用了强化学习

**回答：**不是多 Agent，也没有强化学习。默认路径是一个顾问子 Agent（节点内的 ReAct 式工具调用循环），旧路径是一个确定性 Graph；不存在多个拥有独立目标、记忆和协商协议的 Agent 集群，也没有奖励模型、轨迹采样或策略更新。`AgentRecommendationScorer` 是人工权重构成的确定性评分器。

### 15.9 你会如何评估这个 Agent

**回答：**分层评估：意图与需求抽取看球类/预算/时间/Command 的准确率；工具层看工具选择、卡片是否真实、工具超时/失败率与补检索兜底次数；知识检索用固定 14 条资料问题的 Top-1/Top-3 与无引用率（当前 12/14、14/14、0）；引用层看未知 `[ref]` 清洗、引用定位是否命中正确章节；旧链路另看非法 `cardId` 率与确定性降级率；最后统计端到端 P50/P95、模型失败率与 SSE 完成率。这样才能判断问题发生在路由、工具、检索还是生成阶段。

### 15.10 如何解释项目的 GSSC 上下文工程

**回答：**项目没有单独的 `ContextBuilder` 类，但实现了一条分布式 GSSC。Gather 由需求服务、会话服务、业务工具、知识库检索（Milvus+PG）和旧链路的软知识收集当前问题、历史状态、真实候选与证据；Select 在默认路径由模型在工具清单中选择调用，在旧路径按 Command/意图/业务过滤/TopK/评分选择；Structure 使用 `AgentRequirement`、`AgentCard`、`AdvisorTurn` 与 JSON 协议组织上下文；Compress 用结构化记忆替代原始历史，顾问路径限制单轮 6 卡/8 引用，旧路径限制 24 候选/Top3 证据/白名单字段。核心是让不同来源具有明确优先级并保护硬事实，而不是单纯缩短 Prompt。

## 16. 推荐源码阅读顺序

1. [AgentController.java](../../backend/src/main/java/com/hm/badminton/controller/agent/AgentController.java)：HTTP 与 SSE 入口（含文档预览接口）。
2. [AgentGraphWorkflow.java](../../backend/src/main/java/com/hm/badminton/service/agent/graph/AgentGraphWorkflow.java)：先看当前拓扑：`routeIntent → advisorAgent / 回退四路图 → persistAnswer`。
3. 默认顾问路径：[AgentAdvisorService.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentAdvisorService.java)、[AdvisorBusinessTools.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorBusinessTools.java)、[AgentKnowledgeTool.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentKnowledgeTool.java)、[AdvisorTurn.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AdvisorTurn.java)、[AgentLlmIntentRouter.java](../../backend/src/main/java/com/hm/badminton/service/agent/advisor/AgentLlmIntentRouter.java)。
4. 路由与入口：[AgentIntentRouter.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentIntentRouter.java)、[AgentServiceImpl.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java) 的 `routeIntent` / `advisorAgent` / `persistAnswer`。
5. 需求记忆：[AgentRequirementService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementService.java)、[AgentRequirementModelExtractor.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementModelExtractor.java)。
6. 知识库 RAG：[KnowledgeRetriever.java](../../backend/src/main/java/com/hm/badminton/rag/KnowledgeRetriever.java)、`KnowledgeEntityResolver`、`MilvusSearchClient`、[ParentChunkRepository.java](../../backend/src/main/java/com/hm/badminton/rag/ParentChunkRepository.java)、`AgentKnowledgeDocumentService`；语料脚本在离线目录 `rag-corpus-v2/`。
7. 原文预览：[knowledgePreview.ts](../../frontend/src/utils/knowledgePreview.ts)、[AgentKnowledgeDocumentModal.vue](../../frontend/src/components/AgentKnowledgeDocumentModal.vue)。
8. 旧推荐链路：[AgentRecommendationScorer.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRecommendationScorer.java)、[AgentRagService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java)（软知识）、`AgentServiceImpl` 的 `dispatchTools`/`cardsForModel`/`validateSelection`。
9. 前端与部署：[client.ts](../../frontend/src/api/client.ts)、[Nginx 配置](../../deploy/production/nginx/hm-badminton.conf)。

## 16. 推荐源码阅读顺序

1. [AgentController.java](../../backend/src/main/java/com/hm/badminton/controller/agent/AgentController.java)：确认 HTTP 和 SSE 入口。
2. [AgentServiceImpl.chatStream](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java)：理解异步执行和事件发送。
3. [AgentGraphWorkflow.java](../../backend/src/main/java/com/hm/badminton/service/agent/graph/AgentGraphWorkflow.java)：先画出节点图。
4. [AgentRequirementService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRequirementService.java)：理解结构化需求如何跨轮合并。
5. [AgentServiceImpl.dispatchTools](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java)：理解意图如何映射到工具分支。
6. `service/agent/tools` 目录：确认每类硬事实来自哪里。
7. [AgentRagService.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRagService.java)：追踪文档收集、缓存、混合检索和 TopK。
8. [AgentRecommendationScorer.java](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentRecommendationScorer.java)：理解候选为什么这样排序。
9. [cardsForModel](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java) 和 [validateSelection](../../backend/src/main/java/com/hm/badminton/service/agent/impl/AgentServiceImpl.java)：理解防幻觉闭环。
10. [client.ts](../../frontend/src/api/client.ts) 与 [Nginx 配置](../../deploy/production/nginx/hm-badminton.conf)：从浏览器反向追踪 SSE。

## 17. 练习题

### 17.1 入门练习

1. 用户输入“明天晚上 8 点，200 元以内，离我 5 公里找羽毛球馆”，列出 `AgentRequirement` 应得到的字段。
2. 用户下一轮点击“查看预约规则”，说明哪些字段应保留、哪些字段不应参与本轮查询。
3. 沿 Graph 记录该请求经过的节点；再切到 `advisor-enabled=false` 指出旧回退链路的三个并行分支。
4. 解释为什么场所查询与该场所商品查询不能完全并行。

### 17.2 RAG 练习

1. 构造“适合刚学羽毛球的人”和“新手友好”的例子，对比关键词与语义召回。
2. 修改一条博客内容，观察 SHA-256 Key 和 Redis Embedding 缓存如何变化。
3. 模拟 EmbeddingModel 异常，验证系统是否退化为 lexical 检索。
4. 构造与候选无关的高相似度博客，检查实体绑定能否阻止错误证据进入卡片。
5. 用 `GET /agent/knowledge/documents/EQ-0001` 对照引用条目，验证 `sectionPath` 定位与摘录高亮；再故意改写检索 query，确认工具会回退用户原话。
6. 让模型跳过 `retrieveKnowledge` 问一个资料型问题，观察服务端补检索与证据门禁重答是否生效。

### 17.3 稳定性练习

1. 将一个工具延迟超过 5 秒，观察该分支超时后其他分支是否仍能返回。
2. 让模型返回不存在的 `cardId`，验证 `validateSelection` 和本地降级。
3. 开启 Nginx 缓冲，再对比 SSE 阶段消息的到达时间。
4. 页面请求过程中主动离开，观察后端是否继续执行，并设计 `AbortController` 和取消信号。
5. 模拟 PG 超时或 Milvus 不可用，确认 `retrieveKnowledge` 返回空引用、回答为“没查到”且没有编造 `[ref]`。

### 17.4 架构练习

1. 设计 `ContextPacket` 的优先级和 token 配额，输出一次请求的上下文快照。
2. 为 `VIEW_BOOKING_RULES` 增加自动化回归测试，保证不继承场馆推荐条件。
3. 构建 30 条标准问题，分别评估需求抽取、工具路由、RAG 召回和非法 ID 率。
4. 对比默认顾问子 Agent 与 `advisor-enabled=false` 旧链路的耗时、回答差异与回退条件，说明为什么保留双路径。
5. 说明知识库 RAG 为什么必须做实体下推；如果语料补上 `sport` 元数据，14 条验收的 Top-1 预期如何变化。

## 18. 总结

约个球 Agent 的核心价值不是“接入了大模型”，而是完成了下面这条可信链路：

```text
Command/自然语言
  -> 规则优先、模型兜底的需求结构化与路由（人工/寒暄规则拦截，模糊消息模型判定）
  -> Redis/MySQL 会话与结构化记忆
  -> Spring AI Alibaba Graph 编排
  -> 默认：顾问子 Agent（模型通过 Tool Calling 自主选工具）
       ├ 业务工具：场所/团购、约球、装备、平台规则 → 真实卡片
       └ 知识库 RAG 工具 retrieveKnowledge → Milvus+PG → citations（可点开原文）
  -> 护栏：实体推断、证据门禁、补检索、未知引用清洗、超时/异常降级
  -> 可选回退：旧确定性链路（并行查询 → 软知识 RAG → 评分 → 模型选卡 → 校验）
  -> persistAnswer 统一落库
  -> SSE 返回阶段、citations 与最终结果
```

从高级 Agent 知识看，项目已经实践了记忆、上下文工程、工具调用（Tool Calling）、Graph 编排、知识库 RAG（离线切块 + 向量/BM25 + 精排 + 引用）、防幻觉护栏和阶段流式交互；通信协议标准化（MCP/A2A）、多 Agent 协作、记忆巩固、软知识工具化、Agentic RL 和系统化评测仍属于后续升级方向。
