# TASK-002 前端渲染知识引用（citations）

## 一、任务目标

后端已经把「知识出处」作为结构化数据下发了（字段 + SSE 事件），但前端没有任何分支渲染它，
导致用户看到的是无出处的一段话 —— 而本项目对外的核心承诺就是「知识型回答必须可追溯」。

本任务把 `citations` 渲染成出处区块，让用户能点开看到「哪份文档、哪一节、原文摘录」。

## 二、当前进度

| 项 | 状态 |
|---|---|
| 后端 `AgentChatResponse.citations` 字段 | ✅ 已加（`1470c9a`） |
| 后端 SSE `citations` 事件 | ✅ 已推（`retrieveKnowledge` 内 emit） |
| 前端 `AgentChatResponse` 类型 | ❌ 未加字段 |
| 前端 SSE 分支 | ❌ 无 `citations` 分支，事件被 if/else 静默丢弃 |
| 出处 UI | ❌ 不存在 |

## 三、已探明的位置（照这个改，别猜）

全部在单文件 `frontend/src/App.vue`（5381 行）：

| 内容 | 行号 | 说明 |
|---|---|---|
| `AgentMessageRecord` 类型 | 380–387 | 消息记录，有 `cards?: AgentCard[]`，需加 `citations?` |
| `AgentChatResponse` 类型 | 391–397 | 需加 `citations: AgentKnowledgeCitation[]` |
| SSE 事件分发 | 3169–3178 | `conversation` / `stage` / `done` / `error` 四个分支，需加 `citations` |
| `done` 后的状态落地 | 3189–3197 | 这里把 `result` 写进 `agentMessages`，citations 要一起落 |
| 卡片渲染 | 4770 / 4814 | `agentPlaceBundles` / `agentStandaloneCards` 两个 v-for，出处区块放在其附近 |
| 历史消息恢复 | 搜 `AgentMessageRecord` | 历史接口不一定返回 citations，需容忍缺失 |

## 四、数据结构（后端已冻结，不要改字段名）

```ts
type AgentKnowledgeCitation = {
  refId: string        // 形如 ref-001
  entityType: string   // venue / product / activity / faq
  entityId: string     // VN-001 / EQ-003 / AF-02 / KB-GEN-001
  docTitle: string     // 如「EQ-0003-破风 7 Pro 进攻羽毛球拍-商品条款书」
  docType: string      // product / venue / global
  sectionPath: string[]
  excerpt: string      // 证据摘录（后端已截断）
  score: number        // 0~1
  sourceFile: string   // PDF 文件名
  pageNo: number | null
}
```

## 五、交互要求

1. **答案正文里的 `[ref-001]` 要可点**：点击滚动/高亮到对应出处项。
   `answer` 里可能没有引用标记（闲聊、规则类回答），此时不渲染出处区块。
2. **出处区块折叠**：默认显示「依据 N 份资料」，点击展开列表；不要默认铺满整屏。
3. **每条出处**显示：`docTitle`（去掉 `.pdf` 后缀和编码前缀则更好读）+ `sectionPath` 用 `›` 连接 + `excerpt`（2–3 行截断）。
4. **无 citations 时视觉与现在完全一致** —— 这是硬要求，不能让存量对话多出一个空盒子。
5. 不要在出处里显示 `score`（对用户无意义），但可以在 `title` 属性里留作调试信息。

## 六、允许修改范围

```
frontend/src/App.vue          （主战场）
frontend/src/styles.css       （如需新增样式类）
frontend/src/components/**    （如选择抽成独立组件）
```

**禁止修改**：`frontend/src/api/**`（除非确需调整 client 的 SSE 解析，改前先看有没有别的调用方）、
后端任何文件、`package.json` 依赖（不要为这个功能引 UI 库）。

## 七、验收标准

1. `cd frontend && npm run build` 通过，无 TS 报错。
2. 有 citations 时：答案下方出现可展开的出处区块，`[ref-00x]` 可点击且能定位。
3. 无 citations 时：与改造前渲染完全一致（截图或 DOM 结构对比说明）。
4. 历史会话回放（`AgentMessageRecord` 无 citations）不报错、不显示空区块。
5. 移动端窄屏（≤420px）下出处区块不横向溢出。

## 八、联调数据（后端未就绪时用这个）

后端 `IAgentKnowledgeRetriever` 目前无实现（TASK-001 在做），所以真实接口暂时拿不到 citations。
可以先在本地 `mock` 一份响应验证渲染，或等 TASK-001 合并后联调。

一份真实形态的样例（后端单测里用的同类结构）：

```json
{
  "refId": "ref-001",
  "entityType": "product",
  "entityId": "EQ-0003",
  "docTitle": "EQ-0003-破风 7 Pro 进攻羽毛球拍-商品条款书",
  "docType": "product",
  "sectionPath": ["10 常见问题", "10.5 质保多久，哪些情况不保？"],
  "excerpt": "本商品质保期为自签收之日起 3 个月（非人为损坏），仅覆盖非人为的设计、材料、工艺缺陷。",
  "score": 0.87,
  "sourceFile": "EQ-0003-破风 7 Pro 进攻羽毛球拍-商品条款书.pdf",
  "pageNo": 7
}
```

## 九、交付记录

（本小节由 TASK-002 会话追加，不要删除他人内容）

### 交付记录 — 待填写

- 功能实现说明：
- 修改/新增文件清单：
- 接口与配置变更：
- 实际测试命令及结果：
- 截图或 DOM 对比：
- 尚未解决的问题：
- 潜在风险：
- Git Commit ID：
- 集成注意事项：
