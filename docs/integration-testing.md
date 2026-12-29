# 集成测试

## 选择运行环境

| 要验证什么 | 运行条件和入口 | 如何判断结果 |
| --- | --- | --- |
| 单元测试 | 从仓库根目录运行 `mvn test`；全部模块加 `-Pall-modules` | 看 Surefire 报告。通过不代表真实组件已验证。 |
| 组件集成测试 | 本地全模块运行 `mvn -Pall-modules "-DskipITs=false" verify`。Testcontainers 依赖 Docker；下文两个专项也支持本机发行包。 | 本地非强制模式下，依赖不可用的用例可能跳过。看 Failsafe 中目标用例的结果，不只看构建成功。 |
| 发布前的容器验证 | [CI 工作流](../.github/workflows/ci.yml)在全模块验证中启用 `-Demall.integration.require-docker=true` 和千表演练。 | 无法启动必需容器时应失败；本地跳过或原生组件测试不能替代这道门禁。 |
| 已部署服务的冒烟测试 | 先启动隔离环境中的服务和依赖，按场景设置 `EMALL_RUN_*_IT=true`。 | 不开对应开关则跳过；开启后缺必需令牌、测试数据或端点不可达都会失败。 |

只运行 Failsafe 阶段可用 `mvn "-DskipITs=false" test-compile failsafe:integration-test failsafe:verify`。不要加 `-DskipTests`，它也会跳过集成测试。

## 当前覆盖

- `common`：MySQL 事务、Kafka Outbox/DLT、Redis 原语、Snowflake worker 租约、分片路由与路由索引。
  `ShardBacklogMySqlIT` 默认建 2 个库、每库 8 张表；完整 CI 使用 16 个库、每库 64 张表。
  它只操作扩展创建的临时 MySQL，先在租约持有期间强制终止子 JVM，再用两个 Worker 处理积压。
  一张表不可用期间，健康表仍须全部完成；恢复后逐表核实仅提交一次。日志另报空载及恢复期间的本地点查 P99。
- `order`：支付消费意图与消费记录原子提交、失败回滚、重启补偿、下游事务边界、支付取消竞争、订单与 Outbox 原子更新。
  `PaymentEventConsumerTransactionIT` 在 H2 上运行；`PaymentEventConsumerMySqlIT` 使用 MySQL 8.4 和生产 Flyway
  迁移运行同一组事务契约。后者还可启动真实 Kafka，在 MySQL 提交前后各终止一次独立消费者进程，
  核对同组接管、位点和支付绑定。库存 RPC 为替身；H2 不验证 Kafka 接管。
- `smoke`：本地模拟下单支付，以及接入环境的鉴权、幂等、补偿、对账和内部操作安全。
- `chaos`：混沌清单、Kubernetes 清单、Docker Compose 拓扑、可观测配置、安全和灰度清单。
- 订单、支付、库存和商品模块用行为测试验证权限边界、资金状态、Saga 和并发写入。外部身份提供方是否能签发兼容令牌，需要在接入环境另验。

## 环境开关

按[项目首页](../README.md)启动本地 Compose 后，从仓库根目录验证一次模拟下单支付：

```powershell
$env:EMALL_BASE_URL = "http://localhost:8080"
$env:EMALL_RUN_CHECKOUT_IT = "true"
mvn -pl smoke "-DskipITs=false" "-Dit.test=CheckoutEndToEndIT" verify
Remove-Item Env:EMALL_RUN_CHECKOUT_IT
```

该用例使用固定测试用户，不验证登录。模拟回调使用的 `EMALL_PAYMENT_CALLBACK_SECRET` 要与隔离环境的支付服务一致；不要连接真实支付渠道。要验证已签发令牌的交易链路，按项目首页运行 `authenticated` 冒烟模式。

其他场景所需的凭据和数据如下：

| 开关 | 前置条件 |
| --- | --- |
| `EMALL_RUN_GATEWAY_CONTRACT_IT` | `EMALL_SMOKE_SETUP_ACCESS_TOKEN` 具有商品、库存操作权限。 |
| `EMALL_RUN_IDEMPOTENCY_IT` | 除上述准备数据的令牌外，还需 `EMALL_SMOKE_SHOPPER_ACCESS_TOKEN` 和与其匹配的 `EMALL_SMOKE_USER_ID`。 |
| `EMALL_RUN_COMPENSATION_IT` | 订单、库存、支付的内部端点可达，配置 `EMALL_INTERNAL_OPERATIONS_TOKEN`；用例会触发补偿。 |
| `EMALL_RUN_RECONCILIATION_IT` | 需要内部运维令牌和匹配的测试账单：`EMALL_RECONCILIATION_PAYMENT_ID`、`EMALL_RECONCILIATION_AMOUNT`、`EMALL_RECONCILIATION_CHANNEL_TRADE_NO`。 |
| `EMALL_RUN_INTERNAL_SECURITY_IT`、`EMALL_RUN_OBSERVABILITY_IT` | 前者直连内部操作端点验证拒绝访问，后者检查各服务的管理端点。地址覆盖项见 [smoke 用例](../smoke/src/test/java/com/emall/smoke)。 |

## 库存已预占但下单未收到响应

`trade-core` 的下单 HTTP 路径为报价和库存调用共享一个本地截止时间。默认总预算 1100 ms，
每次最多尝试 2 次（含首次），只对 GET、HEAD 和显式登记的幂等库存预占 POST 重试。
预占重试复用正文中的业务请求号作为 `Idempotency-Key`。库存服务仍兼容不带该头的请求；
若请求头和正文业务号不同则返回 400，不扣库存。其他写入即使带此头也不自动重放。
每个服务实例按下游共享重试令牌桶，默认容量 10、每秒补充 5 个。首次请求不消耗令牌；
遇到 `Retry-After` 不在当前调用中等待。对应配置为 `emall.http-client.total-timeout`、
`retry-burst`、`retries-per-second`（后两项同前缀）。此预算不强制中断数据库事务，也不更改 Dubbo。

只运行无需 Docker 的两项回归：

```powershell
mvn -pl inventory,order -am "-DskipITs=false" "-Dit.test=ReservationReplayHttpIT,ReservationReplayContractIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```

`ReservationReplayHttpIT` 在第一次回包前关闭测试连接，核对两次发送的键和数量相同、重复下单只写一条订单事件。
该用例使用内存订单仓库及库存替身；`ReservationReplayContractIT` 另在普通及分桶库存上验证重复预占只生效一次。

要验证真实订单和库存，请在空闲的本地 8080、18083 端口上使用**独立测试环境**，不要连接已有商城：

```powershell
docker compose -p emall-loss-it -f compose.yml -f ops/test/reservation-response-loss.yml up --build --wait
$env:EMALL_BASE_URL = "http://localhost:8080"
$env:EMALL_RUN_RESERVATION_LOSS_IT = "true"
mvn -pl smoke "-DskipITs=false" "-Dit.test=ReservationResponseLossIT" verify
Remove-Item Env:EMALL_RUN_RESERVATION_LOSS_IT
docker compose -p emall-loss-it -f compose.yml -f ops/test/reservation-response-loss.yml down
```

测试代理只丢弃本次请求的第一条成功预占响应，收到库存服务的 HTTP 202 后才断开连接。
验收条件：总共转发两次预占、丢一次回包；相同请求再次下单返回原订单号，订单为 `CREATED`；
新 SKU 的 5 件库存只预占 2 件，售出 0 件。测试代理不进入默认 Compose、应用制品或生产部署。

## 复现发号租约丢失

使用隔离的 MySQL、两个 Redis 进程和路由服务。以下路径指向发行包，不要连接已有业务库。

```powershell
mvn -Pall-modules -pl routing -am "-DskipITs=false" "-Dfailsafe.failIfNoSpecifiedTests=false" `
  "-Dit.test=WorkerWindowFailoverIT,RedisWorkerIdLeaseIT,DirectoryBackupRestoreIT,DirectoryReplicaPromotionIT" `
  "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" "-Demall.redis.executable=D:\tools\redis-server.exe" verify
```

`WorkerWindowFailoverIT` 先确认副本同步过标记，再断开复制。旧主成功授予 worker 77 后，提升尚未收到该租约的副本。
旧进程仍在发号时，新进程不能取得重叠窗口；旧窗口结束后新进程才能用相同编号发号。另验同时竞争、迟到续租和错误令牌。
目录库的切主与定点恢复测试需要本机 MySQL 完整发行包，不能用跳过代替通过。部署限制见[发号租约与切主](../ops/helm/emall/README.md#发号租约与切主)。

## 复现分片切换与库存接管

从仓库根目录执行。先构建库存服务，确认打包成功再运行第二条命令；两次构建须使用同一份源码。

```powershell
mvn -Pall-modules -pl inventory -am "-DskipTests" package
$shardTests = 'ShardSwitchMySqlIT,SharedShardAuditMySqlIT,SharedShardFenceMySqlIT,SharedShardCopyMySqlIT'
$shardTests += ',SharedShardBusinessSchemaMySqlIT,SharedShardHandoffMySqlIT,InventoryShardHttpIT,ColdDirectoryRecoveryIT'
mvn -Pall-modules -pl routing -am "-DskipITs=false" "-Dfailsafe.failIfNoSpecifiedTests=false" `
  "-Dit.test=$shardTests" `
  "-Demall.inventory.rpc-jar=$PWD\inventory\target\inventory-0.1.0-SNAPSHOT.jar" `
  "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" "-Demall.redis.executable=D:\tools\redis-server.exe" `
  "-Demall.kafka.home=D:\tools\kafka_2.13-3.7.1" verify
```

检查 `routing/target/failsafe-reports` 中八个测试类均执行且无跳过。使用隔离的测试数据库，不接入线上数据库。

- `ColdDirectoryRecoveryIT`：使用 MySQL 权威目录、HTTP 客户端和 Redis。订单与支付各两个业务库，
  分别验证冷缓存只查一次、错误提示最多回查一次、TTL 回填、目录中断拒写和分页续建。
  本用例使用静态物理布局和分片数据源直接查询，覆盖的是业务键回源，不是跨机器切主。
- `ShardSwitchMySqlIT`：双 MySQL 实例、两个 routing 应用，覆盖分段边界、末行差异、同版本竞争和反向复制回切。
- `SharedShardAuditMySqlIT`：两端共享表中的非目标行不同，验证按业务键比较目标分片、拒绝无归属行和超预算扫描。
  另从迁移状态机验证订单基线、确认金额更新、Saga 删除、冻结前的最后一次写入、拒绝未经批准的共享切主与撤销演练。
- `SharedShardHandoffMySqlIT`：H2 目录和见证、两套独立 MySQL、不同物理表名。验证商品分片切换、反向回放和回切，
  以及不回切时的清理。覆盖放写前中断、复制提交后未确认、旧版本与旧证据拒绝、最终主库解除保护和备用库拒写。
  持续读写用例在两个库各保留一个写连接，读线程只在取得有效目录见证后点查。切换和回切分别核对两端拒写、
  放写后读数不回退，以及业务表数量等于成功写入次数。测试的是直接 SQL，不是跨机 HTTP 压测。
- `SharedShardCopyMySqlIT`：用两台临时 MySQL 的不同物理表名验证商品复制，分别在目标提交前、提交后源端确认前
  注入异常，另验回放期间再次写入、空值与二进制字段、唯一键冲突、目标非空、表结构变更、扫描超限及分批重试。
- `SharedShardBusinessSchemaMySqlIT`：从相邻的商品、库存、订单、支付模块读取 Flyway 脚本，在源端和目标端分别
  建库后检查库存分桶流水、支付回调与退款、订单路由发布、幂等记录和事件版本的归属、冻结与撤销。
  覆盖订单、库存、支付的 12 张固定业务归档表，包括在线支付单已移除、历史账单仍需确定归属的情况。
  其中 4 项直接调用 `ArchiveService`，启用动态表名和防全表删除拦截器：检查物理分表进度隔离、库存切换接管、
  归档行冲突或触发器改写后整批回滚，以及并发支付账单归档。核对源行、归档行和检查点，不能只核对行数。
  从订单 V19、库存 V13 升级时核对历史消费记录。另将复制后的去重记录和消费版本恢复到独立库，
  用消费模板重放重复、过期、错误归属及下一版本的消息。另用真实 Kafka 验证以下场景：
  - 消费端在库存事务提交后未提交位点。订单和库存迁移后，同组消费者从位点 1 开始重读，最终提交到 4；
    检查迁移后的去重表、库存余额及相邻分片的事件，不能只看 Kafka 是否收到了消息。
  - 发布子进程收到 Kafka 确认后、写入发布结果前退出。等 30 秒真实租约到期后重放变更、冻结并切换，
    新主重发同一事件。确认 Kafka 收到两条、消费组提交到 2，库存只释放一次。
  - 双分区由同组两个消费者订阅。订单与库存切换后，一个成员未提交最后一条位点就退出。
    检查存活成员分配到两个分区，先识别重复回执，再分别处理新旧库的后续事件。最终提交位点必须分别为 3 和 2。
  三项都使用真实发布器、消费事务和迁移操作，目录阶段由测试提供，库存更新使用测试处理器，不等于全服务联调。
  需保留四个模块的 `src/main/resources/db/migration`，不能只复制 routing 目录运行。
- `SharedShardFenceMySqlIT`：用 MySQL 的 `data_lock_waits` 确认冻结确实等待已写事务；邻居分片仍可写，
  旧快照不能绕过冻结。检查两种哈希、回滚不留变更、删除保留业务键、触发器篡改及见证变化。仅使用测试临时库。
  在写事务提交领取记录前让冻结进入锁等待，提交后必须拒绝冻结。控制行被独占时，旧写入必须得到专用拒写错误，
  不能以锁超时或死锁代替。
- `InventoryShardHttpIT`：两个库存 JVM 共用临时 MySQL、Redis、Kafka。先检查 MySQL 表级读取计数，
  再模拟预占到期并停掉一个实例。核对 `SHARD_HTTP` 中剩余任务和接管后点查次数均大于零，检查流水与 Kafka 消息。
  延迟只包含本地直连 HTTP，不含网关；停机安排在批次之间，不代表代理确认丢失时 Kafka 消息不会重投。

## 复现 1024 分表演练

以下使用本地 MySQL 发行包；使用 Docker 时去掉 `-Demall.mysql.home` 参数。

```powershell
mvn -pl common -am "-DskipITs=false" "-Dit.test=ShardBacklogMySqlIT" "-Dfailsafe.failIfNoSpecifiedTests=false" `
  "-Demall.integration.large-shard-drill=true" "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" verify
```

校验测试未跳过，且 `Backlog drill` 日志明确为 1024 个目标。16 个业务库在同一 MySQL 实例上，
点查不经过网关；不能把这个延迟当作线上接口 SLO，也不能推算多机容量。

## 复现库存竞争与支付接管

将下面两个路径换成 MySQL 8.4.4 和 Kafka 3.7.1 的发行包根目录，不要指向已有数据目录。测试只在本机启动临时实例，并会强制结束测试进程。双 MySQL 和三节点 Kafka 用例需要本机发行包，不能用单容器测试的结果代替。

```powershell
mvn -Pall-modules -pl inventory,order,payment -am "-DskipITs=false" `
  "-Dit.test=InventoryLocalMySqlIT,PaymentPrimaryFailoverIT,PaymentEventConsumerMySqlIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" `
  "-Demall.kafka.home=D:\tools\kafka_2.13-3.7.1" verify
```

在三个模块的 `target/failsafe-reports` 中逐类核对：失败、错误、跳过都应为零。

- `InventoryLocalMySqlIT`：确认与取消竞争不影响其他预占。64 个请求争抢 16 件库存，释放 1 件后，原先被拒绝的请求仍不能占用它，新请求可以。容器验收另跑 `InventoryRepositoryIT`。
- `PaymentPrimaryFailoverIT`：等待从库执行完主库的 GTID 集合，终止主库并手动提升从库。两个支付实例并发重试后，支付和退款各只有一对借贷分录。订单和渠道使用测试替身，不验证自动选主或渠道扣款。
- `PaymentEventConsumerMySqlIT`：消费者在 MySQL 提交前后退出时，位点均未推进。另在提交后同时失去消费者和分区主节点，等待其余两个副本选主，再核对同组重读位点 0、1，提交到 2，业务结果不重复。

订单新消费组从最早**仍保留**的支付消息开始，已有有效位点则从位点继续。
若位点已落后于保留窗口，不能靠重置位点找回已删除的支付消息，须核对渠道账单、支付记录和订单。
