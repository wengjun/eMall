# 容量验证说明

[文档索引](README.md) | [分布式压测部署](../ops/loadtest/README.md) | [容量报告模板](../ops/loadtest/p2-capacity-baseline-template.md)

工程按照 10 亿注册用户、1 亿 DAU、100 万峰值在线并发设计，但这些数字不是代码属性。容量结论必须由固定 Git
版本、确定的数据规模、单 Cell 实测结果、各层饱和指标和多 Cell 扩展效率共同证明。开发机或单 JVM 结果只能作为
功能基线，不能标记为生产容量已验证。

## 工具架构

`loadtest` 是 Java 17 分布式压测工具，包含三种角色：

- `standalone`：单进程调试，执行请求并立即生成单次容量报告。
- `worker`：按 `workerIndex/workerCount` 拆分全局 QPS 和请求序号，可在不同机器或 Kubernetes Pod 运行。
- `coordinator`：读取共享目录中的 worker JSON，合并 HdrHistogram，并生成容量报告和证据套件结论。

worker 使用 `Semaphore` 限制在途业务操作。停止发压后，调度线程取回全部许可，确认所有已派发操作的结果均已记录。
一个业务操作可能包含多个 HTTP 请求，因此 worker 峰值不是网关在途请求数。每次操作结束就释放许可，不保存
全量 `CompletableFuture`、结果或延迟列表。延迟通过 HdrHistogram `Recorder` 流式记录，因此进程内存由在途上限和
固定精度直方图决定，不随请求总量或浸泡时间线性增长。

### 直接测量网关在途请求

在压测进行期间，从已有权限访问管理端口的采集位置运行以下命令。传入同一 Cell 的各网关 Pod 直连地址，不用 Service、负载均衡地址、缓存代理或 Prometheus 已抓取的历史样本。不需要向互联网开放 Actuator。

```powershell
java -jar loadtest/target/loadtest-0.1.0-SNAPSHOT-all.jar --observe-gateway-inflight run-001 http://10.1.0.3:8080 http://10.1.0.4:8080
```

工具先读完所有 Pod 的累计开始数，在采集端记下 `observedAt`，再读取所有 Pod 的累计结束数。两轮之间的同一时刻，每个 Pod 至少有 `max(0, 第一轮开始数 - 第二轮结束数)` 个未结束的路由请求。JSON 的 `routedHttpInflightLowerBound` 是这些下界之和；不依赖 Pod 校时。采集期间快速完成的请求可能不计入，观测为零不等于没有流量。Pod 重启、重复地址命中同一进程、计数失效或读超时都不能生成部分结果。

只统计经过路由过滤器的 HTTP 交换，不含管理端点、空闲连接或尚未进入网关的请求；也不区分同一网关上的其他业务流量。若要归于某一轮压测，须使用隔离流量、记录该轮副本清单并保留原始样本。多次采样可报告最大的**实测下界**，不能称为精确峰值，更不能用它替代成功吞吐、延迟或资金对账。

要在 Windows 上复验采集工具本身，从仓库根目录运行下列命令。验收只启动打包后的本地网关、环回下游和采集器，观察 5、2、0 三个阶段，不连接线上环境。

```powershell
$gatewayJar = Join-Path $PWD 'gateway/target/gateway-0.1.0-SNAPSHOT.jar'
mvn -pl gateway,loadtest -am verify '-DskipITs=false' "-Demall.gateway.acceptance.jar=$gatewayJar" '-Dit.test=PackagedGatewayObservationIT' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

每个 worker 的第 `n` 个本地请求对应全局序号：

```text
globalSequence = (localSequence - 1) * workerCount + workerIndex + 1
```

该序号用于生成请求 ID、用户、SKU 和设备，保证不同 worker 不重复发送同一个逻辑请求。全局 QPS 也按余数公平拆分，
所有 worker 的本地 QPS 之和严格等于目标 QPS。

## 构建与本地基线

先按[核心版启动步骤](../README.md)上架商品、备足库存并设置 `EMALL_LOAD_SKU_ID`。压测默认不造数。

打包后的 JAR 已包含 Jackson 和 HdrHistogram，可直接运行：

```powershell
mvn -pl loadtest -am package -DskipTests
java -jar loadtest/target/loadtest-0.1.0-SNAPSHOT-all.jar http://localhost:8080 100 60 200 checkout
```

五个位置参数依次是 `baseUrl`、全局 `ratePerSecond`、`durationSeconds`、单 worker
`maxInflight`、`scenario`。本地默认角色是 `standalone`，报告写入 `target/loadtest-reports`。

生产压测不能让 worker 自动造数。数据应在压测前通过专用数据准备任务批量生成，并设置：

```powershell
$env:EMALL_LOAD_BOOTSTRAP_DATA='false'
$env:EMALL_LOAD_USER_CARDINALITY='1000000'
$env:EMALL_LOAD_SKU_CARDINALITY='100000'
$env:EMALL_LOAD_HOT_SKU_PERCENT='20'
```

## 流量和数据模型

**网关全局限流热点验收：** 在隔离环境固定网关副本数、Redis 拓扑、总令牌预算和业务数据。
先对同一路由逐级提高请求速率，再以相同总速率分散到多条路由作为对照；排除用户级配额或下游先饱和的样本。
记录实际入流、放行、429、超时、网关 P99、各 Redis 主节点 CPU、限流脚本调用次数和耗时，而非只报告发压目标值。
在相同负载下增减网关副本，验证放行量不会随副本数倍增；窗口内单桶放行量不能超过初始令牌加窗口内补给量。
将节点故障切换期间的超放、误拒绝和恢复时间单列。若确认为单桶饱和，再比较分级配额或分桶预算；
各桶补给量和突发容量之和不能大于原预算。没有这些对照数据，不更改生产限流语义。

业务场景包括：

- `checkout`：普通下单。与 `hot-sku` 一样，只有 HTTP 成功、业务响应成功且返回有效订单号和 `CREATED` 才计为成功；`PENDING_RETRY` 单独归类，不能算入创建吞吐。
- `read-heavy`：读取已上架的商品与库存。
- `hot-sku`：热点 SKU 下单。
- `payment-callbacks`：支付创建及回调。
- `mq-backlog`：商品变更及异步消费积压。
- `production-mix`：按权重混合以上场景。

默认混合比例为：

```text
read-heavy:65,checkout:15,hot-sku:12,payment-callbacks:5,mq-backlog:3
```

使用 `EMALL_LOAD_TRAFFIC_MIX` 修改比例。`EMALL_LOAD_USER_CARDINALITY`、`EMALL_LOAD_SKU_CARDINALITY` 和
`EMALL_LOAD_HOT_SKU_PERCENT` 控制活动数据基数与热点流量。报告同时记录实际数据集总规模，避免用十个用户和一个 SKU
得出的缓存命中率冒充生产结果。

支付回调不能使用对外 API 返回的脱敏渠道交易号。数据准备任务应预建待回调支付及测试支付渠道记录，并按
`EMALL_LOAD_PAYMENT_ID_BASE + globalSequence` 和 `EMALL_LOAD_PAYMENT_TRADE_NO_PREFIX + globalSequence`
生成确定性标识。压测端通过 Secret 中的 `EMALL_LOAD_PAYMENT_CALLBACK_SECRET` 生成时间戳、nonce 和 HMAC-SHA256
签名；密钥不足 32 字节时工具拒绝启动支付回调场景。

多用户下单不能共用一个 JWT。每个 worker 使用独立的 `userId,token` CSV，路径通过
`EMALL_LOAD_IDENTITY_FIXTURE_FILE=/fixtures/worker-{worker}.csv` 配置；文件逐行读取，不会把百万令牌驻留内存或写入
报告。预生产多用户写场景未使用逐用户凭据时，coordinator 会拒绝把该轮标记为有效证据。

## 负载模式

通过 `EMALL_LOAD_PATTERN` 选择：

- `constant`：固定负载，用于单 Cell 基线和重复性验证。
- `step`：25%、50%、75%、100% 阶梯升压。
- `spike`：基线、瞬时尖峰、尖峰后观察。
- `soak`：长时间稳定流量，用于发现内存泄漏、连接泄漏和缓慢积压。
- `fault-recovery`：基线、故障窗口、恢复窗口；外部混沌平台必须按同一 run ID 注入故障。
- `breakpoint`：20% 到 100% 分段升压，达到错误率或 P95 阈值后停止继续放量。

`fault-recovery` 只标记故障窗口。实际故障由 Chaos Mesh 或云故障演练平台注入，
通过 `EMALL_LOAD_FAULT_EXPERIMENT` 记录实验 ID。恢复阶段必须重新满足错误率和 P95 阈值。

## 分布式执行

生产执行使用 [ops/loadtest](../ops/loadtest/README.md) 中独立的 Helm Chart。worker 以 Kubernetes Indexed Job
运行，Pod 按主机和可用区分散，并通过 RWX 卷写入报告。多个模式和重复轮次必须使用不同 run ID，但使用同一 Git
commit、预生产环境和共享报告卷。

手动运行 worker 时至少设置：

```powershell
$env:EMALL_LOAD_ROLE='worker'
$env:EMALL_LOAD_RUN_ID='checkout-constant-001'
$env:EMALL_LOAD_WORKER_INDEX='0'
$env:EMALL_LOAD_WORKER_COUNT='8'
$env:EMALL_LOAD_BOOTSTRAP_DATA='false'
java -jar loadtest/target/loadtest-0.1.0-SNAPSHOT-all.jar
```

所有 worker 完成后，再运行 coordinator。`EMALL_LOAD_EVIDENCE_RUN_IDS` 是逗号分隔的 run ID，
`EMALL_LOAD_REQUIRE_VERIFIED_EVIDENCE=true` 会在证据不完整时以失败状态退出，适合作为发布门禁。

## 饱和指标

压测窗口结束后，从 Prometheus、数据库和消息平台导出一个扁平 JSON 文件。利用率统一为 `0.0-1.0`，Kafka lag 使用
消息数。以下字段是可验证报告的最小集合：

```json
{
    "gateway.cpu.utilization": 0.62,
    "application.cpu.utilization": 0.71,
    "mysql.cpu.utilization": 0.68,
    "mysql.connection.utilization": 0.54,
    "redis.cpu.utilization": 0.48,
    "kafka.consumer.lag": 1200,
    "generator.network.utilization": 0.43
}
```

实际报告还应增加 MySQL 慢 SQL、锁等待、复制延迟，Redis 内存、热 key、命中率，Kafka 生产/消费速率和 DLT，
JVM GC/堆/线程池队列，Outbox、补偿、对账和 Saga 积压。coordinator 通过
`EMALL_LOAD_SATURATION_FILE` 可指向存放 `<runId>.json` 的目录。汇总多轮时不能共用一个指标文件；
如果 Worker 已按各自运行窗口记录了指标，可以不另提供协调器快照。单轮仍可显式指定一个文件。缺少最小字段只能生成 `BASELINE_ONLY`。

## 报告状态

- `INVALID`：worker 不完整、索引重复、压测端背压拒绝、生成器 CPU/堆或调度滞后成为瓶颈。
- `BASELINE_ONLY`：请求可执行，但缺少预生产、完整 Git SHA、资源清单、数据规模、饱和指标或场景验收证据。
- `PREPRODUCTION_RUN_ELIGIBLE`：单轮预生产测试通过，可以进入重复证据套件。
- `VERIFIED`：六种模式每种至少两轮，且达到配置的重复次数；各轮时间不重叠、声明的部署和负载规格一致、基线吞吐变异系数不超过 10%，容量模型达标。

v2 汇总按最早 Worker 启动到最晚 Worker 结束的墙钟跨度计算成功吞吐，分母不小于最长 Worker 自报耗时。
所有 Worker 的公共测量窗口不足该时长的 90% 时，本轮不能参与容量认证。请同步发压机器时钟；各 Worker 的局部在途峰值之和只是上界。
旧版 Worker 原始文件可重新汇总；不可直接沿用 v1 汇总的吞吐结论。

工具不会因为配置了 `1000000` 就输出 `VERIFIED`。默认本地运行必然是 `UNVERIFIED`，这是防止错误容量声明的保护机制。

## 单 Cell 与水平扩展模型

报告使用以下公式：

```text
safeCellQps = measuredQps * headroom
projectedQps = safeCellQps * cells * scalingEfficiency
projectedPeakConcurrency = projectedQps * sessionThinkSeconds
```

`measuredQps` 必须来自压测端不饱和、SLO 达标的单 Cell 实测；`headroom` 默认 70%；`scalingEfficiency` 必须通过
2、4、8 Cell 实测校准，不能固定假设线性扩展。最后一个公式来自 Little's Law，表示给定用户平均思考时间时可支撑的
在线会话数，不等同于同时在途 HTTP 请求数。百万在线并发与百万同时下单是完全不同的容量目标，报告必须写明口径。

## 完成判定

一次可信容量验收至少包含：环境名称、完整 Git SHA、服务实例和资源、数据集规模、场景比例、目标和实测 QPS、峰值
在途、P50/P95/P99、错误率、429/5xx/超时、生成器资源、各层饱和指标、单 Cell 安全容量、扩展效率和故障恢复结果。
`capacity-evidence.json` 的 `VERIFIED` 表示所提交的一组运行符合工具的重复性和**容量模型**条件，不代表直接观测到百万连接或百万在途请求。
汇总器比较 Git、环境、资源声明、实例数、数据基数、流量配比、SLO 和容量模型输入；同一模式重跑时还要求发压配置一致。
这些是报告中的声明，仍需用部署清单、数据库统计和监控核对实际机器、数据规模和 Cell 拓扑。
不要把多 Cell 的合计吞吐当作单 Cell 基线再乘一次 Cell 数。只有同时附上对应部署下实测的连接数、在途数、成功业务吞吐、
SLO 及故障后对账，才能对外声明相应口径的容量；模型推算应单列，并注明假设。
