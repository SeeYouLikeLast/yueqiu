# 集成报告

> 状态：**进行中**（本轮并行任务尚未开始）。每次合并后由主控 Agent 更新本文件。
> 只记可验证的事实：Commit ID、真实测试输出、冲突解决方式。**不采信开发会话的自述**。

## 一、本轮（P3 图改造）已完成的验证

| 提交 | 内容 | 验证 |
|---|---|---|
| `b4d424a` | 意图路由与知识检索接缝（6 新文件） | `AgentIntentRouterTest` 8 条 |
| `1470c9a` | 场地绑定 + 焦点字段 + citations 字段 + RAG 配置 | `ActivityAgentToolTest` +2 条 |
| `f9e557d` | 图四路分流 + 按场地扇出 + 降级 + focus 写入 | `AgentGraphWorkflowTest` 拓扑断言 |

**合并前全量回归**：`mvn test -Dtest='*Agent*'` → Tests run: 52, Failures: 0, Errors: 0, BUILD SUCCESS。

**冒烟（本地 8089，5 条）**：

| 输入 | 落到的路径 | 结果 |
|---|---|---|
| 你好 | chitchat | 固定话术，无卡片 |
| 我要投诉你们推荐的场地 | human | 人工话术 + 日志 `agent.handoff`，无假工单号 |
| 羽毛球拍拉多少磅合适 | rag_qa | 无检索器 → 如实「没查到」 |
| 预约规则是什么 | rag_qa | 平台规则原文（无引用时的专用兜底） |
| 推荐一款300元以内的羽毛球拍 | recommend | 真实装备卡片；同会话追问「这个球拍保修多久」正确带出商品名 |

## 二、改造前基线（2026-12-14 实测，用于对照）

在集成目录起服务（8086）跑 14 条知识验收，**检索器尚未实现**：

| 指标 | 结果 |
|---|---|
| Top-1 / Top-3 | 0/14、0/14 |
| 无引用降级 | **14/14**（全部走证据门禁，如实说没查到，无编造） |

这个基线证明两件事：①`retrieveKnowledge` 的降级路径 100% 生效；②TASK-001 合并后
若出现「有引用但文档错」才是检索质量问题，「无引用」不算回归。

**踩到的坑**：agent 限流 `rate-limit-per-minute: 10`，14 条连打必超，首轮有 4 条返回 429
被误记为失败。验收必须处理 429 退避，否则会把限流误判成功能失败。
工具：`rag-corpus-v2/_accept_backend.py`（自动退避重试，按 citations 的 entityId 判 Top-1/@3）。

## 三、并行任务（TASK-001 / TASK-002）

| 任务 | 分支 | 状态 | Commit | 审查结论 |
|---|---|---|---|---|
| TASK-001 Java 检索实现 | `feat/agent-rag-retriever` | ✅ 已集成 | `2339a36` + `899a566` → merge `e80737d` | 通过（见下） |
| TASK-002 前端引用渲染 | `feat/frontend-rag-citations` | ✅ 已集成 | `78276ce` + `44ae247` → merge `c610460` | 通过（见下） |

### TASK-001 审查记录

| 检查项 | 结论 |
|---|---|
| 改动范围 | 13 文件全在允许范围内（`rag/` 9 个新类 + 接缝实现 + 3 测试 + 自己的任务文档）；`pom.xml` / `application.yml` / DTO / 图状态键 / 前端 **零改动** |
| 过滤下推 | 实体条件进 Milvus **每路** `search.filter`（召回阶段生效），而非召回后过滤 —— 这是同构语料下 Top-K 不被挤占的前提 |
| 实体解析 | `entity_id` 存的是数据库数值主键（`3`/`13`/`26`/`GLOBAL`），先经 PG `rag_documents` 解析再下推；解析不到只留 `entity_type`，**不猜数值**（VN-0003↔13 非线性对应） |
| GLOBAL 处理 | 通用文档 `entity_id=GLOBAL` 无区分度，`effectiveIds()` 剔除，只留 `entity_type` 条件 |
| 降级路径 | `KnowledgeRetriever` 与接缝 `AgentKnowledgeRetriever` 双层 catch，异常只记日志返空；`@ConditionalOnProperty` 关开关即不注册 Bean |
| SQL 安全 | 全参数化 `in (?,?,…)`、只读两条固定 SQL、`queryTimeout` 显式设置；**不注册 DataSource Bean**（会顶掉 MySQL 自动配置） |
| 测试真实性 | surefire 时间戳 21:15、class 产物 21:06；新增 22 条 + 基线 34 条全绿 → 确实执行 |
| 合并后回归 | `mvn test -Dtest='*Agent*'` **58 通过 BUILD SUCCESS**（含主控补的 2 条路由守卫） |

**主控修复的两个缺陷**（均超出 TASK-001 允许范围，由主控在集成分支直接改）：

1. **意图路由漏词**：端到端只有 7/14，6 条资料型问题被判进推荐路径（`agent.route intent=recommend`，
   全文无 `step=knowledge-retrieve`）。`KNOWLEDGE_KEYWORDS` 补开胶/断了/开课/气压/混用/水平等
   领域词，`QUESTION_PATTERN` 补「谁」以覆盖「拍框断了算谁的」这类责任问句。强推荐词优先级不动，
   并加 4 条守卫测试守住误伤（「附近哪里能维修球拍」仍走推荐）。
2. **rag_qa 轮跨轮锚点丢失**：`updateFocusEntity` 只认卡片，检索问答轮没有卡片 →
   「EQ-0003 质保多久」后追问「这个保修范围包括什么」漂到 `EQ-0013`（网球拍）。
   改为卡片优先、无卡片时用首条非 GLOBAL 引用兜底（D-08）。修复后同一追问 5 条引用全部为 `EQ-0003`。

### 端到端 14 条验收（集成后实测，`_accept_backend.py` → 8089）

| 指标 | 改造前基线 | 集成后 |
|---|---|---|
| Top-1 | 0/14 | **12/14** |
| Top-3 | 0/14 | **14/14** |
| 无引用降级 | 14/14（无检索器） | **0 条** |
| 推荐链路回归 | — | 3 条冒烟均有卡片、0 引用（未被补词误伤） |

未达 Top-1 ≥13/14 门槛 1 条，两条偏差均为**跨运动同构干扰**，不是路由或检索实现缺陷：

| # | query | 实际 Top-1 | 期望 | 原因 |
|---|---|---|---|---|
| 2 | 新手拍能拉多少磅 | EQ-0013（网球拍） | EQ-0001 | 「拍」不区分球类，语料 6 种球拍条款文字同构 |
| 3 | 球鞋开胶了怎么处理 | EQ-0008（足球鞋） | EQ-0002 | 「球鞋」不区分球类，同上 |

两者 Top-3 均命中正确文档，可由精排后的模型选择或跨轮 focus 消解。**不能靠在检索里加运动偏好修**：
同一会话里 `sportCodes=badminton` 也会问「足球打多少气压」，按请求球类过滤会误杀 #8/#10。
真正的解是给语料加 `sport` 元数据并按**问句里点名的球类**过滤，属新增能力（见 TASK-007）。


### TASK-002 审查记录

| 检查项 | 结论 |
|---|---|
| 改动范围 | 仅 `App.vue` + `styles.css` + 自己的任务文档，未碰 `api/**`、`package.json`、后端 |
| 冻结契约 | `AgentKnowledgeCitation` 字段逐字一致，未改名未加字段 |
| 注入安全 | `escapeHtml` 全量转义后才恢复粗体/列表；`[ref-00x]` 必须在本轮 citations 集合内才转徽标，正则约束编号形态 |
| 无出处等价性 | `refIds` 为空时 `linkAgentCitationRefs` 直接返回原串 → 正文 HTML 与改造前逐字节一致；出处块是气泡外兄弟节点且 `v-if` 长度判断，存量对话 DOM 不变 |
| 删除行审计 | 5 行均为必要签名/结构演进（加 citations 参数、合并 v-if 容器），无削弱既有逻辑 |
| 构建 | 独立复跑 `npm run build` 通过，产物 hash（`index-Ds_R5k78.js`）与交付记录一致 → 测试真实执行 |
| 合并后回归 | 后端 `mvn test -Dtest='*Agent*'` **52 通过 BUILD SUCCESS**；前端 build 通过 |

**遗留**：功能此刻用户还看不到 —— 前端已能渲染，但后端 `citations` 始终为空（TASK-001 未完成）。
属于预期内的半成品状态，不是缺陷。

## 四、代码审查清单（每任务合并前逐项过）

- [ ] 改动文件是否都在任务文档的「允许修改范围」内
- [ ] 是否有无关重构、格式化噪音、重复实现
- [ ] 是否改了冻结清单里的公共契约（`pom.xml` / `application.yml` / DTO / 图状态键）
- [ ] 异常处理：外部依赖失败是否降级而非抛出
- [ ] 并发安全与资源释放（流、连接、线程池）
- [ ] 测试是否真实执行（看 surefire 报告时间戳，不看自述）
- [ ] 是否影响已验收的功能（推荐链路、场馆绑定、预约规则）
- [ ] 是否泄露密钥

## 五、合并记录

| 时间 | 分支 | 方式 | 合并提交 | 冲突 | 合并后验证 |
|---|---|---|---|---|---|
| 2026-12-14 21:15 | `feat/frontend-rag-citations` | `--no-ff`（集成分支已在其后加过提交，非直线） | `c610460` | 无 | 后端 52 通过 + 前端 build 通过 |
| 2026-12-14 21:40 | `feat/agent-rag-retriever` | `--no-ff`（同上，非直线） | `e80737d` | 无（新增文件，零重叠） | 后端 58 通过；端到端 14 条 Top-1 12/14、Top-3 14/14 |

## 六、遗留风险

1. 语料技术参数与质保条款为编造内容（TASK-006，上线前阻塞）。
2. `place` 表缺稳定 `place_rank`，档位靠搜索位次推断（TASK-004）。
3. `humanHandoff` 只落日志、无工单表。
4. 跨运动同构文档：语料无 `sport` 元数据，2 条验收问题只能靠 Top-3 + 模型/focus 消解（TASK-007）。
5. 检索每问 2~3 次外调（嵌入 + Milvus + 精排）无缓存；PG 未池化（按需建连，单轮两次查询）。
6. `mvn` 增量编译可能残留 ECJ 错误产物，报 `Unresolved compilation problems` 时先 `mvn clean`。
4. 本机 JDK 25，项目 `java.version=21`；团队统一前不要引入 22+ 语法。

## 七、2026-12-21 TASK-009 / TASK-010 集成验证

| 任务 | 分支 | 合并 | 验证 |
|---|---|---|---|
| TASK-009 质保追问移后 | `feat/agent-warranty-followup` | `93f177d` → `6fc0279`（`--no-ff`，无冲突） | 首页 4 条、推荐装备置顶；推荐出装备后 quickReplies 出现「这款装备质保多久？」；量词指代（这件/这款/…）进入 focus；后端 64、前端 83 vitest + 8 node、build 通过 |
| TASK-010 顾问子 Agent 范式 | `feat/agent-advisor-subagent` | `d34d3e5` → `a0d2cb5`（`--no-ff`，无冲突） | 全量后端 276 测试通过（新增 4 个测试类 + 图/路由测试）；`_accept_backend.py` 端到端 **Top-1 12/14、Top-3 14/14、0 条无引用**（与旧链路基线一致，#2/#3 仍为跨运动同构 TASK-007）；`advisor-enabled=false` 实例实测回退 `rag_qa/recommend` 正常 |

**TASK-010 端到端实测（真实 qwen-plus + Milvus/PG，非单测）**

- 多轮：`推荐新手装备`（1 张 equipment 卡、quickReplies 含「这款装备质保多久？」）→ 同会话 `这款装备质保多久？` → 日志 `focus=product:1`，检索 `expr=entity_id == "1" and entity_type == "product"`，5 条 citations 全为 EQ-0001，答案带 `[ref-001]` 等。
- 复合问句：`推荐300以内的羽毛球拍，顺便说下质保多久` → 卡片 `轻羽 5U` + 5 条 citations 全为 EQ-0001（修复前实体未下推时引到 EQ-0012 等别的商品）。
- 资料问答：`EQ-0003 质保多久` SSE 事件含 `citations` 且 `done.citations` 5 条；`通勤馆几点开门`、`开场前 3 小时退能退多少` 等 12/14 Top-1。
- 模糊消息：`今天心情不好` / `随便聊聊` → `agent.route.llm intent=chitchat` → 固定话术，未调用任何业务工具。
- 失败降级：模型未调用 `retrieveKnowledge` 的资料问句由服务端补检索并重答（第 11 条验证）；工具异常返回空结果并如实说明；未发现假引用（输出前清洗未知 `[ref]`）。

**环境备注**：本机 AMap Key 在测试时返回 `INVALID_USER_IP (10005)`（外部 Key 白名单问题），所以场所/约球工具只做了单测与失败降级实测，未做真实高德联调；旧链路使用同一 `PlaceAgentTool`，非本次改动引入。临时服务（8088 顾问实例、8089 回退实例、5173 Vite、Chrome）验证后均已停止。

