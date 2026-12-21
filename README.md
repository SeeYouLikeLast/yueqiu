# 约个球

面向羽毛球、乒乓球、足球、篮球、网球、排球等球类运动的移动端生活服务项目。项目参考 HMDP 的分层、Redis 缓存、登录拦截、秒杀、关注与 Feed 流模式，结合高德地图、MinIO、RocketMQ，以及 Spring AI Alibaba Graph / Tool Calling / RAG（Milvus + PostgreSQL），提供“找场所、买团购、买装备、约球、看社区、问 AI”的完整演示闭环。

> 当前为学习与演示项目：支付为模拟支付；高德场所为真实 POI 搜索，团购、库存、订单、评价和社区内容由平台本地数据维护。

**当前状态（2026-12-21）**：默认 AI 链路已升级为「规则优先路由 → 顾问子 Agent → 模型自主选工具（含知识检索 RAG 工具）」；后端 276 个自动化测试通过（33 个跳过），前端 83 个 vitest + 8 个 node 测试通过，类型检查与生产构建通过。该结论表示“功能演示可交付”，不等同于具备商业生产系统的支付合规、高可用、灾备和容量承诺。技术边界见 [生产部署、安全、运维与测试](docs/技术文档/12-生产部署安全运维与测试.md)。

## 在线体验

**项目地址：[https://121.40.140.135/](https://121.40.140.135/)**

建议使用手机浏览器访问；桌面浏览器可以打开开发者工具并切换到移动设备模式体验。

> 线上实例仍为早期部署版本；仓库 `main` 新增的顾问子 Agent 与知识库 RAG 需按下方部署说明接入 PostgreSQL / Milvus 并重新部署后生效。

## 项目预览

<table>
  <tr>
    <td align="center"><strong>附近场所</strong><br><img src="assets/readme/home.png" alt="附近运动场所首页" width="240"></td>
    <td align="center"><strong>球友社区</strong><br><img src="assets/readme/community.png" alt="球友社区" width="240"></td>
    <td align="center"><strong>同城约球</strong><br><img src="assets/readme/social.png" alt="同城约球" width="240"></td>
  </tr>
  <tr>
    <td align="center"><strong>装备商城</strong><br><img src="assets/readme/equipment.png" alt="装备商城与秒杀" width="240"></td>
    <td align="center"><strong>AI 助手</strong><br><img src="assets/readme/agent.png" alt="约个球 AI 助手" width="240"></td>
    <td align="center"><strong>核心体验</strong><br>真实场所 · 场馆团购<br>同城约球 · 装备商城<br>社区 Feed · AI 推荐</td>
  </tr>
</table>

## 功能概览

### 移动端业务

- **首页与定位**：浏览器高精度定位优先，接入高德周边 POI、逆地理编码；附近结果不足时后端自动扩大检索半径。
- **场所与团购**：真实场所详情、评分与评价；本地场馆商品支持畅打套餐、单场时段、私教体验、库存、加购和模拟支付。
- **装备商城**：按运动与分类筛选，商品详情、购物车数量调整、普通购买、装备订单。
- **秒杀**：场馆商品和装备分别维护秒杀活动，支持秒杀下单与订单查询。
- **同城约球**：附近球友、发起活动、加入活动；活动按运动、时间、人数、水平、场所筛选，并区分自己发起、他人发起、自己加入。
- **球友社区**：发布/删除动态、图片上传、商品或团购关联、点赞、关注、关注流、用户主页。
- **个人中心**：邮箱登录/注册、密码登录、资料编辑、头像上传、订单与购物车入口。
- **AI 助手**：底部导航和全局悬浮入口；支持会话历史、SSE 阶段进度与 `citations` 流式事件、场所/团购/装备/活动推荐卡片、平台资料问答（质保/预约/退改等）与可点击引用原文预览；“购买团购后发起约球”支持二次确认；推荐出装备后会给出「这款装备质保多久？」等追问按钮。默认由顾问子 Agent 按模型 Tool Calling 自主调度业务工具与 RAG 检索工具，`AI_AGENT_ADVISOR_ENABLED=false` 可一键回退旧四路确定性链路。

### 核心技术能力

- **HMDP 风格认证**：邮件验证码登录/自动注册、密码登录、Redis Token、Token 刷新拦截器、登录拦截器。
- **唯一性与防穿透**：邮箱、用户名等使用布隆过滤器预判，MySQL 唯一索引最终兜底。
- **缓存治理**：缓存空值防穿透、TTL 随机值防雪崩、热点秒杀活动逻辑过期防击穿；高德逆地理编码短缓存。
- **高并发秒杀**：Redis Lua 原子校验与预扣、Redisson 分布式锁、一人一单、数据库唯一索引、RocketMQ 异步落库；MQ 未部署或投递失败时自动降级为同步事务落库。
- **文件存储**：MySQL `file_metadata` 保存元数据，MinIO 保存文件本体；上传校验类型和大小，删除校验所有者。
- **Feed 流**：普通用户采用推模式写入关注者收件箱；大 V 使用拉模式，降低写扩散成本。
- **AI 编排（Graph + 顾问子 Agent）**：Spring AI Alibaba Graph 串联 `beginTurn → understandRequirement → routeIntent → advisorAgent / 回退链路 → persistAnswer`；规则优先路由（人工/寒暄硬规则，业务信号直进子 Agent，模糊消息模型结构化判定），`advisorAgent` 节点通过 Spring AI Tool Calling 让模型自主调用 `searchNearbyPlaces`、`searchJoinableActivities`、`searchEquipment`、`queryPlatformBookingRules`、`retrieveKnowledge`。
- **知识库 RAG**：离线把 29 份平台条款/协议/规则 PDF 切分为 PostgreSQL 父块（`parent_chunks`）与 Milvus 子块（`hbadminton_kb`，`text-embedding-v4` 1024 维 + BM25）；在线检索做实体过滤、dense+BM25 各 20 路 RRF(k=60) 融合、`qwen3.7-text-rerank` 精排、父块回查与 0.35 证据门禁，输出 `[ref-00x]` 引用；`GET /api/agent/knowledge/documents/{docCode}` 可预览整份文档并定位高亮引用章节。
- **AI Grounding 与护栏**：模型只通过工具拿真实卡片与引用（单轮最多回传 6 卡/8 引用）；检索 query 仅接受用户原话或原文子串，指代轮与同轮复合问句自动补实体锚点，模型漏调检索时服务端按资料诉求补检索并强制带证据重答，输出前清洗不存在的 `[ref-xxx]`；工具异常/超时降级为空结果，不编造价格、库存或条款。

## 技术栈

| 层级 | 技术 |
| --- | --- |
| 后端 | Java 21、Spring Boot 3.5、Spring Validation、Spring Mail、Lombok |
| 数据访问 | MyBatis-Plus、MySQL 8.4、PostgreSQL（知识库父块）、Milvus（知识库向量/BM25） |
| 缓存与并发 | Redis 7、Spring Data Redis、Redisson、Lua |
| 消息队列 | RocketMQ 5 |
| 文件存储 | MinIO |
| AI | Spring AI Alibaba Graph、Spring AI ChatClient Tool Calling、DashScope / 通义千问（`qwen-plus`、`text-embedding-v4`、`qwen3.7-text-rerank`） |
| 地图 | 高德 Web 服务 API、JS API 2.0 浏览器定位 |
| 前端 | Vue 3、TypeScript、Vite、lucide-vue-next |
| 部署 | Docker Compose、Nginx、systemd |

## 架构

```text
Vue Mobile Web
  └─ /api
       ├─ Vite Proxy（开发）
       └─ Nginx（生产）
            └─ Spring Boot :8088
                 ├─ MySQL       事实数据、订单、用户、博客、文件元数据、Agent 会话
                 ├─ Redis       Token、验证码、缓存、秒杀库存、Feed、限流、Agent 短期记忆
                 ├─ PostgreSQL  知识库文档元数据与父块（hbadminton_rag）
                 ├─ Milvus      知识库子块 dense + BM25 索引（hbadminton_kb）
                 ├─ RocketMQ    秒杀订单异步消息
                 ├─ MinIO       头像、博客图片、演示素材
                 ├─ 高德 API    场所、逆地理编码
                 └─ DashScope   AI 对话（Tool Calling）、Embedding、Rerank
```

## 目录结构

```text
hm-badminton/
├─ backend/                         # Spring Boot 后端
│  └─ src/main/java/com/hm/badminton/
│     ├─ controller/                # agent、auth、catalog、community、file、place、social、trade
│     ├─ service/                   # Service 接口与 impl 实现
│     │  └─ agent/                  # graph（StateGraph 拓扑）、advisor（子 Agent 与业务工具）、tools（底层查询工具）
│     ├─ rag/                       # 知识库检索：实体解析、Milvus 混合检索、精排、PG 父块回查与文档预览
│     ├─ mapper/                    # MyBatis-Plus Mapper
│     ├─ entity/ dto/ vo/           # 实体、请求 DTO、响应 VO
│     ├─ config/ constants/         # 配置与 Redis 等常量
│     ├─ interceptor/ utils/        # 登录拦截、Token 刷新、上下文、工具
│     ├─ mq/                        # RocketMQ 消费者与消息模型
│     └─ task/                      # 博客归档与清理定时任务
├─ frontend/                        # Vue 移动端单页应用（含引用原文预览弹层与定位工具）
├─ deploy/                          # Windows + WSL 本地中间件编排
│  └─ production/                   # ECS 生产部署包
├─ seed-assets/                     # 演示图片素材
├─ scripts/                         # 启停、轻量数据、接口性能测试脚本
├─ docs/                            # 按功能划分的技术文档
├─ start-dev.bat                    # Windows 一键启动开发环境
└─ stop-dev.bat                     # Windows 一键关闭前后端
```

## 本地开发

### 前置条件

- Windows + WSL2 Ubuntu
- WSL 中 Docker 与 Docker Compose
- JDK 21、Maven、Node.js 18+

### 一键启动

在项目根目录的 Windows PowerShell 中运行：

```powershell
.\start-dev.bat
```

该脚本会：

1. 在 WSL Docker 中启动 MySQL、Redis、RocketMQ、MinIO。
2. 后台启动 Spring Boot `8088` 与 Vite `5173`。
3. 在每次启动前清空 `logs/backend.log`、`logs/frontend.log`。

访问地址：

```text
前端：http://localhost:5173
后端：http://localhost:8088
MinIO Console：http://localhost:9001
```

可选参数：

```powershell
.\scripts\start-dev.ps1 -SkipDocker
.\scripts\start-dev.ps1 -SkipBackend
.\scripts\start-dev.ps1 -SkipFrontend
.\scripts\start-dev.ps1 -OpenWindows
```

关闭前端与后端：

```powershell
.\stop-dev.bat
```

关闭 WSL 中间件：

```bash
cd /mnt/d/Program/java/hm/hm-badminton/deploy
docker compose down
```

## 配置

后端主配置：[application.yml](backend/src/main/resources/application.yml)。不要将真实密码或 API Key 写进 Git；开发和生产均优先使用环境变量。

| 环境变量 | 用途 |
| --- | --- |
| `AMAP_KEY` | 高德 Web 服务 API Key |
| `VITE_AMAP_JS_KEY` | 前端构建使用的高德 JS Key；配置域名白名单，不与 Web 服务 Key 共用 |
| `AI_DASHSCOPE_ENABLED` | 是否启用 DashScope，例如 `true` |
| `AI_DASHSCOPE_API_KEY` | DashScope API Key |
| `AI_MODEL` | 对话模型名，默认 `qwen-plus` |
| `AI_AGENT_ADVISOR_ENABLED` | 默认 `true`：走「路由 → 顾问子 Agent → 模型选工具」；`false` 回退旧四路确定性链路 |
| `AI_KNOWLEDGE_RAG_ENABLED` | 默认 `true`：启用知识库 RAG 工具；`false` 关闭知识检索（不可达时也会降级为空引用） |
| `AI_RAG_EMBEDDING_ENABLED` | 默认 `true`：旧推荐链路软知识 RAG 的向量检索开关，失败时退化关键词检索 |
| `MILVUS_URI` / `MILVUS_COLLECTION` | Milvus 地址与集合名，默认 `http://127.0.0.1:19530` / `hbadminton_kb` |
| `RAG_PG_URL` / `RAG_PG_USER` / `RAG_PG_PASSWORD` | 知识库 PostgreSQL，默认 `jdbc:postgresql://127.0.0.1:5432/hbadminton_rag` |
| `DASHSCOPE_EMBEDDING_URL` | Embedding 接口地址（默认 DashScope 兼容模式） |
| `MAIL_USERNAME` / `MAIL_PASSWORD` | QQ 邮箱与 SMTP 授权码 |
| `MYSQL_URL` / `MYSQL_USERNAME` / `MYSQL_PASSWORD` | 数据库连接配置 |
| `REDIS_HOST` / `REDIS_PORT` | Redis 连接配置 |
| `MINIO_ENDPOINT` | Java 上传文件时使用的 MinIO 内部地址；公开图片统一由 Nginx 的 `/objects/` 路径直连 MinIO |
| `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` | MinIO 访问凭据 |
| `JWT_SECRET` | 生产环境 JWT 密钥 |

PowerShell 示例：

```powershell
$env:AMAP_KEY="你的高德Key"
$env:VITE_AMAP_JS_KEY="你的高德JSKey"
$env:AI_DASHSCOPE_ENABLED="true"
$env:AI_DASHSCOPE_API_KEY="你的DashScopeKey"
$env:AI_MODEL="qwen-plus"
$env:MAIL_USERNAME="你的QQ邮箱"
$env:MAIL_PASSWORD="你的QQ邮箱SMTP授权码"
.\start-dev.bat
```

## 数据与初始化

- 开发环境的 `schema.sql`、`data.sql` 会在启动时重建轻量演示数据，适合调试，不应保存真实业务数据。
- 生产环境使用 [application-prod.yml](backend/src/main/resources/application-prod.yml)，已关闭自动 SQL 初始化，服务重启不会清表。
- 演示图片位于 `seed-assets/generated`，由脚本上传到 MinIO；MySQL 只保存对象元数据和访问地址。
- 演示数据只服务于功能和 AI 推荐差异性展示，生产重启不会自动重建数据。
- 知识库语料（29 份条款/协议/规则 PDF）需离线切块写入 PostgreSQL `hbadminton_rag` 与 Milvus `hbadminton_kb`（脚本与语料位于仓库外的离线目录，不随 Java 服务启动）；`deploy/` 的默认中间件编排不包含 PostgreSQL / Milvus，本地与生产需自行准备并通过上述环境变量指过去。两者不可达时 RAG 工具返回空引用并降级，不影响基础聊天和推荐。

## API 概览

开发环境由 Vite 将 `/api/*` 转发到后端并去掉 `/api` 前缀；生产环境由 Nginx 完成同样的转发。下列为前端使用的 API 前缀：

| 模块 | 前缀 | 代表接口 |
| --- | --- | --- |
| 认证与用户 | `/api/auth` | 验证码、登录、当前用户、资料、定位、公开主页 |
| 运动与分类 | `/api/sports`、`/api/categories/{type}` | 运动目录、场所/装备分类 |
| 场所 | `/api/places`、`/api/venues` | 高德附近场所、逆地理编码、场所评价 |
| 商品 | `/api/items/{type}` | 场馆商品/装备列表、详情、场馆库存 |
| 购物与支付 | `/api/cart`、`/api/payments`、`/api/orders/{type}` | 加购、购物车结算、支付、订单 |
| 秒杀 | `/api/seckill/{type}` | 场所/装备秒杀查询与抢购 |
| 社区 | `/api/blogs`、`/api/follows` | 博客、点赞、关注、关注 Feed |
| 约球 | `/api/social` | 球友、资料、活动、加入活动、购买后发起活动 |
| 文件 | `/api/files` | 上传、列表、下载、预签名 URL、删除 |
| AI | `/api/agent` | 状态、会话、消息、聊天、SSE 流式聊天（`/chat/stream`）、知识文档全文预览（`/knowledge/documents/{docCode}`）、删除会话 |

完整接口、调用链和数据设计见 [技术文档索引](docs/README.md)。

## 生产部署

生产部署文件统一位于 [deploy/production](deploy/production)：

- `docker-compose.yml`：MySQL、Redis、RocketMQ、MinIO，仅绑定 `127.0.0.1`。
- `.env.example`：Docker 密码和镜像模板。
- `app.env.example`：Spring Boot 生产环境变量模板。
- `nginx/`：静态前端、`/api` 与 `/objects` 反向代理。
- `systemd/`：后端守护服务。
- `initialize-demo-data.sh`：仅首次初始化演示数据库。
- `upload-demo-assets.sh`：仅首次上传 MinIO 演示图片。

2GB ECS 使用 `prod,lite` Profile，默认不启动 RocketMQ；完整异步消息链路见 [生产部署说明](deploy/production/README.md)。生产编排目前未包含知识库所需的 PostgreSQL / Milvus；如需启用知识库 RAG，请将 `MILVUS_URI`、`RAG_PG_URL` 指向可回环/内网访问的实例（不要对公网开放 5432 / 19530），2GB 轻量实例建议设 `AI_KNOWLEDGE_RAG_ENABLED=false` 或 `AI_AGENT_ADVISOR_ENABLED=false` 以降低依赖与内存占用。

详细步骤见 [生产部署说明](deploy/production/README.md)。部署到中国大陆 ECS 前，请准备域名与 ICP 备案；生产安全组仅开放 `80/443`，SSH `22` 仅允许自己的公网 IP，禁止开放 MySQL、Redis、RocketMQ、MinIO、后端端口。

## 相关文档

- [技术文档索引](docs/README.md)
- [系统架构与请求链路](docs/技术文档/01-系统架构与请求链路.md)
- [秒杀与 RocketMQ 异步落库](docs/技术文档/06-秒杀与RocketMQ异步落库.md)
- [AI 助手 Agent、Graph、SSE 与 RAG](docs/技术文档/10-AI助手Agent-Graph-SSE与RAG.md)
- [Agent 高级知识学习指南：HMDP / Graph / RAG / SSE](docs/技术文档/13-Agent高级知识学习指南-HMDP-Graph-RAG-SSE.md)
- [生产部署、安全、运维与测试](docs/技术文档/12-生产部署安全运维与测试.md)

## 安全提醒

- `.env`、`app.env`、邮箱 SMTP 授权码、DashScope Key、JWT 密钥、生产数据库密码不得提交 Git。
- 高德 JS Key 应在高德控制台限制允许的 Web 域名；Web 服务 Key 不应暴露在前端代码中。
- 首次上传前优先使用 GitHub 私有仓库；若密钥曾进入提交历史，应立即轮换，而不是只依赖 `.gitignore`。
- 当前 MinIO Bucket 为公开读，适合头像和博客图片，不适合任何私密附件；商业化前应拆分公开与私有 Bucket。
