# 迁移报告：单会话开发 → 多会话 + Worktree 并行

> 执行时间：2026-12-14
> 目标：在不丢失任何已有成果的前提下，把开发方式从「单工作目录单会话」切到
> 「主控会话 + N 开发会话 + N Worktree + GitLens」，本轮不重写业务代码。

## 一、迁移前的真实状态

| 项目 | 迁移前 |
|---|---|
| 仓库路径 | `D:\Program\java\hm\hm-badminton` |
| 远程 | `https://github.com/SeeYouLikeLast/yueqiu.git`（origin） |
| 远程主分支 | **`main`**（无 `master`，历史文档写的 master 实指 main） |
| 当前分支 | `feature/agent-rag-recommend-p3-graph` |
| 分支起点 | `2caa171`，与 `main` / `origin/main` **完全同点**（分支刚建，尚无提交） |
| 未提交改动 | 12 改 + 6 新增，共 +804/−68，全在工作区，暂存区为空 |
| 已有 worktree | `D:\Program\java\hm\hm-badminton-seckill-v2` → `codex/seckill-three-mq`（秒杀，已合入 main） |
| 已有其他分支 | `feature/agent-card-polish-docs`（已通过 PR#1 合入） |
| 敏感信息 | 未提交改动全文扫描 password/secret/apikey/token：**无命中** |

结论：当前功能分支等于 main，**此前这轮图改造的全部成果都还是未提交状态**，这是最大的风险点。

## 二、成果保护（已完成）

| 保护措施 | 标识 | 说明 |
|---|---|---|
| 备份分支 | `backup/agent-rag-p3-graph-20261214` → `2caa171` | 保护分支起点（等同 main） |
| 未提交快照 | `wip/agent-graph-20261214` → `6238698` | `git stash create` 生成的完整快照，含 12 个改动文件；**不含** 6 个未跟踪新文件 |
| 检查点提交 1 | `b4d424a` | 路由与检索接缝（6 个新文件在此入库，补齐快照缺口） |
| 检查点提交 2 | `1470c9a` | 领域层：场地绑定 + 焦点字段 + citations + 配置 |
| 检查点提交 3 | `f9e557d` | 图拓扑 + 节点业务 + 图测试 |
| 提交前测试 | — | `mvn test -Dtest='*Agent*'`：**52 通过**，BUILD SUCCESS |

**恢复方式**（任一）：

```bash
# 回到迁移前状态（工作区改动形态）
git checkout wip/agent-graph-20261214 -- .
# 或回到分支起点
git reset --hard 2caa171      # 会丢 3 个检查点提交，慎用
```

## 三、集成分支决策

**复用 `feature/agent-rag-recommend-p3-graph` 作为本轮集成分支**，不新建 develop。

理由：

1. 它已承载本轮全部成果（3 个检查点提交），另建集成分支就得再挪一次代码，纯增风险。
2. 它与 `main` 同点，没有历史分叉，将来合回 main 是 fast-forward 语义，不存在复杂冲突。
3. 项目历史上没有长期 develop 分支，现在为迁移而强建一个，等于凭空多一层需要维护的基线。

长期 develop 的事，等本轮稳定后再评估。

## 四、迁移后结构

```
GitHub  main ──────────────────────────────┐（需人工确认才合）
                                            │
本地 D:\Program\java\hm\hm-badminton          │
  feature/agent-rag-recommend-p3-graph ←── 集成分支（主控工作目录）
    ├── feat/agent-rag-retriever      → D:\Program\java\hm\hm-badminton-worktrees\rag-retriever
    └── feat/frontend-rag-citations   → D:\Program\java\hm\hm-badminton-worktrees\frontend-citations

（独立，勿动）D:\Program\java\hm\hm-badminton-seckill-v2 → codex/seckill-three-mq
```

只有一个 Git 仓库对象库（worktree 是引用同一 `.git`），没有重复 clone。

## 五、上下文持久化

新建：

- `AGENTS.md`（根目录）：AI 开发规范、分支模型、worktree 约定、提交规范、环境隔离、职责边界
- `docs/ai-dev/architecture.md`：架构导航（指向已有文档，不重复写）
- `docs/ai-dev/development-plan.md`：原始需求、已完成、未完成、路线图、验收口径
- `docs/ai-dev/task-board.md`：调度表、并行可行性、DAG、接口冻结清单
- `docs/ai-dev/interface-contracts.md`：检索接缝、DTO、状态键、焦点字段、HTTP/SSE、数据层约定
- `docs/ai-dev/decisions.md`：D-01~D-07 技术决策及否决理由
- `docs/ai-dev/migration-report.md`：本文件
- `docs/ai-dev/integration-report.md`：集成报告（待 TASK-005 填充）
- `docs/ai-dev/tasks/TASK-001.md`、`TASK-002.md`：具体任务规格

复用（未改动）：`docs/约个球AI助手当前业务逻辑.md`、`docs/约个球AI助手Agent实施规划.md`、
`docs/项目功能与接口总览.md`、`docs/数据存储分工-MySQL-Redis-MinIO.md` 等。

分工原则：架构与业务解释继续用原文档；`docs/ai-dev/` 只放**协作层**（谁在做什么、契约是什么、为什么这么决策）。

## 六、WorkBuddy 调度能力实测

| 能力 | 实际支持情况 |
|---|---|
| 自动创建独立 UI 会话 | ❌ 不支持。会话由用户在 WorkBuddy 侧手动新建 |
| 指定独立工作目录 | ✅ 支持（用户新建会话时选择工作目录 / 我在子代理提示词里指定绝对路径并强制 `cd`） |
| 多会话同时运行 | ✅ 支持（多个独立会话可并行；本会话内也可并行派发子代理） |
| 主控向其他会话派任务 | ⚠️ 半自动：可生成完整提示词，由用户复制启动；本会话内可用子代理并行执行 |
| 获取执行状态 | ✅ 通过真实 Git 提交 + 交付记录文件，**不依赖开发会话自述** |

因此采用**混合方案**：能自动的（分支、worktree、提示词、审查、合并）我全做；
需要平台的（新开 UI 会话）由用户一键复制启动。清单见 `docs/ai-dev/tasks/`。

## 七、后续禁止事项（本轮迁移已确认）

- 不重新 clone、不从零开发、不重复实现已完成功能
- 不做与迁移无关的业务重构
- 不把集成分支合入 `main`、不 push，除非人工明确确认
- 不删除 `backup/*` 与 `wip/*` 引用，除非人工确认
