# 技术决策记录

> 只记「为什么这么选」和「为什么不选另一个」，不记怎么实现（实现看代码）。

## D-01 分流用纯规则，不让模型选链路

**决策**：`AgentIntentRouter` 用关键词 + 句长 + 意图标签做规则判定，模型不参与选择。

**原因**：模型选链路是「不可解释 + 不可回归」的错误源；误判一次就是整轮答非所问，
且无法用单测锁住。规则可单测、可灰度、出错能精确定位。

**代价**：口语化长句的意图覆盖不完美。因此分母设为保守的 `recommend`——
宁可把资料问题当推荐处理（用户能看到真实卡片），也不要把推荐需求错判成闲聊（用户拿到一句废话）。

**待评估**：后续若规则误判率可测，可加「模型只做二分类复核」而非让模型直接选路。

## D-02 加空节点 `joinToolBranches` 做扇入屏障

**决策**：`queryPlacesAndProducts` ∥ `queryEquipment` 后先汇聚到空节点，再串行 `queryActivities`。

**原因**：`CompiledGraph` 校验「并行分支必须汇聚到同一节点」，分支各自通向不同节点会抛
`parallel node [...] must have only one target`。而约球必须知道「是哪个场地」，不能与场所并行。

**代价**：约球多等一次装备查询（MySQL，毫秒级）。换来的是约球一定拿得到 placeId。

**备选（已否）**：让约球也并行、事后按 placeId 过滤 —— 高德搜索与 MySQL 时序不确定，会漏活动。

## D-03 约球按 `place_id` 绑定，不用 `venue_id`

**决策**：`ActivityAgentTool.searchJoinableActivitiesAtPlace` 用 `sport_activities.place_id`
（高德 POI id）匹配场所卡片 `action.id`。

**原因**：`venue_id` 指向本地 `place` 表，场所卡片来自高德 POI，两套 id 不同源，硬关联 0 命中。

**兜底**：历史 `DEMO_*` 数据 `place_id` 匹配不到，退回「同城同球类」并标 `placeBinding=city`，
选择器提示词禁止把它说成同一场地。

## D-04 `enrichKnowledge` 降级为可选证据

**决策**：RAG 增补只在 recommend 路径执行，带超时，失败只记 `RAG_DEGRADED` + 0 条证据。

**原因**：RAG 是「软知识」（评价、心得），不该有能力阻断硬业务链路（价格、库存、可约时段）。
独立问答需求由 `retrieveKnowledge / answerKnowledge` 承担。

## D-05 focus 锚点仅在出现指代时用于过滤

**决策**：`focusEntityType/Id/Label` 跨轮持久化，但只有本轮消息含「这个/那个/这家」等指代时
才作为检索实体过滤条件。

**原因**：无条件套用会把上一轮场馆锚点套到「球拍拉多少磅」这种全新问题上，导致召回错误实体。

## D-06 `IAgentKnowledgeRetriever` 先留空接缝

**决策**：图改造阶段只定义接口，不实现；`knowledge-rag-enabled=false` 可一行回退。

**原因**：图改造与检索实现是两个独立风险面。先让图能在「无检索器」情况下正确降级，
再接真实检索 —— 这样任何一侧出问题都能单独定位，且回退成本是一行配置。

## D-07 语料里的技术参数与质保条款是编造的

**决策**：验收用编造语料，上线前必须替换真实资料。

**原因**：检索链路验证不需要真实参数；但编造内容一旦上线就是对外承诺风险。
**这是上线前必须清除的阻塞项**，已在 `development-plan.md` 列为 TASK-006。
