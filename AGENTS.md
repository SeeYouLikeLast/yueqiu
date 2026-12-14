# AGENTS.md — AI 协作开发规范

> 本文件是所有 AI 开发会话（含主控会话）的强制入口。开始任何任务前必须先读本文件，
> 再读 `docs/ai-dev/` 下与本任务相关的文档。

## 1. 项目速览

- 仓库：`https://github.com/SeeYouLikeLast/yueqiu.git`
- 技术栈：Spring Boot 3.5.x + MyBatis + MySQL 8 + Redis + RocketMQ + MinIO；Vue 3 + Vite
- 后端根：`backend/`（包 `com.hm.badminton`），前端根：`frontend/`
- 远程主分支：**`main`**（本项目**没有** `master`，历史文档里的 "master" 一律指 `main`）
- AI 助手模块：`backend/src/main/java/com/hm/badminton/service/agent/`（graph / tools / impl）
- 知识库方案与语料：`D:\Program\agent\hm-insurance\workbuddy\agent-refactor-plan\`

## 2. 分支模型

```
main                        稳定版本，只接受集成分支合并（需人工确认）
feature/agent-rag-recommend-p3-graph   本轮集成分支（所有并行任务从它开分支）
  ├── feat/agent-rag-retriever
  ├── feat/frontend-rag-citations
  ├── fix/...
  └── test/...
```

规则：

1. **禁止**直接在 `main` 或集成分支上开发新功能。集成分支只由主控 Agent 合并与提交文档。
2. 新分支一律从**集成分支当前 HEAD** 创建，不从 `main` 创建。
3. 开发会话**不得**自行合并到集成分支或 `main`，**不得**自行 push。
4. 合入 `main`、push、强推、`reset --hard`、`clean -fd` 必须人工明确确认。

## 3. Worktree 约定

- 统一存放：`D:\Program\java\hm\hm-badminton-worktrees\<任务短名>\`（与原项目同级，不污染原目录）
- 原项目目录 `D:\Program\java\hm\hm-badminton` 永远是主控 Agent 的集成工作目录
- 一个 worktree 对应一个分支、一个开发会话；**禁止**两个会话共用一个工作目录
- 已有 worktree：`D:\Program\java\hm\hm-badminton-seckill-v2`（`codex/seckill-three-mq`，秒杀任务，勿动）

## 4. 代码约定

- 语言：Java 21 语法（本机 JDK 25 可编译，但不得引入 22+ 专有语法）
- 命名：沿用现有分层（controller / service / service.impl / mapper / dto / entity / config）
- 注释用中文，说明「为什么」而不是「做了什么」；复杂并发与事务边界必须写清理由
- 事实性数据（价格、库存、时段、人数）只能来自业务工具或数据库，**模型不得编造**
- 数据库字段一律不加索引以外的约束变更；新增字段必须同步 `backend/src/main/resources/db/schema.sql`
- 禁止提交：密码、API Key、`.env`、`target/`、`logs/`、本地临时文件

## 5. 构建与测试

```bash
# 后端编译 + agent 相关测试（提交前必须绿）
cd backend && mvn test -Dtest='*Agent*' -DfailIfNoTests=false

# 前端
cd frontend && npm run build
```

注意：`mvn` 增量编译可能残留 ECJ 错误产物，报 `Unresolved compilation problems`
但源码无错时，先 `mvn clean` 再跑。

## 6. 提交规范（Conventional Commits）

```
feat(agent): 新增意图路由与知识检索接缝
refactor(agent): 图拓扑改为四路分流并按场地扇出约球
```

- scope 用模块名：`agent` / `frontend` / `seckill` / `rag` / `docs`
- 一个提交只做一件事；禁止把无关格式化混进功能提交
- 提交前必须实际跑过相关测试，不得跳过或删除测试来制造绿灯

## 7. 开发会话职责边界

开发会话**只**能修改任务文档中「允许修改范围」列出的文件。

- 发现必须改公共组件（`pom.xml`、`application.yml`、公共 DTO、`schema.sql`）时，
  **不要直接改**，在交付记录里写「变更建议 + 原因 + 影响面」，由主控 Agent 统一处理
- 发现其他任务的文件有 bug，报告不要改
- 交付记录写入 `docs/ai-dev/tasks/<TASK-ID>.md` 的「交付记录」小节，
  单个文件只由该任务会话追加，避免并发写冲突

## 8. 运行环境隔离

共享中间件（MySQL / Redis / RocketMQ / MinIO）默认复用现有 Docker 环境，**不要重复部署**。

| 资源 | 分配规则 |
|---|---|
| 后端端口 | 主控 8080；开发会话按任务号取 8091–8099 |
| 前端端口 | 主控 5173；开发会话 5174–5179 |
| Redis Key | 沿用 `hm:agent:*` 前缀；测试数据用完即删，不 `FLUSHDB` |
| 数据库 | 只读为主；写测试数据必须带 `TEST_` 前缀并在交付记录中列出清理方式 |
| Docker | 禁止 `docker compose down`、禁止清理他人容器与数据卷 |

只改代码跑单测的任务**不要**启动服务。

## 9. 关键上下文入口

| 想了解 | 读这个 |
|---|---|
| 整体架构与模块关系 | `docs/ai-dev/architecture.md`（索引到现有文档） |
| AI 助手当前链路与业务逻辑 | `docs/约个球AI助手当前业务逻辑.md` |
| Agent 实施规划与完成度 | `docs/约个球AI助手Agent实施规划.md` |
| 剩余路线图 | `docs/ai-dev/development-plan.md` |
| 当前任务与分支映射 | `docs/ai-dev/task-board.md` |
| 公共接口与数据结构约定 | `docs/ai-dev/interface-contracts.md` |
| 技术决策及原因 | `docs/ai-dev/decisions.md` |
| 本次迁移记录与恢复方式 | `docs/ai-dev/migration-report.md` |
