# 任务看板

> 集成基线：`c62e66d`（`feature/agent-rag-recommend-p3-graph`）
> 维护者：**仅主控 Agent**。开发会话只在 `tasks/<TASK-ID>.md` 末尾追加自己的交付记录。

## 一、任务调度表

| 任务ID | 开发内容 | 当前进度 | Git 分支 | Worktree 路径 | 允许修改范围 | 前置依赖 | 验收标准 | 状态 |
|---|---|---|---|---|---|---|---|---|
| TASK-001 | Java 侧 RAG 检索实现，实现 `IAgentKnowledgeRetriever` | 未开始（接缝已就位，实现数=0） | `feat/agent-rag-retriever` | `D:\Program\java\hm\hm-badminton-worktrees\rag-retriever` | `backend/src/main/java/com/hm/badminton/rag/**`（新建）、`service/agent/impl/AgentKnowledgeRetriever.java`（新建） | 无（基线已含接缝） | 14 条验收 query 带实体过滤 Top-1 ≥ 13/14；`*Agent*` 测试全绿；Bean 缺失时降级不变 | 🔵 就绪 |
| TASK-002 | 前端渲染 `citations` | **已完成并集成**（`78276ce`/`44ae247` → merge `c610460`） | `feat/frontend-rag-citations` | `D:\Program\java\hm\hm-badminton-worktrees\frontend-citations` | `frontend/src/**` | 无 | `npm run build` 通过；答案区显示出处卡片；无 citations 时渲染与现在一致 | ✅ 已集成 |
| TASK-003 | 三项决策落地：`claim` 意图去留、产品手册挂载、`recommend→rag_qa` 回跳 | 待决策 | 主控直接做（不单开分支） | 原项目目录 | `service/agent/**` | TASK-001（验证需要真实检索） | 决策记入 `decisions.md`；相关单测更新 | ⚪ 待定 |
| TASK-004 | `place.place_rank` 稳定化，消除档位靠搜索位次推断的风险 | 待评估 | `fix/place-rank-stable` | 未创建 | `place` 相关 entity/mapper/`schema.sql` | 无 | 档位不再依赖返回顺序；场馆绑定回归通过 | ⚪ 待评估 |
| TASK-005 | 集成验收：合并 001/002，跑全量回归，出集成报告 | 待 001/002 | 主控直接做 | 原项目目录 | 无新增改动 | TASK-001、TASK-002 | 全量测试 + 5 条冒烟 + 14 条检索验收 | ⚪ 阻塞 |
| TASK-006 | 语料真实性替换（技术参数、质保条款） | 待素材 | 待定 | 未创建 | `rag-corpus-v2/`（离线区，非本仓库） | 需真实商品资料 | 含量化参数的断言全部来自真实资料 | 🔴 上线前阻塞 |

图例：🔵 可立即并行　🟡 进行中　⚪ 待定/阻塞　🔴 必须上线前完成

## 二、并行可行性

| 组合 | 是否可并行 | 原因 |
|---|---|---|
| TASK-001 ∥ TASK-002 | ✅ 可 | 后端新建 `rag` 包 vs 前端 `src/`，零文件重叠 |
| TASK-001 ∥ TASK-004 | ⚠️ 不建议 | 004 改档位会影响已验收的场馆绑定，需单独回归窗口 |
| TASK-001 → TASK-003 | 顺序 | 003 的验证依赖真实检索 |
| TASK-005 | 最后 | 汇聚点 |

**推荐并行度：2 个开发会话。**

## 三、依赖 DAG

```
TASK-001 (Java 检索) ──┐
                       ├──→ TASK-003 (决策) ──┐
TASK-002 (前端引用) ───┘                      ├──→ TASK-005 (集成验收)
                                              │
TASK-004 (place_rank) ────────────────────────┘

TASK-006 (语料替换) ── 独立，仅受「真实资料到位」约束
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
