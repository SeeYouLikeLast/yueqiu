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

### 交付记录 — TASK-002 前端渲染 citations（feat/frontend-rag-citations）

- **功能实现说明**：
  1. **SSE 怎么接**：`sendAgentMessage` 的事件回调在 `conversation` / `stage` / `done` / `error`
     之外新增 `citations` 分支，收到数组后只做 `normalizeAgentCitations(data)` 缓存到局部变量
     `streamedCitations`，不直接改 UI；`done` 仍走原有逻辑存 `result`。
     状态落地时按 `done.citations` 优先、`citations` 事件缓存兜底的顺序取一份列表，
     避免旧版后端 done 里没带字段时出处整块消失。
  2. **状态怎么落**：`AgentMessage` 新增可选 `citations`，在 done 的落地里与 `content` / `cards`
     一起写入该条助手消息；`toAgentMessage`（历史回放）也做一次 normalize 透传，
     历史接口不返回该字段时得到空数组，模板按长度整块跳过。
  3. **出处区块**：模板在答案气泡之后新增 `<details class="agent-citation-block">`，
     `v-if="item.role === 'assistant' && (item.citations || []).length"` 保证「无出处不渲染任何节点」。
     摘要行是「📖 依据 N 份资料 … 查看出处 ⌄」（展开后隐藏「查看出处」、箭头旋转）。
     展开后每条显示：`refId` 徽标 + 文档标题（`docTitle` 去 `.pdf` 与编码前缀）+
     `sectionPath`（`›` 连接）+ `excerpt`（3 行截断）+ 来源文件与页码。
     `score` 不上屏，只放进条目的 `title` 属性供排查（同时带 docType / entityType:entityId）。
  4. **正文跳转定位**：`renderAgentContent(content, citations)` 在原有转义/粗体/列表/换行之后，
     只把**本轮 citations 里真实存在**的 `[ref-00x]` 替换成
     `<button class="agent-citation-ref-chip" data-citation-ref="ref-001">`；模型编造或不存在的编号保持原文。
     因为 HTML 由 `v-html` 注入，点击靠 `.agent-rich-text` 上的事件委托
     `handleAgentAnswerClick` → `openAgentCitation`：先 `details.open = true`（折叠态也能定位），
     `nextTick` 后 `scrollIntoView({block:'center'})`，并给目标条目加 `.is-active` 高亮 2.4s
     （`activeAgentCitation` 记录 `消息ID::refId`，卸载时清理定时器）。
  5. **容错**：`normalizeAgentCitations` 统一处理三处来源（SSE / done / 历史），
     丢弃无 `refId` 或重复的条目，补齐 `sectionPath`、`pageNo`、`score` 等默认值，
     非数组输入返回空数组。

- **修改/新增文件清单**：
  - `frontend/src/App.vue`（+202/-5）：新增 `AgentKnowledgeCitation` 类型；
    `AgentChatResponse.citations`、`AgentMessage.citations?`、`AgentMessageRecord.citations?`；
    `activeAgentCitation` 状态；`normalizeAgentCitations` / `linkAgentCitationRefs` /
    `agentCitationTitle|Path|Meta|Tooltip|Key|DomId` / `openAgentCitation` /
    `handleAgentAnswerClick`；`renderAgentContent` 增加可选 `citations` 参数；
    SSE `citations` 分支与 done 落地；模板出处区块与正文点击委托；`BookOpen` / `ChevronDown` 图标导入；
    `onBeforeUnmount` 清理高亮定时器。
  - `frontend/src/styles.css`（+157）：新增 `.agent-citation-*` 系列样式（含正文徽标）。
  - 未新增组件文件（沿用单文件写法，未做组件化重构）。

- **接口与配置变更**：无。未改 `frontend/src/api/**`（现有 `streamApi` 已能按 SSE `event/data` 分发，
  未知事件原本就被忽略，无需改动解析）、未动 `package.json`、未动后端。
  `AgentKnowledgeCitation` 字段名与后端冻结版本逐字一致，未改名、未加字段。

- **实际测试命令及结果**：
  ```
  $ cd frontend && npm run build
  > vue-tsc --noEmit && vite build
  vite v6.4.3 building for production...
  ✓ 1571 modules transformed.
  dist/index.html                   0.49 kB │ gzip:  0.34 kB
  dist/assets/index-CcYVtgMY.css   52.55 kB │ gzip: 10.51 kB
  dist/assets/index-Ds_R5k78.js   218.55 kB │ gzip: 73.79 kB
  ✓ built in 3.38s
  ```
  无 TS 报错，未使用 `any` 强转、未注释类型检查、未改动任何类型约束。
  另跑 `npm test`：vitest 全绿 + `tests/agent-card-layout.test.mjs` 3/3 通过（未新增/修改测试文件）。
  临时目录内另做了两组验证（未提交到仓库）：
  - 从 App.vue 真实源码抽出 `renderAgentContent` 等纯函数执行 12 条断言，全部 PASS，
    其中包含**「无 citations 时输出 HTML 与改造前实现逐字节相等」**；
  - 在 Chrome 无头里加载按真实 DOM 结构复刻的静态页面并调用源码里的
    `handleAgentAnswerClick` / `openAgentCitation`：点击 `[ref-002]` 后
    `details.open false → true`、`scrollIntoView` 被调用、`activeAgentCitation` 变为 `a-1::ref-002`。

- **有/无 citations 两种形态渲染对比**：
  - **无 citations（存量对话、历史回放）**：`.agent-message` 内仍只有
    `.agent-bubble > .agent-rich-text`（或 `<p>`）与 `template(v-if=item.cards?.length)` 的卡片区；
    `<details>` 因 `v-if` 为假完全不产生节点，`[ref-00x]` 仍是纯文本，
    `renderAgentContent` 的 HTML 与改造前逐字节一致（已用基线实现对比验证）。
  - **有 citations**：气泡下方多出一个 `<details class="agent-citation-block">` 单行摘要，
    展开后 `.agent-citation-list > li.agent-citation-item` 逐条列出；正文中命中的 `[ref-00x]`
    变成绿底小徽标 `<button.agent-citation-ref-chip data-citation-ref="ref-001">[ref-001]</button>`。
    420px 容器与 340px 容器实测：`overflow=0`（无元素越出容器），长 URL 摘录自动换行并 3 行截断。

- **尚未解决的问题**：
  1. 后端 `persistAnswer` 目前不落库 citations，**历史会话重新打开后出处区块不会出现**
     （正文里的 `[ref-00x]` 也还原成纯文本）。需要另开任务在后端持久化并在历史接口返回。
  2. 真实 `citations` 依赖 TASK-001 的 `IAgentKnowledgeRetriever` 实现，本次仅用规格样例数据验证；
     合并后需一次真实联调（尤其确认 answer 里模型输出的编号格式确实是 `[ref-001]`）。
  3. `renderAgentContent` 只识别 `[ref-00x]` 这一种写法，模型若输出 `[ref-1]`、`（ref-001）`、
     `[1]` 等变体不会被链接（仍显示原文，不报错）。

- **潜在风险**：
  1. 正文徽标是 `v-html` 注入的 `<button>`，依赖事件委托；若后续有人给 `.agent-rich-text`
     加 `pointer-events: none` 或改成 `textContent` 渲染，跳转链路会静默失效（已有注释说明）。
  2. `details.open` 由脚本直接赋值而非响应式状态，若将来把出处区块改成自绘展开动画组件，
     需要同步改 `openAgentCitation`。
  3. 摘要行文案「依据 N 份资料」按 citation 条数统计；同文档多节会重复计数，
     若产品口径要求「按文档去重」需再调整。
  4. `scrollIntoView({block:'center'})` 用窗口滚动，长会话下与现有 `scroll-margin-top`
     的吸顶补偿不完全一致，极端情况目标条目可能贴到吸顶 header 下方。

- **Git Commit ID**：`78276ce`（feat(frontend): 渲染知识引用出处区块并支持正文编号跳转）

- **集成注意事项**：
  1. 仅前端两个文件，无依赖/配置/接口变更，可直接快进合并，无需先合其他任务。
  2. 与 TASK-001 合并后请确认后端 `done` 里带 `citations`（当前已带）；
     即使某次 done 漏带，前端也会用先到的 `citations` 事件兜底。
  3. 后端若要改 `AgentKnowledgeCitation` 字段名或把 `answer` 的编号格式从 `[ref-001]` 换掉，
     必须同步改 `linkAgentCitationRefs` 的正则与契约文档，否则徽标不再出现（不报错、不白屏）。
  4. 本次未提交 `dist/`、`node_modules/`、截图；前端 `node_modules` 由 `npm ci` 在本 worktree 生成，
     属于本地依赖目录，不影响仓库。

