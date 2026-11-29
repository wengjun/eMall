# eMall 交易核心版

基于 Java 17 的分布式电商交易后端。默认只构建和运行一条交易链：商品上架、库存预占、幂等下单、
支付回调和订单确认。十亿用户、百万并发是容量设计目标，不是已有压测成绩。

## 先读这五个服务

| 顺序 | 服务 | 值得吃透的问题 |
| --- | --- | --- |
| 1 | [gateway](gateway) | 流量如何按调用方和热点资源限流，哪些请求不该进入业务线程池？ |
| 2 | [product](product) | 为什么商品展示可以走两级缓存，而结算要从商品分片取在售价并保存快照？ |
| 3 | [inventory](inventory) | 热门 SKU 如何分桶？预占、确认、释放分别何时发生，怎样避免重复扣减？ |
| 4 | [order](order) | 同一请求重试为什么不应多下一单？订单、Saga、Outbox 各自解决哪个故障窗口？ |
| 5 | [payment](payment) | 如何验证渠道回调，以及支付成功但订单尚未确认时如何恢复？ |

下单路径是 `gateway → order → product / inventory`；支付路径是 `gateway → payment → order`。
所有部署均从商品服务读取成交报价，不部署独立定价或营销服务，也不会把不可用的价格当作零元。
订单保存成交价，后续改价不追溯已有订单。Kafka 承载异步事件，不代替下单时的库存预占。

默认 Maven profile 是 `trade-core`：五个服务，加 [common](common)、[governance](governance)
两个库和 [smoke](smoke)、[loadtest](loadtest) 两个验证工具。另有 3 个支撑模块：`routing` 提供分片权威目录，`migration-runner` 分库迁移，`chaos` 校验部署与故障场景。

## Windows 11 本地运行

准备 JDK 17、Maven 和带 Compose v2 的 Docker Desktop（Linux 容器）。在仓库根目录打开 PowerShell：

```powershell
mvn clean package
docker compose -f compose.yml up -d --build --wait --wait-timeout 360
mvn -pl smoke exec:java "-Dexec.args=http://127.0.0.1:8080 trade-core"
```

Compose 启动五个 Java 服务，以及 MySQL、Redis、Kafka。首次启动会创建四个业务库并执行各自的 Flyway 迁移。
浏览器可以查看 [网关健康状态](http://127.0.0.1:8080/actuator/health/readiness)；这是后端 API 项目，
不需要商城前端。冒烟程序会上架新商品、补库存、重复提交同一个订单、签名模拟支付回调，并检查订单变成 `PAID`。

本地仅发布回环地址，使用固定测试用户和内存模拟支付渠道，不部署身份服务，不校验登录令牌。
**不要把这份 Compose 暴露到公网，也不要用于真实资金交易**。生产需要可信身份、服务间鉴权、密钥管理和真实渠道。

```powershell
docker compose -f compose.yml logs --tail 100 order payment
docker compose -f compose.yml down
```

生产身份和风控由外部系统提供；网关不代理注册、登录或档案管理接口。鉴权冒烟使用已签发的测试凭据：配置 `EMALL_SMOKE_USER_ID`、`EMALL_SMOKE_SHOPPER_ACCESS_TOKEN` 和有商品及库存操作权限的 `EMALL_SMOKE_SETUP_ACCESS_TOKEN`，再把冒烟参数 `trade-core` 改为 `authenticated`。只在隔离环境使用模拟支付渠道。

## 如何验证容量

十亿是账户基数，不是十亿个订单服务实例；核心版只承接用户 ID，不实现账户系统。百万在线、百万在途请求和
百万下单 QPS 也不是一回事。例如，100 万在线用户平均每 30 秒发一次请求，对应约 3.3 万请求/秒；
若其中 2% 是下单，约为 667 单/秒。这个算例仅说明换算方法，不代表生产流量模型。

1. 分开测浏览、下单和支付回调，记录成功业务吞吐、P99、在途数、拒绝率；不能把 `PENDING_RETRY` 当作成交。
   `checkout` 和 `hot-sku` 压测仅把返回有效订单号的 `CREATED` 计为创建成功；支付成交仍需对账。
2. 用热点 SKU 和重复回调验证库存、订单和账务不变量，再注入下游超时，观察积压能否在恢复后清空。
3. 用真实分片和多副本测扩容效率，检查最热分片、数据库连接总预算、Redis 热键和 Kafka 消费落后量。
   单机 Compose 不启用分片，不提供跨机容灾，也不能证明目标容量。

生产扩容按交易单元（cell）验证：每个单元有独立的流量配额、缓存和数据库连接预算，不能让所有网关副本
争抢同一个全局 Redis 令牌桶。先压出一个单元在满足延迟和正确性指标时的持续吞吐，再验证增加单元后的
分片倾斜、热点 SKU 和单元故障转移。验收口径见[容量验证](docs/capacity-verification.md)，不要用单机结果线性外推。

本地小流量下单验证可直接复用冒烟输出的 SKU，先补足库存（下例 10 请求/秒、持续 20 秒）：

```powershell
$env:EMALL_LOAD_SKU_ID = Read-Host "输入冒烟输出的 skuId"
$env:EMALL_LOAD_BOOTSTRAP_DATA = "false"
$stockUrl = "http://127.0.0.1:8080/api/inventory/$env:EMALL_LOAD_SKU_ID/stock"
$stock = @{requestId=[guid]::NewGuid().ToString(); quantity=250} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri $stockUrl -ContentType "application/json" -Body $stock
java -jar loadtest/target/loadtest-0.1.0-SNAPSHOT-all.jar http://127.0.0.1:8080 10 20 20 checkout
```

## 其他入口

- 核心版单元测试：`mvn test`。含容器集成测试：`mvn "-DskipITs=false" "-Demall.integration.require-docker=true" verify`。
- 核心版格式化：`mvn formatter:format`。全仓格式化或构建时显式加 `-Pall-modules`。
- [代码导读](docs/learning/README.md) · [面试题](docs/interview/README.md) · [文档索引](docs/README.md)
- [模块与验证场景](docs/modules.md) · [扩展拓扑 Helm Chart](ops/helm/emall/README.md)。`-Pall-modules` 仅构建当前 12 个模块。
