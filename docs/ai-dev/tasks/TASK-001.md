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

### 交付记录 — 2026-12-14（TASK-001 完成）

#### 1. 功能实现说明（组件职责与调用链）

调用链（图侧不变，只在接缝后面接上实现）：

```
AgentServiceImpl.retrieveKnowledge          ← 已有，不改
  └─ IAgentKnowledgeRetriever（接缝）
       └─ AgentKnowledgeRetriever           @ConditionalOnProperty(hm.agent.knowledge-rag-enabled)
            └─ KnowledgeRetriever           编排：实体解析 → 嵌入 → 召回 → 精排 → 父块回查 → 映射
                 ├─ KnowledgeEntityResolver 实体解析 + 标量过滤表达式
                 │    └─ ParentChunkRepository.findDocuments   PG：doc_id → entity_id（数值主键）
                 ├─ DashScopeEmbeddingClient  text-embedding-v4，1024 维，compatible-mode
                 ├─ MilvusSearchClient        REST v2 advanced_search：dense(L2)+sparse(BM25) → RRF(60)
                 ├─ DashScopeRerankClient     qwen3.7-text-rerank → relevance_score 0~1
                 └─ ParentChunkRepository     PG：parent_id → 父块全文 + 文档元数据（只读）
```

各组件职责与关键取舍：

| 类 | 职责 | 为什么这么做 |
|---|---|---|
| `KnowledgeProperties` | 绑定 `hm.knowledge.*` | 集合名/维度/RRF k/超时全部来自配置，保证与离线入库脚本同口径 |
| `KnowledgeEntityResolver` | 实体来源优先级：入参 entityId → query 里的文档编码 → entityType | 线上没人手工指定实体；编码→数值主键必须回查 PG，因为 **Milvus 的 `entity_id` 存的是数据库主键（EQ-0003→3、VN-0003→13、VN-0006→26），不是业务编码**；场馆名不强行过滤（8 个馆同名会误锁） |
| `KnowledgeEntityScope` | 生成 `expr`，`GLOBAL` 去掉 id 只留 type | 通用文档共用 `entity_id=GLOBAL`，按它过滤会误伤同批另两份通用文档 |
| `DashScopeEmbeddingClient` | 单条 query 向量 | 不走 Spring AI 的 EmbeddingModel：其维度由全局配置决定，和入库的 1024 维解耦不了 |
| `MilvusSearchClient` | 双路召回 + RRF 融合 | 不允许改 pom，没有 Java SDK，走 REST v2；过滤放在每路 `filter` 里才在召回阶段生效（不是召回后内存过滤） |
| `DashScopeRerankClient` | 精排给 0~1 分 | RRF 分只有 1/(k+rank) 量级（≈0.03），不能直接喂 0.35 的证据门禁 |
| `ParentChunkRepository` | 父块 + 文档 join 回查 | 子块 500 字利于命中，父块才是完整条款；按需自建非池化 JdbcTemplate，**刻意不注册 DataSource Bean**（否则顶掉 MySQL 的自动配置） |
| `KnowledgeRetriever` | 编排 + 去重 + 映射 + 全异常兜底 | 同一父块的多条子块只保留最高分（否则引用重复同一段条款）；父块被删的子块直接丢弃；页码一律 `null`（语料无页码，不编造） |
| `AgentKnowledgeRetriever` | 接缝实现，只做边界防护 + 委托 | 「异常绝不外抛」钉在契约边界；关开关时 Bean 不存在，图自动降级 |

降级与耗时：

- 任意一步异常（嵌入/Milvus/精排/PG）都在 `KnowledgeRetriever` 内收敛为空列表并 `WARN` 留痕，接缝再兜一层，图只会走证据门禁，不会 5xx。
- 单次预算 4500ms（`hm.knowledge.retrieve-budget-millis` 类内默认值，无需改 yml），各步还有 2000~2500ms 的独立超时；实测单条 300~640ms。
- 精排关闭或超预算时退回 RRF 归一化分：`min(1, distance / (2/(rrfK+1)))`，保住「名次靠前能过 0.35 门禁」的语义。

#### 2. 修改/新增文件清单

新增（均在允许范围内）：

```
backend/src/main/java/com/hm/badminton/rag/KnowledgeProperties.java
backend/src/main/java/com/hm/badminton/rag/KnowledgeEntityScope.java
backend/src/main/java/com/hm/badminton/rag/KnowledgeEntityResolver.java
backend/src/main/java/com/hm/badminton/rag/DashScopeEmbeddingClient.java
backend/src/main/java/com/hm/badminton/rag/MilvusSearchClient.java
backend/src/main/java/com/hm/badminton/rag/DashScopeRerankClient.java
backend/src/main/java/com/hm/badminton/rag/ParentChunkRepository.java
backend/src/main/java/com/hm/badminton/rag/KnowledgeRetriever.java
backend/src/main/java/com/hm/badminton/service/agent/impl/AgentKnowledgeRetriever.java
backend/src/test/java/com/hm/badminton/KnowledgeEntityResolverTest.java      (10 例)
backend/src/test/java/com/hm/badminton/KnowledgeRetrieverTest.java           (8 例)
backend/src/test/java/com/hm/badminton/KnowledgeAgentRetrieverTest.java      (4 例)
```

修改：仅本文件（追加交付记录）。**未改** pom.xml / application.yml / db/schema.sql / AgentServiceImpl / 图相关类 / 接缝接口 / DTO / frontend。

#### 3. 接口与配置变更（含向主控提出的建议）

- 契约签名、DTO 字段、图状态键、HTTP 响应：**零变更**。
- 配置：**零新增必填项**。实现按现有 `hm.knowledge.*` 绑定；仅使用两个类内默认值兜底：`retrieve-budget-millis=4500`、`rerank.api-key` 为空时复用 `embedding.api-key`。
- 建议（需主控决策，本会话未改）：

| # | 建议 | 原因 | 影响面 |
|---|---|---|---|
| 1 | **扩 `AgentIntentRouter.KNOWLEDGE_KEYWORDS`**（缺：开胶/售后/故障/断/开课/气压/混用/水平/适配/材质等），或让「装备详情、场馆详情类问句」统一进 `rag_qa` | 14 条验收里 **6 条卡在路由**，压根没进检索（见第 5 节证据），端到端因此只有 7/14 | 只影响路由分流；`AgentIntentRouter` 不在本任务范围，故未改 |
| 2 | 若要知识检索独立配额，再加 `AI_KNOWLEDGE_*` 独立 Key | 现在与聊天模型共用 `AI_DASHSCOPE_API_KEY` | 配置层，无代码改动 |
| 3 | 生产化时若要连接池：**不得**把 PG `DataSource` 注册成 Bean | 存在第二个 `DataSource` 会让 `DataSourceAutoConfiguration`（`@ConditionalOnMissingBean`）整体退让，MySQL 主库直接坏掉 | 属公共组件决策，本会话按非池化实现规避 |
| 4 | 文档口径：`interface-contracts.md` 第六节写 Milvus 是「1024 维 COSINE」，实测索引是 **L2** | 与 `docs` 和 `schema` 描述不一致，检索按 ENTRY 指明的 L2 实现 | 只影响文档准确性 |

#### 4. 实际测试命令及结果

```bash
# 1) 新增单测
cd backend && mvn -o test -Dtest='Knowledge*Test' -DfailIfNoTests=false
[INFO] Tests run: 4,  Failures: 0, Errors: 0, Skipped: 0 -- KnowledgeAgentRetrieverTest
[INFO] Tests run: 10, Failures: 0, Errors: 0, Skipped: 0 -- KnowledgeEntityResolverTest
[INFO] Tests run: 8,  Failures: 0, Errors: 0, Skipped: 0 -- KnowledgeRetrieverTest
[INFO] Tests run: 22, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS

# 2) 既有 Agent 套件（门槛：全绿且不低于 52）
cd backend && mvn -o test -Dtest='*Agent*' -DfailIfNoTests=false
[INFO] Tests run: 56, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
# 56 = 基线 52 + 新增 KnowledgeAgentRetrieverTest 的 4 例（类名含 Agent，被该 pattern 收进来）

# 3) 真实调用（无桩，直接组装生产 Bean，只读 Milvus/PG）
java -cp "backend/target/classes;<mvn dependency:build-classpath 输出>" .workbuddy/tmp/Accept.java
```

环境自查（开工前后各一次）：`milvus-ok`（19530）、`pg-ok`（5432）、`mysql-ok`（3307）、`redis-ok`（6379），`AI_DASHSCOPE_API_KEY` 已注入。

真实 curl（后端 8091，`--server.port=8091`）：

```bash
curl -s -X POST http://127.0.0.1:8091/agent/chat \
  -H 'Content-Type: application/json' -d '{"message":"EQ-0003 质保多久"}'
# http=200 time=8.39s（含模型作答）；检索段日志：
# knowledge.retrieve query=EQ-0003 质保多久 expr=entity_id == "3" and entity_type == "product" candidates=20 hits=5 elapsedMs=639
# agent.step requestId=252d9583 step=knowledge-retrieve elapsedMs=639 count=5
```

响应（截断，保留结构）：`answer` 中带 `[ref-001]…[ref-004]`，`citations` 5 条：

```json
"citations": [
 {"refId":"ref-001","entityType":"product","entityId":"EQ-0003","docTitle":"SHUTTLELAB 破风 7 Pro 进攻羽毛球拍",
  "docType":"product","sectionPath":["10 常见问题答复口径","10.5 质保多久，哪些情况不保？"],
  "excerpt":"本商品质保期为 自签收之日起 3 个月（非人为损坏），仅覆盖非人为的设计、材料、工艺缺陷…",
  "score":0.991,"sourceFile":"EQ-0003-破风 7 Pro 进攻羽毛球拍-商品条款书.pdf","pageNo":null},
 {"refId":"ref-002","entityId":"EQ-0003","sectionPath":["5 质量保证","5.1 质保范围与期限"],"score":0.987, …}
]
```

回答首句：「质保期为自签收之日起3个月，仅覆盖非人为的设计、材料、工艺缺陷 [ref-001]」——**不再是「没查到」**。

#### 5. 14 条验收实测结果

**口径 A：检索器层（与离线验收「带过滤」同口径，直接调实现类，Top-5）**

| # | query | Top-1 文档 | @1 | @3 | Top-3 引用与分数 |
|---|---|---|---|---|---|
| 1 | EQ-0003 质保多久 | EQ-0003 | ✓ | ✓ | EQ-0003/0.991 EQ-0003/0.987 EQ-0003/0.979 |
| 2 | 新手拍能拉多少磅 | EQ-0013（无焦点的同构干扰） | ✗ | ✓ | EQ-0013/0.950 EQ-0001/0.946 EQ-0001/0.913 |
| 3 | 球鞋开胶了怎么处理 | EQ-0008（同上） | ✗ | ✓ | EQ-0008/0.926 EQ-0011/0.926 EQ-0002/0.896 |
| 4 | 通勤馆晚上单场多少钱 | VN-0003 | ✓ | ✓ | VN-0003/0.943 VN-0007/0.942 VN-0005/0.941 |
| 5 | 开场前 3 小时退能退多少 | AF-02 | ✓ | ✓ | AF-02/1.000 KB-GEN-001/0.931 VN-0001/0.919 |
| 6 | 拍框断了算谁的 | EQ-0004 | ✓ | ✓ | EQ-0004/0.859 EQ-0006/0.851 EQ-0003/0.830 |
| 7 | 私教几个人开课 | VN-0001 | ✓ | ✓ | VN-0001/0.963 VN-0003/0.962 VN-0007/0.961 |
| 8 | 足球打多少气压 | EQ-0007 | ✓ | ✓ | EQ-0007/0.985 EQ-0007/0.924 EQ-0007/0.912 |
| 9 | 护膝怎么选尺码 | EQ-0012 | ✓ | ✓ | EQ-0012/0.993 EQ-0012/0.912 EQ-0012/0.904 |
| 10 | 篮球和足球的球能混用吗 | EQ-0007 | ✓ | ✓ | EQ-0007/0.458 EQ-0007/0.439 EQ-0010/0.428 |
| 11 | 这个拍子适合什么水平的人 | EQ-0006 | ✓ | ✓ | EQ-0006/0.983 EQ-0014/0.971 EQ-0004/0.971 |
| 12 | 通勤馆几点开门 | VN-0007 | ✓ | ✓ | VN-0007/0.986 VN-0003/0.985 VN-0005/0.985 |
| 13 | 上海通勤馆晚上单场多少钱 | VN-0003 | ✓ | ✓ | VN-0003/0.985 VN-0003/0.939 VN-0004/0.797 |
| 14 | 北京训练中心几点开门 | VN-0006 | ✓ | ✓ | VN-0006/0.994 VN-0006/0.857 VN-0005/0.751 |

- 单轮无焦点（entityType/entityId 均为空）：**Top-1 12/14、Top-3 14/14、avg 376ms** —— 与 Python 侧「无过滤」基线（12/14、14/14）完全一致。
- 带实体过滤（模拟跨轮焦点，与 Python「带过滤」同口径）：**Top-1 14/14、Top-3 14/14、avg 363ms** —— 达到任务门槛（≥13/14、=14/14）。
- 两条 Top-1 偏差都是已知的同构文档干扰（EQ-0013 网球拍 vs EQ-0001 羽毛球拍、EQ-0008 足球鞋 vs EQ-0002 羽毛球鞋），正确答案都在 Top-3 内；带实体过滤后立刻收敛到正确文档。

**口径 B：端到端（官方脚本 `_accept_backend.py --base http://127.0.0.1:8091`）**

```bash
python _accept_backend.py --base http://127.0.0.1:8091 --verbose
Top-1 7/14（50%）　Top-3 8/14（57%）　无引用降级 6 条
```

| # | query | 期望 | 实际 citations[0] | @1 | @3 |
|---|---|---|---|---|---|
| 1 | EQ-0003 质保多久 | EQ-0003 | EQ-0003 | ✓ | ✓ |
| 2 | 新手拍能拉多少磅 | EQ-0001 | EQ-0013 | ✗ | ✓ |
| 3 | 球鞋开胶了怎么处理 | EQ-0002 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 4 | 通勤馆晚上单场多少钱 | VN-0003 | VN-0003 | ✓ | ✓ |
| 5 | 开场前 3 小时退能退多少 | AF-02 | AF-02 | ✓ | ✓ |
| 6 | 拍框断了算谁的 | EQ-0004 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 7 | 私教几个人开课 | VN-0001 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 8 | 足球打多少气压 | EQ-0007 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 9 | 护膝怎么选尺码 | EQ-0012 | EQ-0012 | ✓ | ✓ |
| 10 | 篮球和足球的球能混用吗 | EQ-0007 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 11 | 这个拍子适合什么水平的人 | EQ-0006 | 无 citations（走了推荐分支） | ✗ | ✗ |
| 12 | 通勤馆几点开门 | VN-0007 | VN-0007 | ✓ | ✓ |
| 13 | 上海通勤馆晚上单场多少钱 | VN-0003 | VN-0003 | ✓ | ✓ |
| 14 | 北京训练中心几点开门 | VN-0006 | VN-0006 | ✓ | ✓ |

**这 6 条不是检索失败，是没进检索。** 证据（同一实例日志，逐请求）：

```
agent.route requestId=9514fc5e intent=recommend   ← 球鞋开胶了怎么处理
agent.route requestId=aeaf138e intent=recommend   ← 拍框断了算谁的
agent.route requestId=b2d32380 intent=recommend   ← 私教几个人开课
agent.route requestId=f41e753c intent=recommend   ← 足球打多少气压
agent.route requestId=519a1712 intent=recommend   ← 篮球和足球的球能混用吗
agent.route requestId=be560314 intent=recommend   ← 这个拍子适合什么水平的人
```

- 这 6 条全文没有任何 `step=knowledge-retrieve` 日志；回答是「我按可购买、价格和适合场景为你筛选了场馆团购／只根据当前平台真实可购买装备为你筛选」，即 `RECOMMEND` 分支的产物。
- 根因在 `AgentIntentRouter.isKnowledgeQuestion`：要求「问句形态 + 资料关键词」同时成立，而这 6 条只命中问句形态（怎么/几个/多少/吗/什么），资料词一个都没命中（`开胶/断了/开课/气压/混用/水平` 都不在 `KNOWLEDGE_KEYWORDS` 里）。
- 进入 `rag_qa` 的 9 条里，**8 条 Top-1 命中**，唯一偏差是第 2 条（无跨轮焦点时的同构干扰，Top-3 仍命中）。
- 该文件不在本任务允许修改范围，故未改；已作为建议 1 提交主控（见第 3 节）。

限流说明：`rate-limit-per-minute=10`，14 条连打会触发 429。本次跑批脚本内置退避重试，实际执行中**未出现 429**（日志无重试行），全程 14 条均返回 200；未把限流记作功能失败。

**开关关闭验证**：`AI_KNOWLEDGE_RAG_ENABLED=false` 重启 8091 后请求「EQ-0003 质保多久」，`agent.route intent=recommend`（`AgentServiceImpl.routeIntent` 在开关关闭时主动把 `RAG_QA` 降级为 `RECOMMEND`），`citations: 0`，HTTP 200，无异常日志 —— Bean 缺失时的降级路径成立。

#### 6. 尚未解决的问题

1. **端到端 13/14 未达成（7/14）**，卡点在意图路由而非检索（见第 5 节）。需要主控或路由任务扩词后再复跑 `_accept_backend.py`；本会话无权改 `AgentIntentRouter`。
2. **第 2 条「新手拍能拉多少磅」单轮 Top-1 偏差**：语料同构导致，只能靠跨轮焦点（`focusEntityId`）消解；这是任务说明书第 5 节明确接受的取舍（不做实体名强行过滤）。
3. **`pageNo` 恒为 null**：语料无页码来源，按任务要求不编造。

#### 7. 潜在风险

1. **语料真实性（D-07）**：14 条验收用的条款与参数是编造的，上线前必须替换真实资料，否则是对外承诺风险。
2. **外部依赖三连**：每问 2~3 次外调（DashScope 嵌入 + Milvus + DashScope 精排），无缓存。Embedding 单次 ~200-400ms，精排 ~200ms；QPS 上去后延迟与费用线性增长，且 DashScope 限流会直接吃掉召回质量（精排失败退回 RRF 归一化分，门禁语义变松）。
3. **PG 无连接池**：每请求新建 2 次连接（实体解析 + 父块回查）。本地可忽略，高并发需换池化实现，但**必须避开 DataSource Bean 冲突**（见建议 3）。
4. **映射依赖 PG**：`doc_id → entity_id` 靠 `rag_documents`。语料重建（`_ingest_rag.py`）期间若 `rag_documents` 先清后插，会出现短窗口「编码解析不到 → 退化为只按 type 过滤」，召回精度临时下降。
5. **RRF 归一化分不是语义相关性**：精排关闭时 `score` 只表达名次，`knowledge-min-score=0.35` 的门禁含义随之改变（变成「至少在两路里排过名次」）。
6. **`hm.knowledge.milvus.recall-limit` 与 `limit` 关系**：融合后最多取 `min(limit, recall*2)`；若有人把 `knowledge-top-k` 调到 10 而 `recall-limit` 仍是 20，父块去重后可能不足 10 条（不是 bug，但会少给证据）。

#### 8. Git Commit ID

见本节末尾（提交后回填）：`2339a36`（`feat(rag): 实现 Milvus+PG 知识检索并接入接缝`，分支 `feat/agent-rag-retriever`，基线 `c62e66d`，**未 push、未合并**；本交付记录为紧随其后的独立 docs 提交）。

#### 9. 集成注意事项

1. 合并顺序：本任务只新增文件，`AgentServiceImpl` 一行未动；`AgentKnowledgeRetriever` 是 `IAgentKnowledgeRetriever` 的**唯一** Bean，合并后不存在多 Bean 冲突。若后续另有人实现该接口，图侧 `ObjectProvider.getIfAvailable()` 会抛 `NoUniqueBeanDefinitionException` → 走降级，需先去掉旧实现。
2. 启动依赖：应用启动**不**依赖 Milvus/PG 可用（PG 连接池与模板懒初始化），三件中间件全挂也能起服务，只是知识问答退化为「没查到」。
3. 端口：本 worktree 联调用 `--server.port=8091`；注意 `application.yml` 默认是 **8088**（不是 8080），主控脚本默认 `--base http://127.0.0.1:8080` 记得显式传 `--base`。
4. 只读约束已遵守：全程未 `docker compose down`、未清库、未重建集合、未重跑 `_ingest_rag.py`，未写任何 PG/Milvus 数据。
5. 若要临时关掉知识问答：`AI_KNOWLEDGE_RAG_ENABLED=false`（Bean 消失，`RAG_QA` 自动降级为 `RECOMMEND`，不是答「没查到」）；只想关精排：`AI_KNOWLEDGE_RERANK_ENABLED=false`。
6. 验收复跑：`python _accept_backend.py --base http://127.0.0.1:8091`（脚本自带 429 退避，别用裸 curl 连打 14 条）。

