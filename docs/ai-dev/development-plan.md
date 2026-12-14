# 开发计划与当前进度

> 基线 Commit：`c62e66d`（集成分支 `feature/agent-rag-recommend-p3-graph`）
> 更新于 2026-12-14

## 一、原始需求（不变量）

在「约个球」平台内做一个能推荐场馆/团购/装备/约球、并回答场馆与商品条款问题的 AI 助手。
硬约束：**事实性数据只能来自业务工具与数据库，模型不得编造**；每条知识型回答必须可追溯。

## 二、已完成（不重做）

### 2.1 图与业务链路（本轮，3 个提交）

| 提交 | 内容 |
|---|---|
| `b4d424a` | 意图路由与知识检索接缝（`AgentRouteIntent`/`AgentIntentRouter`/`IAgentKnowledgeRetriever` 等 6 新文件） |
| `1470c9a` | 约球场地级绑定 + 跨轮焦点字段 + citations 响应字段 + RAG 配置项 |
| `f9e557d` | 图拓扑四路分流、约球按场地扇出、`enrichKnowledge` 降级、focus 锚点写入 |

### 2.2 知识库离线侧（Python，已完成并验收）

- 语料 29 份 PDF / 188 页 / 16.6 万字符：商品 18/18、场馆 8/8、SKU 6/6
- 入库：`rag_documents` 29 行、`parent_chunks` 965 行、Milvus 1000 行子块
- 14 条验收 query：无过滤 Top-1 12/14、Top-3 14/14；**带实体过滤 Top-1 14/14**
- 修掉 6 个会导致「引用指错条款」的隐性缺陷（SimHei 缺字形、释义表套方括号、FAQ 标题被逗号误杀、附件标题被吞、时段硬编码、父块误并）

### 2.3 秒杀 v2（历史任务，已合入 main）

`codex/seckill-three-mq` 已通过 PR#2 合入，worktree 仍在 `hm-badminton-seckill-v2`，与本轮无关，勿动。

## 三、尚未完成

| 优先级 | 任务 | 阻塞点 |
|---|---|---|
| P0 | Java 侧 RAG 检索实现（TASK-001） | `IAgentKnowledgeRetriever` **零实现 Bean**，rag_qa 除预约规则外全走「没查到」 |
| P1 | 前端 citations 渲染（TASK-002） | 后端字段与 SSE 已就绪，前端无分支，引用对用户不可见 |
| P1 | 三项业务决策（TASK-003） | `claim` 意图去留、产品手册挂载方式、`recommend → rag_qa` 是否回跳 |
| P2 | `place.place_rank` 稳定化（TASK-004） | `place` 缺稳定档位字段，档位靠搜索位次推断，顺序变则绑定互换 |
| P0（上线前） | 语料真实性替换（TASK-006） | 技术参数与质保条款是编造的，**对外承诺风险** |

## 四、路线图

```
现在 ──┬─ TASK-001 Java 检索 ──┬─ TASK-003 决策落地 ── TASK-005 集成验收
       │                        │
       └─ TASK-002 前端引用 ────┘
       
       TASK-004 place_rank（独立，P2）
       TASK-006 语料替换（独立，需真实资料，上线前）
```

## 五、本轮并行方案

**建议同时开 2 个开发会话**（001 + 002），文件零重叠：

- 001 只碰 `backend/src/main/java/com/hm/badminton/rag/**`（新建包）+ 实现 1 个类 + pom/yml 提建议
- 002 只碰 `frontend/src/**`

003 / 004 不并行的原因：003 需要 001 落地后才能验证决策效果；004 涉及 `place` 表与 `VenueItemMapper`，
与 001 的 PG/Milvus 侧无交集但优先级低，且改档位会影响已验收的场馆绑定，需要单独回归。

## 六、验收口径（沿用已跑通的标准）

| 项目 | 门槛 |
|---|---|
| 后端 agent 单测 | `mvn test -Dtest='*Agent*'` 全绿，52 基线不得下降 |
| 检索验收 | 14 条 query 带实体过滤 Top-1 ≥ 13/14，Top-3 = 14/14 |
| 前端构建 | `npm run build` 通过 |
| 回归 | 推荐链路 5 条冒烟（闲聊/人工/知识/规则/装备+跨轮追问）行为不变 |
