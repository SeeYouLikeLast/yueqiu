# 秒杀 V2 隔离集成环境（仅一次性测试）

此目录保留实际验证过的项目 `hm-sk-v2-test-20261013` 配置。不是生产部署模板。所有发布端口绑定 `127.0.0.1`；MySQL 数据使用 tmpfs，Redis 不做持久化，MQ 单 Broker。停止/重建容器可能丢失测试数据，不能据此推断生产可靠性。

依赖为 MySQL 8.4、Redis 7.4、RocketMQ Broker/NameServer 5.3.2。镜像镜像站地址沿用本次环境；在自己的环境中审查镜像来源与 digest。MySQL 的 `isolated-v2-test-only` 是公开的一次性测试口令，禁止复用于任何其他环境。原生 3306、其他 Docker 项目均不属于此工具的目标。

从仓库根目录运行（PowerShell，WSL Ubuntu-24.04 Docker 已可用）：

```powershell
# 首次创建才加 -Start；已有父任务环境时不加，避免重建服务。
./deploy/seckill-v2-test/prepare.ps1 -Start
$env:SECKILL_V2_TEST_MYSQL_PASSWORD = 'isolated-v2-test-only'
./deploy/seckill-v2-test/verify.ps1 -Live
# 只渲染生产配置：逐项缺失应拒绝、完整注入应一致；不启动生产容器。
./deploy/seckill-v2-test/verify-production-config.ps1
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

fixture 在 CREATE 后的初始化/SMTP取得异常时清理自己刚创建的精确 schema；关闭时分别尝试各活动键、token、应用、SMTP、数据库，一项失败仍继续，次级异常保留为 suppressed。实际MySQL故障回归可独立运行 `mvn -B '-Dtest=SeckillV2LiveFixtureCleanupTest' '-DseckillV2.live=true' test`（需上述隔离口令），不启动应用/Broker、不发邮件。中断/强杀仍可能留下资源，禁止把异常清理能力解释为可按前缀批量删库。

浏览器验收专用会话（先确认 8088 空闲；不要与 live suite 同时运行）：

```powershell
cd backend
mvn -B '-Dtest=SeckillV2BrowserSessionTest' '-DseckillV2.live=true' '-DseckillV2.browser=true' test
```

会话启动后输出 `BROWSER_READY` 的临时 token、活动编号和精确临时库名，最多保留 45 分钟。该 token 仅用于当前隔离环境，会出现在本地进程stdout/ignored运行日志；不得提交或分享日志，清理fixture会删除其Redis登录键。为支持真实UI登录，测试另为`test93001@example.invalid`预置一次性验证码`629301`（15分钟TTL）；选择原登录表单的验证码登录，直接提交，不点击发验证码。该fixture既不调用SMTP发验证码，也不修改Auth；成功登录按原逻辑消费验证码。会话恢复默认扫描频率以便支付通知/MQ3自动推进。前端需要 `VITE_SECKILL_V2_ENABLED=true`；现有 Vite 代理指向本地 8088。若 8088 已占用，停止本次启动并另设测试专用代理，不能终止占用者。

不要并发运行两个使用不同数据库却共用上述固定 Topic/消费组的测试会话；消息可能被另一数据库的消费者领取。双实例能力测试在同一临时数据库内执行。

## 同 WSL 时钟的 Linux/JDK21 对照执行

这不是 Windows 路径的绕过开关：它只把应用与已运行的隔离 Broker 放在同一 WSL 内核时钟下，保持500ms早投递门限、总8秒启动预算和业务期限。2026-10-18历史对照9/9通过；2026-10-19集中修复的最终源码又一次9/9通过，新增MQ3本次publication客户端ID对应ACK和MQ1/MQ2实际并发断言。Windows历史失败仍未消除，早期wall/monotonic样本差异也保留；少量成功不证明时钟根因或稳定性。不要循环执行追绿，不要修改系统时钟。先按上文准备三Topic/四group，停止其他使用相同Topic的测试应用。

准备完整 Linux x64 **glibc** JDK21归档（不是JRE），下载源为[官方Adoptium元数据API](https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse)。本次使用[Temurin21.0.12.1+1归档](https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_x64_linux_hotspot_21.0.12.1_1.tar.gz)，207473347字节，SHA256=`ce79869e1307ed8ee1e2baa86a412b1eb5b75d10a01006d788a6f968bcfaee94`；脚本强制校验此版本，不接受任意替换。未提交归档。Maven3.9.15发行包和已解析完整依赖的本地repository需预先存在；执行是offline，缺依赖就失败，不修改镜像/全局代理。缓存载体镜像为Ubuntu24.04/glibc的RocketMQ5.3.2固定digest，仅运行shell/JDK，**不启动另一个Broker**。Alpine/musl载体不兼容该归档。

以下在WSL shell运行，先改四个本地路径并检查。密码通过环境传入，禁止使用生产口令；本目录的公开一次性隔离口令见上文。载体临时工作卷接收源码和缓存副本，原始目录全部只读，不与Windows target冲突。时区仅固定测试JVM为Asia/Shanghai，不修改时钟。

```sh
task6_root=/mnt/d/Program/java/hm/hm-badminton-seckill-v2
task6_jdk=/absolute/path/temurin21-linux-x64.tar.gz
task6_maven=/mnt/d/ProgramApp/Java/Maven/apache-maven-3.9.15
task6_m2=/mnt/c/Users/Liu/.m2/repository
: "${SECKILL_V2_TEST_MYSQL_PASSWORD:?export disposable test credential first}"
task6_exp=hm-sk-v2-linux-$(cat /proc/sys/kernel/random/uuid)
task6_logdir="$task6_root/.superpowers/sdd/2026-10-13-seckill-three-mq/$task6_exp"
mkdir -p "$task6_logdir"
docker volume create --label hm.seckill.experiment=true "$task6_exp"
docker run --pull never --name "$task6_exp" --network host --user 0:0 --read-only \
  --cap-drop ALL --security-opt no-new-privileges --memory 4g --cpus 4 \
  --tmpfs /tmp:rw,exec,size=256m \
  --mount "type=volume,source=$task6_exp,target=/experiment" \
  --mount "type=bind,source=$task6_root/backend,target=/readonly-src,readonly" \
  --mount "type=bind,source=$task6_m2,target=/readonly-m2,readonly" \
  --mount "type=bind,source=$task6_maven,target=/readonly-maven,readonly" \
  --mount "type=bind,source=$task6_jdk,target=/readonly-jdk.tar.gz,readonly" \
  --mount "type=bind,source=$task6_root/deploy/seckill-v2-test/verify-linux.sh,target=/run-experiment.sh,readonly" \
  -e SECKILL_V2_TEST_MYSQL_PASSWORD --entrypoint /bin/sh \
  docker.m.daocloud.io/apache/rocketmq@sha256:4a80ff5cd4b0a3d3ef6dc338ce2028a85bd995648cb3aa5c3e753746d2dbc587 \
  /run-experiment.sh > "$task6_logdir/run.log" 2>&1
task6_exit=$?
printf 'container/test exit=%s\n' "$task6_exit"
docker cp "$task6_exp:/experiment/surefire-reports" "$task6_logdir/"
# 核实上面生成的确切名称后，只清理本次载体和副本卷；不停止四个隔离依赖。
docker inspect "$task6_exp" --format '{{.State.Status}} {{.State.ExitCode}}'
docker rm -v "$task6_exp"
docker volume rm "$task6_exp"
```

`verify-linux.sh`先以`mktemp -d /experiment/hm-sk-v2-linux.XXXXXXXX`创建自身目录并校验前缀，校验归档后以`cp -R`拷贝源码与依赖，仅在该**副本**下删除`_remote.repositories`镜像来源记录以支持离线复用；原缓存/传入源码不变，不删除传入路径。脚本不拉镜像或操作其他容器，README命令用`--pull never`只接受已审查缓存。JDK版本/进程时区、起止UTC、Maven结果均输出，单次Maven最多180秒（124表示超时，不是通过）。九场景中的SQL约束异常/SMTP拒绝日志是预期故障注入，最终仍须检查Surefire计数和实际退出码，不能只看局部成功行。相对本次实际成功对照，该脚本新增自身mktemp边界和外部执行上限并做语法/安全检查；没有因此重跑九场景，不能声称这些包装改动已额外实测完整suite。

清理只能在任务资源完成交接后针对这个确切 compose 项目进行。脚本不自动停止依赖，也不调整 WSL/宿主机时钟。生产时间同步、Redis/Broker 容灾、容量与邮件入箱均未由此测试环境验证。
