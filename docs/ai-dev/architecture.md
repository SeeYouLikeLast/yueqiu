# 架构索引（ai-dev）

> 本文件不重复描述架构，只做「要改哪里该读什么」的导航。项目已有文档质量足够，
> 重复写必然与代码脱节，所以一律指向原文档。

## 后端分层

```
controller  →  service(.impl)  →  mapper  →  MySQL
                    ↓
              Redis / RocketMQ / MinIO / 高德 / 通义
```

- 分层说明：[后端HMDP分层结构与API转发](../后端HMDP分层结构与API转发.md)
- 存储分工：[数据存储分工](../数据存储分工-MySQL-Redis-MinIO.md)
- 功能与接口总览：[项目功能与接口总览](../项目功能与接口总览.md)

## AI 助手模块（本次改造区域）

```
service/agent/
  graph/        AgentGraphWorkflow（拓扑）, AgentGraphState（状态键）,
                AgentGraphNodeHandler（节点接口）, AgentRouteIntent（四路枚举）
  advisor/      AgentAdvisorService（顾问子 Agent）, AgentKnowledgeTool（RAG 工具）,
                AdvisorBusinessTools（业务工具）, AdvisorTurn（卡片/引用收集）,
                AgentLlmIntentRouter（路由模型兜底）
  impl/         AgentServiceImpl（节点实现）, AgentIntentRouter（规则分流）,
                AgentRequirementService（需求抽取与继承）, AgentRagService
  tools/        PlaceAgentTool / VenueProductAgentTool / ActivityAgentTool /
                EquipmentAgentTool / BookingRuleAgentTool
  IAgentKnowledgeRetriever   知识检索接缝（当前无实现 Bean）
```

- 当前完整链路：[约个球AI助手当前业务逻辑](../约个球AI助手当前业务逻辑.md)
- 图拓扑与四路分流：`docs/ai-dev/decisions.md` 决策 D-01~D-04
- Graph 框架落地细节：[约个球AI助手Agent实施规划](../约个球AI助手Agent实施规划.md) 第 12 节

## 图拓扑（当前）

```
beginTurn → understandRequirement → routeIntent ─┬→ chitchatAnswer ───────────┐
                                                  ├→ humanHandoff ─────────────┤
                                                  ├→ advisorAgent（默认，模型选工具：RAG/场所/约球/装备/规则）
                                                  └→ [advisor-enabled=false 回退旧确定性链路]
                                                       retrieveKnowledge → answerKnowledge
                                                       dispatchTools → queryPlacesAndProducts ∥ queryEquipment
                                                       → joinToolBranches → queryActivities → mergeCandidates
                                                       → enrichKnowledge → scoreCandidates → selectCandidates
                                                                                ↓
                                                                     persistAnswer → END
```

## 知识库（RAG）

离线侧在 `D:\Program\agent\hm-insurance\workbuddy\agent-refactor-plan\rag-corpus-v2\`（Python）：

```
PDF ─pypdf→ 父块(PG parent_chunks) ─500/50→ 子块 ─embed→ Milvus
检索: embed → dense(L2)20 ∪ sparse(BM25)20 → RRF(60) → rerank → top3 → parent_id 回查
```

- 规模：29 份文档 / 188 页 / 965 父块 / 1000 子块
- 覆盖：商品 18/18、场馆 8/8、SKU 6/6
- 检索配置：DashScope `text-embedding-v4` 1024 维；PG `hbadminton_rag`；Milvus `hbadminton_kb`
- 验收：无过滤 Top-1 12/14，带实体过滤 **14/14** → 结论：**检索必须带 entity_id/entity_type 过滤**
