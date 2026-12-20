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
