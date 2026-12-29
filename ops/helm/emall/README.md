# eMall 唯一生产部署 Chart

[项目首页](../../../README.md) | [运维配置索引](../../README.md) | [Kubernetes 辅助资产](../../k8s/README.md)

`ops/helm/emall` 是 6 个在线 Java 服务的唯一生产部署事实源。仓库不提交手工同步的渲染结果，也不再维护另一套服务级
Kubernetes 清单。

Chart 统一生成以下对象：

- Argo Rollout、Service、HPA、PDB、ServiceAccount 和最小权限迁移门禁 RBAC。
- ConfigMap、NetworkPolicy、拓扑分散、Pod 反亲和、安全上下文、探针、优雅关闭和资源规格。
- Gateway API HTTPS 入口、发布 AnalysisTemplate，以及可选 Istio mTLS 策略。
- 6 个服务的端口、数据库地址、服务地址、容量等级和分片/RPC 差异配置。
- 5 个数据库服务各自独立的迁移 Job、迁移镜像、ExternalSecret、ServiceAccount 和应用启动门禁。

## 前置条件

- Kubernetes 1.30 或更高版本。
- Helm 4.2.0 或经兼容验证的后续版本。
- Argo Rollouts 1.8.3 CRD 和控制器。
- Gateway API CRD、可用的 `GatewayClass`、Metrics Server 和 Prometheus。
- 平台预先创建 `emall-runtime-secret` 与 TLS Secret，并安装 External Secrets Operator；仓库不保存生产密钥。
- 密钥系统按 `emall/migrations/<service>` 提供服务级 `username` 和 `password`，账号只能访问对应业务库及其分片。

## 数据库迁移

`migration-runner` 只包含通用 Java 执行器，不再打包任何业务 SQL。流水线必须为每个服务构建独立且不可变的镜像：

```powershell
docker build --file Dockerfile.migration `
    --build-arg MODULE=order `
    --build-arg VERSION=0.1.0-SNAPSHOT `
    --tag emall/order-migration:0.1.0 .
```

每个 Job 只接收一个服务的凭据，先迁移一个金丝雀分片，再按有限并发分批执行并在批次间保留观测窗口。应用 Rollout 的
init container 仅有读取自身 Job 状态的 RBAC 权限，因此某个服务迁移失败只会阻止该服务新 Pod 就绪，不会阻塞其他服务。
Flyway 脚本与物理分表 DDL 的 MySQL 会话均限制元数据锁及 InnoDB 行锁等待为 10 秒。这是每次等待锁的预算，不是整个 DDL 的执行时限。遇到错误 `1205`，先查阻塞事务、实际表结构及 Flyway 历史；一个脚本中较早的 MySQL DDL 可能已经提交。确认并处理部分变更后，必要时再审批修复该目标的历史记录。不要自动运行 `repair` 或把失败改为成功。按原不可变制品重建失败 Job，复核迁移、数据及应用放行结果；已成功分片不应重做。

默认只允许向后兼容的 `EXPAND` 迁移。删除表、删除字段、重命名和截断必须在旧版本完全下线后切换到 `CONTRACT`，同时
设置 `allowDestructiveChanges=true`、`minimumCompatibleVersion` 和审批单号；缺少任一门禁时执行器会拒绝运行。

审批按**当前目标库**判断。在线迁移先检查所有待执行版本，再在执行每条 SQL 前复核已检查的制品；历史版本仍受 Flyway 校验和保护。已经成功执行 `CONTRACT` 的分片可恢复为 `EXPAND`，新分片不能继承该成功记录。离线 dry run 看不到库内历史，对整个制品保守检查。SQL 回调与重复脚本不享受版本历史豁免；同一服务的迁移文件名须唯一，发布制品须不可变。

**有读副本时，Job 成功只证明主库迁移完成。** 对每个会承接新版读取或可能被提升的分片副本执行额外放行检查：

1. 主库迁移成功后，核对实际库名和主库 UUID，记录 `SELECT @@GLOBAL.gtid_executed` 的完整结果及制品版本。
2. 直连每个候选副本，用上一步的事务集绑定参数执行 `SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 30)`。只接受 `0`；事务已收到、端口可连或复制线程仍在运行都不等于 DDL 已应用。超时先查复制错误、元数据锁和长读事务，不要对成功的主库执行 `repair`。
3. 核对该服务的 Flyway 版本和校验和、变更列与索引及业务读结果。复制过滤可能使 GTID 已执行而目标对象仍不正确。未通过的副本继续留在新版读流量之外。当前迁移 Job 不会自动发现副本或替发布系统执行这一放行检查。

## 连接预算与分片切换

扩容前按服务计算峰值连接数：`(HPA 上限或固定副本数 + maxSurge 对应的向上取整副本数) × 每 Pod 最大池容量`。

验收分片服务时，对照 MySQL 服务端会话数和各 Pod 的 `emall_db_connections_open`（含空闲）、`emall_db_connections_active`（已借出）与 `emall_db_connections_pending`（正在等待的借用者）。没有请求也可能有连接占用预算；不要只看 active。将尚未退出的旧 Pod、管理连接和没有使用分片池的其他客户端分别计入，避免漏算或重复相加。
分片服务需要合计其物理库池；未分片的 routing 同样占用共享额度，池上限由
`database.shardConnections.unshardedPoolSize` 设置，最小空闲数为 0。Chart 同时检查单服务和共享预算：
各服务峰值之和不得超过 `sharedBudget × (100 - headroomPercent) / 100`。此值不是数据库容量实测值；
预留迁移、运维以及仍在排空的 Pod 所需连接，并在滚动升级和数据库重连时采集实际峰值。

### 虚拟分片切换

默认只放行**独占 MySQL 实例的单个虚拟分片**。源、目标必须为不同实例，采用同名库表、一条默认通道、GTID 自动定位复制。
共享库须另行批准[双向切换演练](#共享库双向切换)。两种模式不得混用；控制面不自行搭建复制或开放业务写入。

在 routing 的外部 Spring 配置中为两端分别提供 `emall.routing.switch-check.endpoints` 列表项，不把口令写入仓库。
每项包含 `namespace`、`virtual-shard`、`server-uuid`、`host`、`port`、`schema`、`username`、`password` 和
`placement`（`database-name`、`database-index`、`region-id`、`cell-id`、`physical-tables` 逻辑表到物理表的映射）。
`placement` 必须与目录完全相同，`schema` 是直连实例上的实际库名。非回环连接须校验证书与主机名。
独占库切换要求核验账号直接拥有该业务库的库级 SELECT、`performance_schema.data_locks` 的 SELECT 和全局 REPLICATION CLIENT。
仅授权部分表会使 MySQL 元数据缺项，不予放行。核对范围是整个业务库，不只检查路由清单：包括库存流水、事件序列、
幂等记录等附属表。两端表名集合须相同，扫描前后不得变化；每库最多 4,096 张带主键的 InnoDB 基表，不接受视图。
启用 Performance Schema；业务表使用 InnoDB 和主键。每个 routing 进程同时只执行一轮，扫描时间预算 30 秒，
每端所有业务表合计默认最多 100000 行（`emall.routing.switch-check.max-rows`，上限 1000000），超限不放行。
每段默认读取 2048 条新记录（`emall.routing.switch-check.segment-rows`，范围 1 至 8192）。按主键顺序续读，
每次额外复核上一段最后一条主键，不重复计数。两端按列比较原始字节，任何差异、边界缺失或超时都会拒绝切换。
缩小分段不会重置时间或行数预算。重试时重新采集整份证据，不拼接不同冻结时刻的结果。

1. 预先核对独占关系、复制方向、端点配置和维护窗口。进入 `CUTOVER_PENDING` 或 `ROLLBACK_PENDING` 后，
   等到 UTC `cutoverNotBefore`，排空所有写入方（含后台任务），两端保持 `super_read_only=ON`。
2. 在目标等待执行完源库的完整 GTID 集合，停止复制但保留通道元数据。源库不能有上游。
   取冻结版本 `v`，带内部令牌调用 `POST /internal/virtual-shards/{namespace}/{virtualShard}/evidence?expectedVersion=v`。
   服务核对实例、写锁、双向 GTID 包含关系，比较建表定义并计算已核对数据的摘要，扫描后重新检查冻结状态和位点。
   `SHOW CREATE TABLE` 的差异（包括索引、约束、表选项和自增位置）也会阻止切换。先核实原因，不要忽略差异强行放行。
3. 将响应的 `data` 原样作为 `evidence`，连同 `expectedVersion=v`、`operator` 提交给 `advance`（`targetState=OBSERVING`）
   或第二次 `rollback`。服务会独立复采，缺证据、前后不一致或无法核验均拒绝。游标是两端 UUID 和 GTID 集合摘要，不可代替原始 GTID 日志。
4. 持续保持两端只读直到确认目录、见证和业务路由均指向新主。解除新主原有复制关系后只开放新主写入，
   原主保持只读并建立反向复制。回切时以新主为源，重新冻结和采集。切主前撤销迁移不需要反向复制。
   若请求超时或目录与见证不一致，不得猜测胜出方或解除冻结，应先按见证恢复流程核对。

任务租约升级应先排空旧版调度器。新版每次领取都会生成不同令牌，使用数据库时钟续租；
失去租约时只能阻止后续工作，不能撤回已发出的请求，外部副作用仍需业务幂等或条件更新。

### 共享表迁移预检

仅在迁移进行中，带内部令牌调用 `POST /internal/virtual-shards/{namespace}/{virtualShard}/audit-slice?expectedVersion=v`。
端点配置沿用[分片切换](#虚拟分片切换)的审批列表。每端按主键分段读取，扫描预算包含不属于本分片的行。
每个路由实例同时只接受一次预检或切换核验。响应里的 `scannedRows` 为实际核对的行数，`routedTables` 是该分片
按逻辑表统计的行数和摘要。其他分片的数据可不同，两端总行数也可不同。

归属按见证布局的哈希算法与虚拟分片数计算，不能按 `shard_id` 或物理表号推断。商品、库存用 SKU，订单用用户 ID，
支付用订单 ID。商品事件取聚合 ID，订单事件取载荷中的用户 ID；订单确认和支付对账记录需回查同一物理库的父记录。
除了见证中的路由表，预检、触发器和复制还必须覆盖下列同库固定表。无需改客户端布局或把附属表注册为分表。
审批账号须能读取这些表。缺表、表名重叠、归属缺失或不合法、版本变化、超出预算均中止预检。

| 命名空间 | 固定附属表与业务键 |
|---|---|
| 商品 | `outbox_aggregate_sequence` 的 `Product:` 后缀为 SKU。 |
| 库存 | `inventory_stock_ledger`、`idempotency_record`、`outbox_event` 分别取 SKU、业务 ID、载荷 SKU。事件序号以完整预占请求号回查预占流水，跨桶多行必须属于同一 SKU。 |
| 订单 | `order_route_index` 和 `idempotency_record` 分别取用户 ID 和业务 ID；事件序号用订单号回查路由索引。 |
| 支付 | `payment_route_index` 和 `outbox_event` 取订单号。创建支付的幂等记录直接取业务 ID；回调、退款幂等记录、`payment_refund_order` 与事件序号均按支付号回查路由索引。 |

四个命名空间均复制 `outbox_aggregate_sequence`。同一服务需要独立的业务库，不能让多个服务共用同名附属表。

订单与库存还要复制 `processed_message` 和 `consumed_aggregate_version`，否则迁移后可能重复消费或接受旧版本。
先在每个订单库、库存库分别执行 V20、V14，再升级消费者。两表的新列 `shard_owner` 分别保存订单用户 ID
或预占 SKU，取自权威路由或已存预占记录，不使用消息 ID 推算。旧消费者仍可能写入空值。

迁移前排空旧消费者和在途事务，分别核对源库和目标库的两张表。遇到空值或非法归属，先用原始事件、
订单路由或预占流水独立核实，按主键逐条补齐并复核，之后再安装隔离触发器。不得仅凭重投消息补写归属。
无法核实时停止迁移，不能清空去重记录来通过预检。

订单、库存、支付的固定归档表也参加预检、复制、回放和冻结。三者均包含 `idempotency_record_archive`
和 `outbox_event_archive`。订单另含订单主表归档，库存另含预占归档，支付另含支付单、流水、渠道账单
和对账记录归档。业务键沿用在线表的规则，但支付历史账单和对账记录通过 `payment_route_index` 查订单号，
不依赖在线支付单仍然存在。缺少对应索引时停止迁移。

物理库的任务进度 `archive_checkpoint` 不按业务键拆分。演练前暂停归档调度并排空在途批次，不把源库进度
覆盖到目标库。恢复调度前需独立核对任务范围、已归档行和进度；行触发器不能保证跨库任务只执行一次。

`ArchiveService` 只提供单批操作，不自动启动清理。调用前按保留策略审批截止日期并确定物理路由。
检查点按实际物理表名和表内 `shard_id` 记录累计行数，不是整个虚拟分片已归档的证明。
旧版若只记录逻辑表名，先按物理表逐一对账，不向新表复制旧计数。冲突、内容不一致或旧批次使用更早的
截止日期时停止并核对，不能绕过检查删除源行。幂等表没有独立分片列，只随分片迁移，不交给通用批次清理。

**预检不签发切换许可。** 两端分别开启只读事务，不代表同一复制位点。`sameRoutedData=true` 不证明
归档任务进度或 Kafka 消费位点一致，不能代替增量复制、写入隔离或冻结后复核。

### 共享源库写入隔离

仅用于隔离演练。命令只操作源库，不写目标库，不签发共享库切主许可。单独的运维进程加载已批准的两端配置、
目录和见证。源端运维账号需要读取路由表、创建触发器和维护控制表的权限。确保触发器定义者的执行权限持续有效。
业务账号不能直接修改控制表或更改表结构。不要把运维凭据给在线 routing 服务。

```text
java -jar routing.jar shard-fence <install|check|freeze|remove> <namespace> <virtualShard> <mappingVersion> <migrationId>
```

每一步都从已验证目录取当前版本和迁移 UUID，禁止并行变更布局、DDL、复制方向或主库身份。

1. 准备阶段（`PREPARING`）先执行 `install`，再执行 `check`。核对源库 UUID、库名、InnoDB、表集与触发器。
   只有返回 `CAPTURING` 才能[准备目标库](#共享表复制演练)。DDL 逐条提交；中途失败先检查残留，只能在同一准备阶段重试。
   发生过漏采或触发器缺失时必须重新复制基线。
2. 该分片的行变更在业务事务中更新 `emall_shard_delta` 的 `(migration_id,owner_id,revision)`，删除也保留业务键。
   这是一份待重读的键清单，不是逐行日志，不能以清单存在或为空认定复制完成。
3. 进入 `CUTOVER_PENDING`，排空所有写入方并等到 `cutoverNotBefore` 后执行 `freeze`。
   命令等待在途写事务释放共享锁，再把 `emall_shard_fence` 改为 `FROZEN`。超时或连接中断须用 `check` 复核。
   旧客户端对该分片的写入报 SQLSTATE `45000`。变更业务归属或制造孤儿行也会被拒绝。
4. 撤销演练时确认目标库未接管写入，回滚目录至 `ROLLED_BACK`。如准备过目标库先执行下文的 `discard`，
   再用回滚后的版本执行源库 `remove`。
   确认源端写入恢复后再开流量。清理不会删除历史变更键；归档后按迁移编号单独处理。

只拦截路由表和上述附属表的常规行写入，不涵盖 `TRUNCATE`、分区交换或复制线程回放。需禁止绕过触发器的写入，
停用未纳入迁移的后台任务。没有增量追平、反向复制和目标端隔离证据时禁止切主。

### 共享表复制演练

本命令会写入目标库，只能在隔离演练库使用。沿用[共享源库写入隔离](#共享源库写入隔离)的配置和权限边界，
另给运维进程配置目标端建触发器、维护控制表和读写路由表的权限。两端业务表定义必须一致，允许物理表名不同。
必须用同一版本的安装、复制和清理命令，不能复用旧版触发器或控制表。

```text
java -jar routing.jar shard-copy <prepare|baseline|replay|discard> <namespace> <virtualShard> <mappingVersion> <migrationId>
```

1. `PREPARING`：源端开始捕获后执行 `prepare`。目标端按分片拒绝常规写入，只有复制事务的数据库连接可导入。
2. `COPYING`：执行 `baseline`。目标分片必须为空；同表其他分片可以有数据。复制同一源端快照，写入后逐表复查
   行数和摘要，一并提交基线标志。重复执行返回 `BASELINE_ALREADY_COMMITTED`，不代表源端后续变更已追平。
3. `CATCHING_UP` 或 `VERIFYING`：反复执行 `replay`，每批最多处理 `segment-rows` 个有变更的业务键。
   每批重建这些键的当前记录，包含删除；唯一键冲突中止整批。目标提交后才确认源端快照中的版本，更新期间产生的
   新版本仍待处理。中断后可重跑；`NO_PENDING_KEYS_IN_SNAPSHOT` 只表示这一次快照中没有待处理键。
4. `CUTOVER_PENDING`：等源端 `freeze` 成功后再执行最后几轮 `replay`，直到无待处理键，重新调用
   `audit-slice` 核验整片。不能把命令输出当作切主证据。复制不推进目录版本，不替代迁移状态机的证据核对。
5. `ROLLED_BACK`：确认这是未切主的演练且已备份，审批配置中仅保留本次源端与目标端，核对 UUID 和表名。
   **`discard` 会删除该片已导入的目标行并移除保护。** 未成功提交过基线时只清理保护，不删原有数据。
   发现绕过触发器的写入、历史不明或身份不符时，禁止使用该命令，先人工核对。

复制范围与[共享表迁移预检](#共享表迁移预检)一致。回放按主键分段扫描共享表，扫描上限含其他分片的行；
单轮有 30 秒时间预算，超过预算不允许跳过数据。该演练不能证明大表复制吞吐或生产环境的反向追平能力。

### 共享库双向切换

仅限隔离环境。在准备阶段获得迁移 UUID 后，给本次专用的核验进程及运维命令配置
`emall.routing.switch-check.shared-migration-id`，值为该 UUID。只配置本次两个端点；允许两端物理表名不同。
不配置时走独占库检查，配置错误时拒绝核验。核验端必须能读取业务表、控制表和触发器定义，不要给普通在线实例
授予运维权限。运维端需要两边的复制和触发器维护权限。按上文停掉未纳入隔离的写入方，锁定 DDL 和审批配置。

```text
java -jar routing.jar shard-handoff <activate|replay|freeze|retire> <namespace> <virtualShard> <mappingVersion> <migrationId>
```

1. 按共享表复制步骤推进到 `CUTOVER_PENDING`，等待延迟、冻结源端并追平。调用前述 `evidence` 接口。
   核验端检查两端冻结、触发器及表结构、基线标志、未确认变更和整片行数摘要。提交证据进入 `OBSERVING`
   时重新采集。目录切换只改变路由和 epoch，两端仍拒写。
2. 重新读取见证确认的目录，用新版本执行 `shard-handoff activate`。再次比对后才允许新主写入，原主保持冻结。
   中断时先复核目录；同阶段可重试放写。观察期执行 `shard-handoff replay`，把新主变更反向同步到原主。
   导入许可只在复制事务内有效，导入写入不生成新的变更。目标提交后源端未确认时，重试会重新复制该业务键。
3. 如需回切，先发起回滚进入 `ROLLBACK_PENDING`，排空新主写入，等到回切时间后执行 `shard-handoff freeze`，
   再执行 `shard-handoff replay` 直到无待处理键。重新采集证据并完成回滚。进入 `ROLLED_BACK` 后再用当前
   版本执行 `shard-handoff activate` 放开原主。**已切主的迁移不得使用切主前的 discard 或 remove。**
4. 不回切时，确认新主已放写、观察期已结束，才可推进 `CLEANUP` 和 `STABLE`。确认最终归属后，在
   `STABLE` 或已完成回切的 `ROLLED_BACK` 执行 `shard-handoff retire`。它仅移除当前主库的迁移保护并推进
   目录版本，不删除业务行。备用库继续拒写，历史变更键保留。不要在未核实旧客户端和备份前清理备用库。

**导入权限**：迁移工具需要创建和维护 `emall_shard_import`。该表只在复制事务内记录运维连接与迁移 ID，
普通业务账号不得拥有控制表写权限。导入时保持分片控制行的共享锁，业务行复制完成后再更新基线标志。
如果发现已提交的许可记录，停止操作并审计，不要手工放行。

**Outbox 接管条件**：先统一升级发布器和运维工具，排空旧版本领取的消息，核对存量 `PROCESSING` 记录的实际
到期时间。不能在一次迁移中混用新旧触发器；存量迁移须先按原版本流程完成或撤销。新发布器只识别
`SQLSTATE 45000` 且 MySQL 错误码为 `30007` 的分片拒写；普通 SQL 错误仍应排查，不得统一忽略。

正向冻结和回切冻结都在等待写事务后检查目标分片。有效发布租约会使本次冻结回滚，先等待回执落库或租约到期，
再重试冻结和追平；没有到期时间的领取记录须停下对账，不能强行改为已发布。新租约和到期判断均使用数据库时钟，
两端 MySQL 仍须校时。旧库中被冻结的消息不会阻塞同表其他分片后续批次的发布与重试。

Kafka 确认与数据库回写不在同一事务，接管可能重发。保持消费组和事件 ID 不变，将去重表与消费版本一起迁移，
业务提交后再提交位点；不要重置位点来消除积压。目录与见证不一致时先修复目录。不要通过改表、手工改状态
或删除触发器跳过核验。本地演练不证明跨机网络故障、生产消费组接管或全量数据能在时限内追平。

### 发号租约与切主

使用同一 ID 空间的服务和 Cell 必须连接同一个权威写库。Redis 只负责选择候选 worker；真正的发号许可由
`routing` 的 `snowflake_worker_window` 表签发，每个编号一行。该表不能分流到只读副本，也不能按 Cell 独立初始化。

1. 先在目录库执行 V4，核对编号 0 至 1023 共 1,024 行。运行账号需要条件更新权限，不授予删除或重建权限。
   发布全部 routing 副本，确认内部接口 `POST /internal/shard-routes/worker-windows` 可用且要求内部令牌。
2. 切换前先停掉并隔离所有只认 Redis 的旧发号进程，排空在途请求。确认时钟同步、旧进程最后用过的时间戳已过去，
   且 Redis 中旧租约已到期。不要让两个协议并行发号。回退也要先停写并等最后的授权窗口结束。
3. 新进程保持 `EMALL_ID_LEASE_ENABLED=true`，通过 `EMALL_SHARDING_ROUTE_DIRECTORY_ENDPOINT` 取得授权。
   默认窗口 60 秒、每 15 秒续租，本地许可最多 45 秒；服务拒绝超过 5 分钟的窗口或与自身时钟相差超过 5 秒的申请。
   续租超时不延长许可，明确冲突立即停发。Redis 丢键后固定编号可能暂时不可用，不能绕过目录或改用永久编号。
4. 目录库切主、恢复备份时，隔离旧写端并同步冻结发号、续租。除业务键外还要逐行核对
   `worker_id, holder, start_ms, end_ms, revision`。不能清空记录，不能仅凭行数、Redis 状态或旧快照放行。
   若不能排除双主或无法证明已签发窗口完整，保持停发并核查最后确认边界。

### 业务键目录和请求预算

滚动升级时先发布 routing，再发布订单、库存等调用方。旧接口暂时保留；新客户端使用 `GET /internal/shard-routes/{namespace}/{lookupHash}/owner`。
只有成功响应中的命名空间、摘要和明确的 ABSENT 结果均匹配时，才表示当前权威库未找到归属。代理的 404、旧服务缺少接口、
目录表不可读或响应解码失败均不是“可以重新分配号码”的证据。写请求超时可能已在目录提交；使用同一业务键、同一归属重试，
不要换一个归属来绕过错误。该协议能区分目录缺失和业务键缺失，不证明恢复自备份的目录没有丢行。

远程业务键目录和远程虚拟分片目录在**每个调用方进程**共享两组名额。点查及一般归属写入默认 32 个；目录翻页、位置快照和
注销释放默认共用另外 2 个。后台任务若调用普通点查，仍占点查名额。没有本地等待队列；满额立即失败。连接超时默认 250 ms，
点查和维护调用分别最多 800 ms 和 3 s，已有的更短出站截止时间优先。截止时间覆盖传输到响应体接收完毕，不是跨服务事务总时限。
成功响应的原始字节分别限制为 64 KiB、8 MiB；这是每个响应的限制，不是 JVM 的总内存上限。

通过 Spring 配置前缀 `emall.sharding.route-directory.http` 调整 `connect-timeout`、`point-timeout`、`maintenance-timeout`、
`point-concurrency`、`maintenance-concurrency`、`point-response-bytes`、`maintenance-response-bytes`。观测
`emall.directory.http.inflight` 与 `emall.directory.http.failures`，按 lane 和失败原因区分满额、超时、响应过大及传输失败。
如快照超过上限，先核对实际迁移数量和数据规模，不要直接放开限制。Redis 重建只将成功写入计入结果；写入报错时从上次
已确认的游标重试。冷缓存恢复后应抽查业务主键与目录归属并检查冲突数，而不是只看重建记录数。

### 旧请求号迁移

先升级所有 routing 副本，再升级交易写入方。新版通过 `PUT /internal/shard-routes/{namespace}/{lookupHash}/publication`
确认归属，同一归属只能延长有效期，不会把永久绑定改成短期绑定。旧实例不支持该接口时应拒绝写入，不要降级为覆盖。
有永久请求号时，先停掉涉及这些键的旧写入和后台重放，完成下列迁移后再放行。

1. 从业务库取一致快照，排除重复请求号和归属冲突，再与权威目录核对。清单不包含请求号明文。
   `order-request` 对应用户 ID，`payment-request` 对应订单 ID，`inventory-reservation` 对应 SKU ID。
2. 每批 JSON 顶层包含 `changeId` 和 `entries`（1 至 100 条，整个文件最多 256 KiB）。每条写入
   `namespace`、`lookupHash`（原业务键 UTF-8 的 SHA-256 小写十六进制）、`shardKey`、`businessCreatedAt`、
   `expiresAt` 和 `previous`。归属编号 `shardKey` 和旧记录的 `version` 必须使用 JSON 整数，不能带引号、小数或指数。
   时间使用 UTC，截止时间为业务创建时间加该命名空间的
   `emall.sharding.route-directory.retention`，截到微秒。配置须与写入方一致，不能从迁移时间重新计时。
   目录缺失时 `previous` 为 null；永久绑定必须给出完整旧记录（`namespace`、`lookupHash`、`shardKey`、
   `version`、`expiresAt: null`、`createdAt`、`updatedAt`）。
3. 独立审批文件原始字节的 SHA-256。使用已配置目标写库、关闭自动建表的 routing 包，先预检再执行同一份清单：

```sh
java -jar routing.jar request-routes check requests.json "$APPROVED_SHA256"
java -jar routing.jar request-routes apply requests.json "$APPROVED_SHA256"
```

预检只读，不锁定后续执行。仅当目录没有物理记录时才补入，不能覆盖已过期的旧绑定。
永久项按原版本更新；同归属且期限已足够的有限绑定不变。
冲突会回滚本批，停止后续批次并重新对账、审批。已过业务期限的条目只计入 `expired`，包括旧永久项，必须另行核对，
不得据此释放或复用号码。再次预检并抽查业务行、目录归属及期限，再恢复流量；摘要只能校验文件，不能证明快照正确。

### 业务键目录计划切主

`routing` 的业务键点查和分页重建必须连接**写端点**，不要按 SQL 是否为 `SELECT` 分流。MySQL 的 `read_only` 或 `super_read_only` 为真时，服务返回不可用，不签发「键不存在」的答复。这个检查不能识别被错误提升的落后主库，也不能替代外部防双主机制。

1. 核对源库和候选库的服务器 UUID、GTID 模式、复制通道及过滤规则。冻结业务键变更，排空所有在途写，在管理面隔离旧主，确认 `@@GLOBAL.super_read_only=1` 之后从同一旧主保存 `@@GLOBAL.gtid_executed`。仅替换 DNS 不会阻断已有连接。
2. 保持候选库只读。在候选上用参数绑定执行 `SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 30)`，传入已保存的完整事务集。只有返回 `0` 才表示这些事务已执行；超时、SQL 错误、复制过滤或存在未解释的额外事务均不能放行。对照源库核对关键业务键的归属、版本、过期时间及注销围栏；GTID 相同不能证明过滤过的表内容相同。
3. 只有旧主仍隔离且核对通过，才由数据库控制面提升候选库并切换写端点。用新连接核对实例 UUID、已知键、缺失键、分页及所有权冲突，再开放业务；检查旧连接仍不能授权。旧主失联且无法证明最后提交位置或排除双主时，按灾备策略保持拒写，不宣称零数据丢失。

这里的 GTID 等待用于计划切换，不是异步复制的自动故障转移保证。参见 [MySQL 8.4 GTID 复制说明](https://dev.mysql.com/doc/refman/8.4/en/replication-gtids-howto.html)。

### 业务键目录突然丢主

先由数据库控制面隔离旧主并阻止其再次接受写入。网络不可达不是隔离证明。保留复制元数据和中继日志，在候选库仍为只读时检查接收与执行进度；允许执行线程追平已持久化的中继日志，但不可丢弃缺口或跳过事务。

从独立记录取得候选库 UUID 和经核实覆盖全部已确认写入的源库 GTID 集。使用**同一个新的 MySQL 会话**设置 `@candidate_uuid` 和 `@source_gtids`，然后运行[事务集核对 SQL](../../mysql/check-directory-checkpoint.sql)。检查返回行，不能只检查 SQL 客户端退出码。缺记录、返回非 `MATCHED_CHECKPOINT`、异常或超时，都不能据此放行。

即使匹配，也只证明这个实例执行过给定事务集。旧检查点可能漏掉已经应答的支付；从副本的接收集或执行集反推源库最后提交位置没有证明力。最终复核须在阻止拓扑变更和额外写入后进行，同时排除复制过滤、跳过事务和双主，并核对实际业务键。若最后提交边界无法确定，保持拒写，按业务记录恢复并对账，不宣称无损切换。该 SQL 不改实例角色，也不自动切流。

### 业务键目录从备份恢复

快照能导入不等于可以放行。先隔离恢复库，禁止交易流量接入。根据备份系统记录的快照坐标和归档日志连续性，重放到已确认的事务边界。若无法证明最后一次已确认写入包含在恢复点中，保留拒写并与业务库对账，不用 Redis 缓存补猜缺失归属。

用该恢复点的独立清单核对目录主键、归属、版本与时间戳，并核对已过期的记录及注销围栏。只比行数会漏掉“一条旧归属被删除、另一条新归属被创建”的情况。之后还须核对同一时期的订单、支付和请求记录；若发现业务已提交但目录缺失，不应允许客户端重新抢占该键。

本地复验使用完整 MySQL 8.4 发行包（含客户端、`mysqldump` 和 `mysqlbinlog`）。从仓库根目录执行，只在临时目录创建测试库，不使用现有数据库：

```powershell
$mysqlHome = (Resolve-Path target/tools/mysql-8.4.4-winx64).Path
mvn -Pall-modules -pl routing -am verify '-DskipITs=false' "-Demall.mysql.home=$mysqlHome" '-Dit.test=DirectoryBackupRestoreIT' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

检查该用例执行 1 项、无跳过。演练使用无并发写的快照和单段归档日志，验证指定边界前后的业务键状态；不测线上备份任务、跨日志段归档、中断时长或可接受的数据丢失窗口，也不恢复独立的虚拟分片见证。

### 分片目录的独立版本见证

见证的点查、扫描、基础布局和修复快照都要求连接当前可写的 MySQL。只读候选库即使能查询出相同版本，也不能作为可信见证。切换仍须独立核对见证的备份链和最后提交位置，不能只关闭只读标志。

目录若从旧备份恢复，不能用 404 或旧映射来授权静态写入。routing 每次变更目录时，先在**独立主库**按原版本做 CAS 并提交映射与恢复记录，再开启最长 3 秒的本地事务写目录和审计。不在持有目录连接的事务里访问见证。
两边不一致时，点查拒绝该分片，后台整组扫描拒绝该命名空间；正常分片的独立点查不受影响。客户端只接受校验接口明确确认的静态或迁移映射。
数据面有界缓存仍然生效；隔离和恢复目录前必须冻结流量、等缓存过期并排空在途写，不能用见证替代数据面冻结。
见证同时保存每个命名空间不可覆盖的基础布局和迁移记录。客户端用冻结的配置计算布局摘要，点查和扫描均要求见证返回相同的摘要。
相同虚拟分片数并不代表相同布局；不能改库表数量、前缀、Cell 分配或键哈希后复用原有基线。

1. 在独立的高可用 MySQL 主库执行 [见证表 DDL](../../../routing/src/main/resources/shard-witness-schema.sql)。
   不能只换 schema，不能读异步从库，也不能把目录和见证一起恢复到同一旧时间点。独立备份、灾备链和访问控制须由平台验证；不同 DNS 名并非独立的证明。
   routing 的运行账号对 `shard_witness_namespace`、`shard_witness_layout` 仅需 SELECT，对 `shard_witness_head` 需 SELECT、INSERT、UPDATE，不授权 DELETE 或 DDL。
2. 创建 `database.witnessSecretName` 指定的 Kubernetes Secret，键为 `url`、`username`、`password`。
   JDBC URL 指向见证主库，使用 TLS 和主机名校验，仅注入 routing。额外为见证库预留每个 routing Pod 至多 2 个连接，按 HPA 上限和发布期间峰值核算，不能占用业务库预留量。
3. 冻结迁移、业务写入和后台任务，核实每个业务命名空间。使用经独立审批的 UTF-8 JSON 清单和文件 SHA-256。
   `baseLayout` 从该空间全部写入方的**生效配置**核对，不能只抄一个 Pod 的配置。只有确认从未迁移的新空间才可用空 `placements`。
   存量空间的 `placements` 必须包含每个曾迁移坐标的最后一个完整实体快照
   （可从经核实的最新审计 `snapshot_json` 导出，并和实际物理库、外部迁移记录对照，包括已完成或回滚的坐标）。不能从待修的目录自行计算摘要并把它当作审批证据。
4. 在隔离的运维进程中使用临时登记账号（新登记额外允许 INSERT 命名空间和布局），逐空间运行
   `java -jar routing.jar enroll-witness inventory.json <批准的SHA-256>`。从只有分片数和迁移记录的旧见证升级，使用
   `attach-witness-layout` 替代 `enroll-witness`：它只插入缺失布局，校验已有迁移记录及恢复内容，不改写历史。旧清单不能直接使用。
   补录账号只需读取三个见证表并对布局表有 INSERT 权限。补录使用显式可串行化事务，不向该账号授予命名空间或迁移记录的 UPDATE、DELETE 权限。
   参见 [MySQL 8.4 事务隔离](https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html)与[锁定读权限](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)。
   排空旧许可和在途写后升级全部 routing 和数据面；冷客户端须确认点写和全量扫描正常、错误布局拒写，再恢复流量。
   不允许把仍使用旧协议的写入方混入发布，也不能靠回滚旧二进制解除拒写。
5. 若目录提交失败或恢复落后，保持相关写入冻结，核对业务主库、复制位置和见证头。确认业务数据完整后，在离线进程配置目录写账号和见证只读账号，
   执行 `java -jar routing.jar repair-placement order 42 <见证版本> <操作人> <事故编号>`。工具仅恢复指定版本、不会降低见证或覆盖更新的目录行，可重复执行；
   它不恢复业务表和完整历史审计。复核冷启动客户端的主库、epoch 和审计记录后才可恢复写入。若见证本身的独立性或完整性不可信，禁止使用此命令放行。

下面是**仅有一张逻辑表的测试空间**示例，不是生产订单清单。实际清单须列全表规则；`shardCells` 记录相对于默认 Cell 的例外。
文件摘要用于审批；`X-Shard-Layout-Sha256` 是客户端根据键哈希和每个坐标的实际放置计算的协议摘要，不能把两者互换。
用写入实例启动日志的 `namespace`、`layoutSha256` 与见证库同名空间的 `layout_sha256` 核对；
按 `inventory_sha256`、`enrollment_kind`、`recorded_at` 对照外部审批记录，不要使用当前配置重新生成摘要来代替原始审批。

```json
{
  "namespace": "example",
  "virtualShardCount": 4096,
  "baseLayout": {
    "virtualShardCount": 4096, "keyHash": "MODULO_V1",
    "databasePrefix": "emall_example", "databaseShardCount": 4,
    "defaultRegionId": "default-region", "defaultCellId": "cell-a",
    "shardCells": {}, "tables": {"orders": {"tablePrefix": "orders", "tableShardCount": 64}}
  },
  "placements": []
}
```

该校验绑定逻辑数据库位置，不证明 JDBC 地址或 DNS 仍连到正确的物理主库。跨 Cell 发布前，还需核对真实主库身份、复制方向和独立备份。
同一命名空间内所有 Cell 的写入方必须使用同一套基础 Cell 映射；不要把实例所在 Cell 当作各自布局的默认值。
已观察的迁移版本不能被迟到的点查或快照降低；缓存写许可使用进程单调时钟计时。进程重启后以见证重新建基线。
若目录明确拒绝布局或返回不同摘要，客户端作废该命名空间的本地许可和更早发出的在途查询；重新取得匹配的证明后才恢复。
这不撤销已返回给调用方的许可，仍必须等待旧许可到期并排空在途写。

## 本地验证

在仓库根目录用 Bash（Windows 可用 Git Bash）运行。需要 Helm、kubeconform 0.7.0、Python 3 和 PyYAML。
下面以默认主系统为例；[CI 工作流](../../../.github/workflows/ci.yml)列出了空库和压测等五份输入的完整命令。

```bash
mkdir -p target
helm lint ops/helm/emall --strict
helm template emall ops/helm/emall --namespace emall > target/emall-rendered.yml
bash ops/helm/validation/check-manifests.sh target/main-validation emall target/emall-rendered.yml
```

校验目录必须是新目录。脚本使用固定版本的标准资源和自定义资源 schema；遇到缺失、无效或跳过的资源即失败。
清单引用 `external-secrets.io/v1`；发布前须确认目标 CRD 提供该版本，配套控制器也支持该版本，不能仅为通过校验而覆盖集群 CRD。
可在名为 `emall-manifest-validation` 的本地一次性 Kind 集群导出 kubeconfig，然后执行：

```bash
kind get kubeconfig --name emall-manifest-validation > target/kind-validation.config
bash ops/helm/validation/check-admission.sh target/main-validation target/kind-validation.config
```

隔离模式会安装已校验的 CRD、创建测试命名空间，并用反例确认 API Server 确实执行 Gateway 校验。
预生产则应按真实 release、namespace 和 values 渲染一次，用新的目录仅校验本次要发布的文件，再执行目标模式：

```bash
bash ops/helm/validation/check-admission.sh "$VALIDATION_DIR" "$KUBECONFIG" --target "$EXPECTED_CONTEXT" "$EXPECTED_KUBE_SYSTEM_UID"
```

期望的上下文和 kube-system UID 从独立的集群登记记录获取。目标模式核对集群身份、等待已安装的 CRD 就绪，
只对发布清单执行服务端 dry-run，不安装 CRD 或创建命名空间。保留通过记录、文件摘要及控制面版本；不要归档 kubeconfig。
准入通过不表示迁移 Job 已执行、密钥已经同步、ALB 已接通或系统达到了目标吞吐。

## 生产发布

发布门禁的迁移 Job 必须覆盖运行时配置的全部物理库，分批和金丝雀都在该 Job 内执行。独立恢复任务可将
`EMALL_MIGRATION_SHARDS` 设为子集，但必须显式设置 `EMALL_MIGRATION_DATABASE_SHARD_COUNT` 为完整的物理库数量
（未分库的服务为 1）。例如总数为 8、仅重跑 0 号订单分片时，目标仍是 `emall_order_00`。
先使用 `EMALL_MIGRATION_DRY_RUN=true` 核对计划；不要用子集恢复任务的成功状态放行全服务。
常规表与 Outbox 表的数量分别跟随 `EMALL_TABLE_SHARD_COUNT` 和 `EMALL_OUTBOX_TABLE_SHARD_COUNT`。

迁移 Job 的名称是服务名加迁移规格的摘要，不再截断镜像标签。镜像引用、目标库、分表数或其他 Job 规格变更时，
新的业务 Pod 只能等待新 Job；不能拿旧 Job 的 Complete 状态放行。升级这套命名规则会重新执行一次迁移，
应先核对 Flyway 历史、备份和脚本幂等性，不要并行部署两个版本。摘要绑定的是配置，不验证仓库中的标签内容或外部 Secret 的值；
必须禁止覆盖已发布的迁移镜像标签。恢复备份后也要重新核查实际库，不能只看历史 Job。

init 容器直接执行 `/bin/kubectl wait`，使用仅挂载到该容器的 API 令牌。角色的 `get/list/watch` 都限定到同一个
`resourceNames`；不允许无条件列举 Job。覆盖 `migration.waiterImage` 时应按照目标集群的版本选择兼容的 kubectl，
镜像须提供 `/bin/kubectl`，并使用 `@sha256:` 固定摘要。不要为诊断门禁而给业务服务账号增加 Secret 读取权限。
隔离 Kind CI 用一个无副作用的 Job 和实际 init 容器验证从阻塞到放行，不访问数据库；预生产仍须用真实迁移镜像和受限账号验证。

没有 Docker 时，可在 Windows 解压[已验签的 MySQL 8.4 发行包](https://dev.mysql.com/doc/refman/8.4/en/checking-gpg-signature.html)，从仓库根目录运行：

```powershell
mvn -Pall-modules -pl "inventory,order,payment,migration-runner" -am verify "-DskipITs=false" "-Demall.mysql.home=C:/tools/mysql-8.4.4-winx64"
```

`emall.mysql.home` 指向含 `bin/mysqld.exe` 的目录，不是已有数据库的数据目录。租约、库存、订单支付消费、支付意图和迁移专项各自初始化临时数据目录，
只监听随机回环端口，结束时关闭进程。这不启用 Kafka、Redis 等容器测试；对可选用两种后端的契约，显式要求 `emall.integration.require-docker=true` 时仍须启动容器。

对已填充的支付分表，迁移器分两条在线 DDL 创建不可见虚拟列和唯一索引，不自动降级为阻塞的表复制。
若存在多个未关闭的支付意图，Job 会失败。须先与支付渠道及账本核对，再修复冲突并重试，不要为放行而直接删除支付记录。
新建分表仍可保留 MySQL 原生函数索引；已有分表只接受等价的表达式、唯一性和索引元数据。

**有数据的 V9 库存分表不能只补列。** 普通发布遇到这种表会失败，必须安排一次独立的停写升级。此入口只处理同库、同编号的库存基础表、桶表和预占表；不会帮你切流或冻结旧客户端。

1. 备份整个目标物理库（含共享库存流水和 Flyway 历史），演练恢复。确认主库、分表数量、目标库编号和可用磁盘。封住所有旧写入口，停掉定时任务、消费者与重试 Worker，等在途事务排空；在主库和各实例复核，不要只缩容 Web 服务。
2. 使用与本次发布相同的库存迁移制品、专属 JDBC 配置和凭据，先对一个物理库运行独立的 `migration-runner`。保留真实的总库数和分表数，仅缩小 `emall.migration.shards`。在正常参数之外传入 `--emall.migration.inventory-v9-writers-drained=true` 和 `--emall.migration.approval-reference=<实际变更单>`。这是运维人员对停写的确认，不是程序自动检测到停写；不要把开关长期加入 Chart。账号需要在本库创建临时表，不需要 SUPER。
3. 迁移器检查 InnoDB 和历史预占，再以每批最多 256 个 SKU 的事务转换。旧补货差额只补入第一个桶，基础表保留原先的预占和售出；每个 SKU 登记一条期初流水。遇到缺少历史预占、账本已有同一 SKU 的其他来源（包括逻辑表）、表结构漂移或余额不符时会拒绝继续。先用备份和原始记录核实归属；不要为了放行而删除流水或把 `V9_PENDING` 手动改成 `SINGLE_ROW`。
4. 中断后维持停写，用原参数重跑。已完成的批次不再搬库存；未完成表的默认值保持 `V9_PENDING`，普通发布不能放行。核对每个 SKU 的基础表加桶余额、按层的预占和售出、期初流水，再关掉一次性开关运行正常迁移门禁。所有目标物理库通过后才恢复写入。若需回退，按同一恢复点还原数据与流水，不要仅回滚应用镜像。

仅在已核实所有物理库均为空时，使用新集群配置。它显式选择 `MIX64_V2`：

```powershell
helm install emall ops/helm/emall `
    --namespace emall `
    --create-namespace `
    --values values-production.yml `
    --values ops/helm/emall/values-empty-cluster.yaml
```

存量集群升级必须沿用已安装的 `EMALL_SHARDING_KEYHASH`，即使更换命名空间或重新安装也不例外。
不要用空库配置直接升级旧库。跨算法迁移需要独立的迁移、校验和切流流程。

订单补偿协议升级时，先发布所有库存实例，再发布订单实例。旧库存实例不支持按 SKU 和请求号写取消记录，
且旧版本的重复写可能覆盖取消状态；因此不能混用新补偿和旧库存写入器。严格切换时先排空旧订单请求和恢复任务。
上线后不要清理仍可能收到重放的取消记录；它们阻止迟到的预占，并不代表实际扣过库存。

升级前先确认外部身份和风控服务可用。运行密钥中的 `identityProviderUrl`、`riskProviderUrl` 必须是 HTTPS 基址；订单和支付显式引用这两个必需键，缺键的 Pod 不启动。外部适配器需兼容 `POST /api/identity/sessions/validate` 和 `POST /api/risk/evaluate` 的现有请求、授权及响应约定，且身份提供方须签发网关可验证的令牌。不要将供应商接口暴露为交易网关的公共路由。

原先部署过 user、identity、risk 的集群应先接入外部服务、验证测试账户和故障拒绝行为，再切换流量并排空旧服务。保留原账号数据、消费位点和迁移记录；缩减 Chart 不授权删除数据库或清空历史目录。旧版账户迁移步骤见 Git 提交 `3f1f98e`。

不要对包含全部服务的发布使用全局 `--atomic --wait`，否则单服务迁移故障会人为扩大成整个平台回滚。发布控制器应分别
跟踪 5 个 Job 和 6 个 Rollout 的状态，只重试或回滚失败服务。镜像 tag 不能是 `latest`；生产流水线应进一步使用
不可变 digest，并在预生产环境完成 Server-Side Dry Run、策略检查、容量门禁和渐进式发布后再提升版本。
