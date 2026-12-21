# 任务看板

> 集成基线：`c62e66d`（`feature/agent-rag-recommend-p3-graph`）
> 维护者：**仅主控 Agent**。开发会话只在 `tasks/<TASK-ID>.md` 末尾追加自己的交付记录。

## 一、任务调度表

| 任务ID | 开发内容 | 当前进度 | Git 分支 | Worktree 路径 | 允许修改范围 | 前置依赖 | 验收标准 | 状态 |
|---|---|---|---|---|---|---|---|---|
| TASK-001 | Java 侧 RAG 检索实现，实现 `IAgentKnowledgeRetriever` | **已完成并集成**（`2339a36`/`899a566` → merge `e80737d`）；主控补路由词与 rag_qa 锚点 | `feat/agent-rag-retriever` | `D:\Program\java\hm\hm-badminton-worktrees\rag-retriever` | 已交付：`rag/**` 9 类 + 接缝实现 + 3 测试 | 无（基线已含接缝） | 端到端 14 条 **Top-1 12/14、Top-3 14/14、0 降级**；`*Agent*` 58 通过；2 条偏差为跨运动同构（TASK-007） | ✅ 已集成 |
| TASK-002 | 前端渲染 `citations` | **已完成并集成**（`78276ce`/`44ae247` → merge `c610460`） | `feat/frontend-rag-citations` | `D:\Program\java\hm\hm-badminton-worktrees\frontend-citations` | `frontend/src/**` | 无 | `npm run build` 通过；答案区显示出处卡片；无 citations 时渲染与现在一致 | ✅ 已集成 |
| TASK-003 | 三项决策落地：`claim` 意图去留、产品手册挂载、`recommend→rag_qa` 回跳 | 待决策 | 主控直接做（不单开分支） | 原项目目录 | `service/agent/**` | TASK-001（验证需要真实检索） | 决策记入 `decisions.md`；相关单测更新 | ⚪ 待定 |
| TASK-004 | `place.place_rank` 稳定化，消除档位靠搜索位次推断的风险 | 待评估 | `fix/place-rank-stable` | 未创建 | `place` 相关 entity/mapper/`schema.sql` | 无 | 档位不再依赖返回顺序；场馆绑定回归通过 | ⚪ 待评估 |
| TASK-005 | 集成验收：合并 001/002，跑全量回归，出集成报告 | **已完成**（58 通过 + 推荐链路冒烟 + 14 条检索验收） | 主控直接做 | 原项目目录 | 无新增改动 | TASK-001、TASK-002 | 全量测试 + 冒烟 + 14 条检索验收 | ✅ 已完成 |
| TASK-007 | 语料加 `sport` 元数据 + 按问句点名球类过滤，消除跨运动同构干扰 | 待决策（需重建集合与全量入库） | 待定 | 未创建 | `rag-corpus-v2/` + Milvus 集合 schema | TASK-006（与真实资料一起做可省一次重建） | 验收 #2/#3 在无跨轮上下文时也能 Top-1 命中 | ⚪ 待决策 |
| TASK-006 | 语料真实性替换（技术参数、质保条款） | 待素材 | 待定 | 未创建 | `rag-corpus-v2/`（离线区，非本仓库） | 需真实商品资料 | 含量化参数的断言全部来自真实资料 | 🔴 上线前阻塞 |
| TASK-008 | 引用原文预览（点击引用/出处打开全文并定位高亮）+ 首页常见问题重排（推荐装备置顶、补质保问题） | **已完成**（主控直接做，未单开分支） | 主控直接做 | 原项目目录 | `controller/agent/**`、`rag/ParentChunkRepository`、`dto/agent/AgentKnowledgeDocument`、`service/agent/**`、`frontend/src/**` | 无 | 端到端验证：点 `[ref-001]` 打开 KB-GEN-001 并定位 2.1 质保基准；点出处条目打开 EQ-0001 并定位 10.5；首屏顺序「推荐新手装备 → 羽毛球拍质保多久 → …」 | ✅ 已完成 |

| TASK-009 | 质保追问改为推荐装备后的快捷追问；补量词指代进入 focus 锚点 | **已完成并集成**（`fix` 提交 `93f177d`，merge `6fc0279`） | `feat/agent-warranty-followup` | `D:/Program/java/hm/hm-badminton-worktrees/warranty-followup` | `AgentIntentRouter` / `AgentServiceImpl.quickReplies` / `frontend/src/App.vue` / 测试 | 无 | 首屏 4 条且推荐装备置顶；装备推荐后出现「这款装备质保多久？」；指代词进 focus；后端 64、前端 83+8 通过、build 通过 | ✅ 已集成 |
| TASK-010 | 改为「路由→子 Agent→模型选工具（含 RAG 工具）」范式 | **已完成并集成**（`d34d3e5` → merge `a0d2cb5`） | `feat/agent-advisor-subagent` | `D:/Program/java/hm/hm-badminton-worktrees/advisor-subagent` | 新增 `service/agent/advisor/**`；改 `AgentGraphWorkflow` / `AgentGraphNodeHandler` / `AgentRouteIntent` / `AgentServiceImpl` / `AgentIntentRouter` / `AgentProperties` / `application.yml`；测试 | TASK-001、TASK-009 | 模型调用 RAG 工具、多轮追问定位、复合问句同时出卡片+引用；`advisor-enabled=false` 回退旧链路；全量 276 测试通过 | ✅ 已集成 |
图例：🔵 可立即并行　🟡 进行中　⚪ 待定/阻塞　🔴 必须上线前完成

## 二、并行可行性

| 组合 | 是否可并行 | 原因 |
|---|---|---|
| TASK-001 ∥ TASK-002 | ✅ 可 | 后端新建 `rag` 包 vs 前端 `src/`，零文件重叠 |
| TASK-001 ∥ TASK-004 | ⚠️ 不建议 | 004 改档位会影响已验收的场馆绑定，需单独回归窗口 |
| TASK-001 → TASK-003 | 顺序 | 003 的验证依赖真实检索 |
| TASK-005 | 集成验收，汇聚点 | 已完成 |
| TASK-007 | 与 006 合并做 | 二者都需重建 Milvus 集合与全量入库，分两次做等于白重建一次 |

**推荐并行度：2 个开发会话。**

## 三、依赖 DAG

```
TASK-001 (Java 检索) ──┐
                       ├──→ TASK-003 (决策) ──┐
TASK-002 (前端引用) ───┘                      ├──→ TASK-005 (集成验收)
                                              │
TASK-004 (place_rank) ────────────────────────┘

TASK-006 (语料替换) ── 独立，仅受「真实资料到位」约束
TASK-007 (sport 元数据) ── 依赖 006 的重建窗口，合并一次重建最省
```

## 四、接口冻结清单（并行期间不得改）

以下由主控 Agent 持有，开发会话如需变更只能提建议：

- `IAgentKnowledgeRetriever.retrieve(...)` 签名
- `AgentKnowledgeHit` / `AgentKnowledgeCitation` 字段
- `AgentGraphState` 已有键语义
- `AgentRequirement.focusEntity*` 三个字段
- `AgentChatResponse` 结构（只允许加字段，不允许改/删）
- `pom.xml`、`application.yml`、`db/schema.sql`

## 五、状态变更记录

| 日期 | 变更 |
|---|---|
| 2026-12-14 | 建立看板；图改造 3 个检查点提交落地（`b4d424a` / `1470c9a` / `f9e557d`）；TASK-001、002 就绪 |
| 2026-12-14 | 协作文档与公共配置进基线（`d9d6dd2` / `c62e66d`）；两个 worktree 从 `c62e66d` 创建完成，TASK-001/002 进入可派发状态 |
| 2026-12-14 | TASK-002 审查通过并合入集成分支（merge `c610460`）；后端 52 通过、前端 build 通过 |
| 2026-12-14 | TASK-001 审查通过并合入（merge `e80737d`）；主控修复路由漏词与 rag_qa 锚点丢失，端到端 7/14 → 12/14（Top-3 14/14） |
| 2026-12-14 | TASK-005 集成验收完成；登记 TASK-007（sport 元数据）为待决策 |
| 2026-12-21 | 登记并完成 TASK-008：新增只读接口 `GET /agent/knowledge/documents/{docCode}` 文档全文预览；前端点击 `[ref-00x]` 与出处条目打开预览弹层并定位高亮；首页常见问题「推荐新手装备」置顶并新增「羽毛球拍质保多久」（不走受控 Command，交路由层按资料问句判定） |
| 2026-12-21 | TASK-009 完成：首屏恢复 4 条（推荐装备置顶），推荐出装备后提供「这款装备质保多久？」追问，量词指代进 focus；TASK-010 完成：新增 `advisorAgent` 子 Agent（模型选工具含 `retrieveKnowledge`），`advisor-enabled=false` 回退旧四路图 |
