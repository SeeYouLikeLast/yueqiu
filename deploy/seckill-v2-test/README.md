# 秒杀 V2 隔离集成环境（仅一次性测试）

此目录保留实际验证过的项目 `hm-sk-v2-test-20261013` 配置。不是生产部署模板。所有发布端口绑定 `127.0.0.1`；MySQL 数据使用 tmpfs，Redis 不做持久化，MQ 单 Broker。停止/重建容器可能丢失测试数据，不能据此推断生产可靠性。

依赖为 MySQL 8.4、Redis 7.4、RocketMQ Broker/NameServer 5.3.2。镜像镜像站地址沿用本次环境；在自己的环境中审查镜像来源与 digest。MySQL 的 `isolated-v2-test-only` 是公开的一次性测试口令，禁止复用于任何其他环境。原生 3306、其他 Docker 项目均不属于此工具的目标。

从仓库根目录运行（PowerShell，WSL Ubuntu-24.04 Docker 已可用）：

```powershell
# 首次创建才加 -Start；已有父任务环境时不加，避免重建服务。
./deploy/seckill-v2-test/prepare.ps1 -Start
$env:SECKILL_V2_TEST_MYSQL_PASSWORD = 'isolated-v2-test-only'
./deploy/seckill-v2-test/verify.ps1 -Live
```

`prepare.ps1` 校验 compose、检查四个隔离端口、显式创建三个 Topic 与四个消费组。Topic 必须先于应用启动可用；不能依赖第一条启动探针临时建 Topic 后立刻获取路由。首次创建后若 MySQL 尚在初始化，等待就绪再运行；脚本错误会停止，不掩盖失败。未运行任何实际部署。

| 依赖 | 宿主机环回端口 |
|---|---|
| MySQL | 23307 |
| Redis | 26379 |
| NameServer | 29876 |
| Broker / VIP / HA | 20911 / 20909 / 20912 |

`SeckillV2LiveFixture` 只允许 `-DseckillV2.live=true`，连接写死上述环回依赖，先创建随机 `hm_seckill_v2_live_<32位hex>` 空库，再核对实际 JDBC URL 与 catalog，才运行旧 DDL 与显式 V2 增量迁移；不运行 `data.sql`。Spring 启动始终指定 `spring.sql.init.mode=never`。退出正常路径按白名单删除自己创建的库、活动 Redis 键和测试登录 token，不执行 FLUSHALL 或跨项目清理。中断进程可能留下测试库，应按日志中的精确库名核对后清理，禁止按模糊前缀批量删除。

测试启动真实生产组件扫描、MVC/鉴权、事务/Mapper、RocketMQ 容器和定时探针；测试配置类从扫描排除，没有替换 V2 Bean。数据库扫描周期在测试中延长到一小时，由测试显式调用同一生产扫描方法；三个 MQ 消费者一直运行。SMTP 是 JVM 内环回 TCP 服务，无转发能力，仅 `example.invalid` 地址；覆盖接受、451、550、接受 DATA 后断连。MinIO 指向环回不可用端口，AI 不触发请求。

浏览器验收专用会话（先确认 8088 空闲；不要与 live suite 同时运行）：

```powershell
cd backend
mvn -B '-Dtest=SeckillV2BrowserSessionTest' '-DseckillV2.live=true' '-DseckillV2.browser=true' test
```

会话启动后输出 `BROWSER_READY` 的临时 token、活动编号和精确临时库名，最多保留 45 分钟。仅将该 token 用于当前隔离环境；测试结果中不保存它。为支持真实UI登录，测试另为`test93001@example.invalid`预置一次性验证码`629301`（15分钟TTL）；选择原登录表单的验证码登录，直接提交，不点击发验证码。该fixture既不调用SMTP发验证码，也不修改Auth；成功登录按原逻辑消费验证码。会话恢复默认扫描频率以便支付通知/MQ3自动推进。前端需要 `VITE_SECKILL_V2_ENABLED=true`；现有 Vite 代理指向本地 8088。若 8088 已占用，停止本次启动并另设测试专用代理，不能终止占用者。

不要并发运行两个使用不同数据库却共用上述固定 Topic/消费组的测试会话；消息可能被另一数据库的消费者领取。双实例能力测试在同一临时数据库内执行。

清理只能在任务资源完成交接后针对这个确切 compose 项目进行。脚本不自动停止依赖，也不调整 WSL/宿主机时钟。生产时间同步、Redis/Broker 容灾、容量与邮件入箱均未由此测试环境验证。
