# 集成测试

本文记录 eMall 的生产级集成测试分层、当前覆盖、环境开关和本地限制。

## 执行分层

- Surefire 测试：`mvn test`，执行 Maven 单元测试阶段，默认匹配 `*Test.java`。
- 全模块验证：`mvn -Pall-modules verify -DskipITs=false`，执行编译、Checkstyle、Surefire、打包和 Failsafe 集成测试。
- 只跑 Failsafe 集成测试：`mvn -DskipITs=false test-compile failsafe:integration-test failsafe:verify`。
- Testcontainers 测试：需要 Docker，用真实 MySQL、Redis、Kafka 等组件验证行为。
- Smoke 测试：需要真实运行的服务，并通过 `EMALL_RUN_*_IT` 环境变量显式开启。
- 配置和清单测试：验证 Kubernetes、Docker Compose、Prometheus、Grafana、混沌清单等文件。

不要用 `mvn -DskipTests -DskipITs=false verify` 作为“只跑集成测试”的命令；`skipTests` 会让 Failsafe 也跳过测试。

## 当前覆盖

- `common`：MySQL 事务、Kafka Outbox/DLT、Redis 原语、Snowflake worker 租约、分片路由与路由索引。
  `ShardBacklogMySqlIT` 默认建 2 个库、每库 8 张表；完整 CI 使用 16 个库、每库 64 张表。
  它只操作扩展创建的临时 MySQL，先在租约持有期间强制终止子 JVM，再用两个 Worker 处理积压。
  一张表不可用期间，健康表仍须全部完成；恢复后逐表核实仅提交一次。日志另报空载及恢复期间的本地点查 P99。
- `order`：支付消费意图与消费记录原子提交、失败回滚、重启补偿、下游事务边界、支付取消竞争、订单与 Outbox 原子更新。
  `PaymentEventConsumerTransactionIT` 在 H2 上运行；`PaymentEventConsumerMySqlIT` 使用 MySQL 8.4 和生产 Flyway
  迁移运行同一组事务契约。后者还可启动真实 Kafka，在 MySQL 提交前后各终止一次独立消费者进程，
  核对同组接管、位点和支付绑定。库存 RPC 为替身；H2 不验证 Kafka 接管。
- `smoke`：带真实身份令牌的下单支付闭环、补偿恢复、对账、可观测、网关路由、幂等和内部操作安全。
- `chaos`：混沌清单、Kubernetes 清单、Docker Compose 拓扑、可观测配置、安全和灰度清单。
- 订单、支付、身份、库存、商品等核心模块使用行为测试验证权限边界、资金安全、Saga、资源回收和并发限制；
  已删除只读取源码并断言字符串的伪集成测试。

## 环境开关

Smoke 集成测试默认不会访问真实环境，必须显式设置环境变量：

```powershell
$env:EMALL_RUN_CHECKOUT_IT="true"
$env:EMALL_RUN_COMPENSATION_IT="true"
$env:EMALL_RUN_RECONCILIATION_IT="true"
$env:EMALL_RUN_OBSERVABILITY_IT="true"
$env:EMALL_RUN_GATEWAY_CONTRACT_IT="true"
$env:EMALL_RUN_IDEMPOTENCY_IT="true"
$env:EMALL_RUN_INTERNAL_SECURITY_IT="true"
$env:EMALL_SMOKE_SETUP_ACCESS_TOKEN="<具备 product、inventory 服务权限的访问令牌>"
$env:EMALL_PAYMENT_CALLBACK_SECRET="<与 payment 服务 mock 渠道一致的回调密钥>"
mvn -pl smoke -DskipITs=false verify
```

`EMALL_RUN_*_IT` 未设置时，对应真实环境测试会被跳过。默认结账测试使用本地交易核心版，模拟渠道的签名密钥要与支付服务一致。独立鉴权与 Dubbo 拓扑使用 `authenticated` 冒烟模式。

## 库存已预占但下单未收到响应

`trade-core` 的下单 HTTP 路径为报价和库存调用共享一个本地截止时间。默认总预算 1100 ms，
每次最多尝试 2 次（含首次），只对 GET、HEAD 和显式登记的幂等库存预占 POST 重试。
预占重试复用正文中的业务请求号作为 `Idempotency-Key`。库存服务仍兼容不带该头的请求；
若请求头和正文业务号不同则返回 400，不扣库存。其他写入即使带此头也不自动重放。
每个服务实例按下游共享重试令牌桶，默认容量 10、每秒补充 5 个。首次请求不消耗令牌；
遇到 `Retry-After` 不在当前调用中等待。对应配置为 `emall.http-client.total-timeout`、
`retry-burst`、`retries-per-second`（后两项同前缀）。此预算不强制中断数据库事务，也不更改 Dubbo。

先用 `mvn -pl inventory,order -am "-DskipITs=false" verify` 运行无需 Docker 的 HTTP 回归：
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

## 执行要求

- 常规单元测试应尽量不依赖 Docker。
- Testcontainers 测试需要 Docker daemon 正常运行。
- 真实 E2E 测试需要先启动 MySQL、Redis、Kafka 和相关服务。
- 快速 CI 可以先跑 `mvn validate` 和 `mvn test`。
- CI 使用 `-Demall.integration.require-docker=true` 执行完整验证；Docker 不可用时必须失败，不能静默跳过基础设施测试。

## 本地限制

单独复现 1024 分表演练（有 Docker 时无需本地 MySQL 路径）：

```powershell
mvn -pl common -am "-DskipITs=false" "-Dit.test=ShardBacklogMySqlIT" "-Dfailsafe.failIfNoSpecifiedTests=false" `
  "-Demall.integration.large-shard-drill=true" "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" verify
```

校验测试未跳过，且 `Backlog drill` 日志明确为 1024 个目标。16 个业务库在同一 MySQL 实例上，
点查不经过网关；不能把这个延迟当作线上接口 SLO，也不能推算多机容量。

用户注销的容器和原生测试共用 `DeletionBrokerContract`。没有 Docker 时，可将 Kafka 3.7.1 二进制发行包和 MySQL 8.4.4 解压到本地目录，
校验发行包摘要后执行（以下是 PowerShell）。路径指向发行包根目录，不是数据目录或已有服务的地址：

```powershell
mvn -Pall-modules -pl user -am "-DskipITs=false" "-Dit.test=NativeDeletionBrokerIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" "-Demall.mysql.home=D:\tools\mysql-8.4.4-winx64" `
  "-Demall.kafka.home=D:\tools\kafka_2.13-3.7.1" verify
```

测试在临时目录启动 MySQL 和独立的 Kafka JVM，只监听本机；未指定两者路径时原生用例跳过。核对 Failsafe 中
`NativeDeletionBrokerIT` 的两项实际通过、无跳过。Docker 强制模式仍运行 `DeletionBrokerIT`，不以原生结果替代。

同一命令将 `-pl user` 改成 `-pl order`、测试名改成 `PaymentEventConsumerMySqlIT`，即可执行支付消费崩溃专项。
核对两个 `brokerRedeliversAfterAbruptExit` 用例均未跳过。Kafka 不可用但 MySQL 可用时，普通模式仍运行纯数据库用例；
强制 Docker 模式要求两个容器均可启动。订单新消费组从最早**仍保留**的支付消息开始，已有有效位点则从位点继续。
若位点已落后于保留窗口，不能靠重置位点找回已删除的支付消息，须核对渠道账单、支付记录和订单。

Docker 未安装、未启动或当前进程无法连接 daemon 时，非强制模式的 Testcontainers 测试可能被跳过。此时
`mvn verify -DskipITs=false`
仍然可以通过，但不能说明真实 MySQL、Redis、Kafka 集成路径已经执行；发布门禁必须以具备 Docker 的 CI 结果为准。
