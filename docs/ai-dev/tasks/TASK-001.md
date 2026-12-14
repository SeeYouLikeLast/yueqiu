# TASK-001 Java 侧 RAG 检索实现

## 一、任务目标

实现 `IAgentKnowledgeRetriever` 的唯一 Bean，让图里的 `rag_qa` 路径第一次真正召回知识，
把当前「除预约规则外一律答没查到」的状态变成可用。

**范围只有「查询」**。离线入库（PDF 解析、切分、嵌入、写 Milvus/PG）已由 Python 侧完成并验收，
**不要**在 Java 里重写解析/入库。

## 二、当前进度

| 项 | 状态 |
|---|---|
| 检索接缝 `IAgentKnowledgeRetriever` | ✅ 已定义（`b4d424a`），**实现类数量 = 0** |
| 图侧调用方 `retrieveKnowledge` | ✅ 已完成，含超时、证据门禁、降级 |
| `AgentKnowledgeHit` / `AgentKnowledgeCitation` | ✅ 已定义，字段冻结 |
| `knowledge-rag-enabled` 开关 | ✅ 已接，关掉则 Bean 不存在、图自动降级 |
| pom 的 postgresql 驱动、`hm.knowledge.*` 配置 | ✅ 主控已加好，直接用 |
| **检索实现本身** | ❌ 本任务要做的全部 |

## 三、必须遵守的契约

见 `docs/ai-dev/interface-contracts.md` 第一、二节。要点重述：

```java
List<AgentKnowledgeHit> retrieve(String query, String entityType, String entityId, int topK);
```

1. 实现类必须 `@Component` + `@ConditionalOnProperty(prefix = "hm.agent", name = "knowledge-rag-enabled", havingValue = "true", matchIfMissing = true)`。
2. **任何异常都要内部消化并返回空列表**，绝不能抛给图。
3. `entityId` 非空时**必须下推到 Milvus 标量过滤**（`expr`），不许全量召回再内存过滤。
4. `score` 写融合+精排后的 0~1 值，图侧用 `knowledge-min-score`（0.35）做门禁。

## 四、已探明的真实数据（照这个写，不要猜）

### 4.1 Milvus

| 项 | 值 |
|---|---|
| URI | `http://127.0.0.1:19530` |
| 集合 | `hbadminton_kb`（1000 行子块） |
| 字段 | `pk`(Int64 auto) / `text`(VarChar, chinese analyzer) / `dense`(FloatVector **1024**, **L2**) / `sparse`(SparseFloatVector, 由服务端 bm25 function 从 text 自动生成) / `entity_type`(VarChar32) / `entity_id`(VarChar64) / `parent_id`(VarChar64) |
| API | Milvus REST v2：`POST /v2/vectordb/entities/advanced_search`（或 `hybrid_search`） |

**混合检索参数（与离线验收脚本必须一致）**：

```
dense:  anns_field=dense,  metric_type=L2,  limit=20
sparse: anns_field=sparse, metric_type=BM25, limit=20
融合:   RRFRanker(k=60)
输出字段: text, entity_id, parent_id
```

嵌入用 DashScope `text-embedding-v4`，1024 维，走 compatible-mode：
`POST https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings`，`Authorization: Bearer ${AI_DASHSCOPE_API_KEY}`。
**本机没有 Ollama**，旧方案里的 `OllamaEmbeddingClient` 不要写。

精排用 `qwen3.7-text-rerank`（可用 `hm.knowledge.rerank.enabled` 关闭），取 `min(topK*2, n)`。

### 4.2 PG（父块回查）

```
库：hbadminton_rag  账号：insurance / insurance123   jdbc:postgresql://127.0.0.1:5432/hbadminton_rag

rag_documents(id UUID, doc_id, title, entity_type, entity_id, source_type, source_path, effective_from)
parent_chunks(id UUID, document_id UUID, clause_name, section_path TEXT[], content TEXT, chunk_no)
```

回查链路：Milvus 命中 → 取 `parent_id` → 查 `parent_chunks` 拿 `content` / `clause_name` / `section_path`
→ 关联 `rag_documents` 拿 `title` / `entity_type` / `entity_id` / `source_path`。

注意：`source_path` 是 PDF 文件名（含编码前缀，如 `EQ-0003-破风 7 Pro...pdf`），`pageNo` 当前无来源，
可以留 `null`，**不要编造页码**。

## 五、线上与验收脚本的关键差异（必须自行处理）

离线验收的「带过滤」模式是**人工指定**了实体，线上没有人工。因此实体只能来自三处，优先级从高到低：

1. **入参 `entityId`**（来自跨轮 focus，最可靠）→ 直接下推过滤。
2. **从 query 正则抽编号**：`EQ-\d{4}` / `VN-\d{4}` / `AF-\d{2}` / `KB-GEN-\d{3}` → 下推过滤。
3. **实体名模糊匹配**（如「北京训练中心」「通勤馆」）：**不要强行过滤**。
   8 个场馆都叫「通勤馆/训练中心」，只靠名字过滤会误锁；这种交给向量召回 + 精排，
   把 `entityType` 作为唯一过滤条件（`entity_type == "venue"`）。

`entityType` 为空时不加任何过滤（跨实体检索）。实体类型映射：
`venue / product / activity / faq`（PG 里通用文档的 `entity_type` 是大写 `GLOBAL`，注意大小写差异，
过滤时按 Milvus 里实际存的小写值来）。

## 六、允许修改范围

**可以新建/修改**：

```
backend/src/main/java/com/hm/badminton/rag/**                （新包，随便设计）
backend/src/main/java/com/hm/badminton/service/agent/impl/AgentKnowledgeRetriever.java   （实现类）
backend/src/test/java/com/hm/badminton/Knowledge*.java       （新测试）
```

**禁止修改**（发现必须改，写进交付记录提建议）：

```
pom.xml、application.yml、db/schema.sql
AgentServiceImpl、AgentGraphWorkflow、AgentGraphState、AgentGraphNodeHandler
IAgentKnowledgeRetriever、AgentKnowledgeHit、AgentKnowledgeCitation
frontend/**、service/place/**、service/social/**
```

建议类结构（可调整，但要能说清职责）：

```
rag/KnowledgeProperties.java          @ConfigurationProperties("hm.knowledge")
rag/DashScopeEmbeddingClient.java     embed(List<String>) → List<float[]>
rag/MilvusSearchClient.java           hybridSearch(vec, queryText, expr, limit) → List<MilvusHit>
rag/ParentChunkRepository.java        JDBC 父块回查（用 JdbcTemplate 即可，不要引入 JPA）
rag/KnowledgeRetriever.java           组合以上，做实体解析 + 精排 + 映射为 AgentKnowledgeHit
service/agent/impl/AgentKnowledgeRetriever.java   @Component 实现接缝，委托给 KnowledgeRetriever
```

## 七、验收标准

1. `cd backend && mvn test -Dtest='*Agent*' -DfailIfNoTests=false` 全绿，**不得低于 52 通过**。
2. 新增单测至少覆盖：实体编号正则抽取、实体为空时不过滤、PG/Milvus 异常时返回空列表不抛异常、Bean 不存在时降级路径不变。
3. **端到端 14 条验收**（query 见下），带实体过滤 Top-1 **≥ 13/14**、Top-3 **= 14/14**。
   参照基线（Python 侧实测）：无过滤 Top-1 12/14、带过滤 14/14。

| # | query | 期望 Top-1 文档 |
|---|---|---|
| 1 | EQ-0003 质保多久 | EQ-0003 |
| 2 | 新手拍能拉多少磅 | EQ-0001（无过滤时会误命中 EQ-0013 网球拍，这是已知同构干扰） |
| 3 | 球鞋开胶了怎么处理 | EQ-0002（无过滤时误命中 EQ-0008 足球鞋） |
| 4 | 通勤馆晚上单场多少钱 | VN-0003 |
| 5 | 开场前 3 小时退能退多少 | AF-02 |
| 6 | 拍框断了算谁的 | EQ-0004 |
| 7 | 私教几个人开课 | VN-0001 |
| 8 | 足球打多少气压 | EQ-0007 |
| 9 | 护膝怎么选尺码 | EQ-0012 |
| 10 | 篮球和足球的球能混用吗 | EQ-0007 |
| 11 | 这个拍子适合什么水平的人 | EQ-0006 |
| 12 | 通勤馆几点开门 | VN-0007 |
| 13 | 上海通勤馆晚上单场多少钱 | VN-0003 |
| 14 | 北京训练中心几点开门 | VN-0006 |

4. 真实跑一次 `curl`（后端 8091）确认「EQ-0003 质保多久」这类问题能返回带 `citations` 的回答，
   而不是「没查到」。命令与原始响应贴进交付记录。

## 八、环境前置（开工前自查）

```bash
# 三个依赖都在跑才继续
wsl -e docker ps --format '{{.Names}}\t{{.Status}}' | grep -E 'mysql|milvus|postgres|pg'
(echo > /dev/tcp/127.0.0.1/19530) && echo milvus-ok
(echo > /dev/tcp/127.0.0.1/5432)  && echo pg-ok
```

任一不通，在交付记录里写明「环境未就绪，未做端到端验收」，不要伪造结果。

## 九、交付记录

（本小节由 TASK-001 会话追加，不要删除他人内容）

### 交付记录 — 待填写

- 功能实现说明：
- 修改/新增文件清单：
- 接口与配置变更（含向主控提出的建议）：
- 实际测试命令及结果：
- 14 条验收实测结果：
- 尚未解决的问题：
- 潜在风险：
- Git Commit ID：
- 集成注意事项：
