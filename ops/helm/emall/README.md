# eMall 唯一生产部署 Chart

[项目首页](../../../README.md) | [运维配置索引](../../README.md) | [Kubernetes 辅助资产](../../k8s/README.md)

`ops/helm/emall` 是 9 个在线 Java 服务的唯一生产部署事实源。仓库不提交手工同步的渲染结果，也不再维护另一套服务级
Kubernetes 清单。

Chart 统一生成以下对象：

- Argo Rollout、Service、HPA、PDB、ServiceAccount 和最小权限迁移门禁 RBAC。
- ConfigMap、NetworkPolicy、拓扑分散、Pod 反亲和、安全上下文、探针、优雅关闭和资源规格。
- Gateway API HTTPS 入口、发布 AnalysisTemplate，以及可选 Istio mTLS 策略。
- 9 个服务的端口、数据库地址、服务地址、容量等级和分片/RPC 差异配置。
- 8 个数据库服务各自独立的迁移 Job、迁移镜像、ExternalSecret、ServiceAccount 和应用启动门禁。

## 前置条件

- Kubernetes 1.30 或更高版本。
- Helm 4.2.0 或经兼容验证的后续版本。
- Argo Rollouts 1.8.3 CRD 和控制器。
- Gateway API CRD、可用的 `GatewayClass`、Metrics Server 和 Prometheus。
- 平台预先创建 `emall-runtime-secret` 与 TLS Secret，并安装 External Secrets Operator；仓库不保存生产密钥。
- 密钥系统按 `emall/migrations/<service>` 提供服务级 `username` 和 `password`，账号只能访问对应业务库及其分片。

升级前先确认外部身份和风控服务可用。运行密钥中的 `identityProviderUrl`、`riskProviderUrl` 必须是 HTTPS 基址；订单和支付显式引用这两个必需键，缺键的 Pod 不启动。外部适配器需兼容 `POST /api/identity/sessions/validate` 和 `POST /api/risk/evaluate` 的现有请求、授权及响应约定，且身份提供方须签发网关可验证的令牌。不要将供应商接口暴露为交易网关的公共路由。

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
分片服务需要合计其物理库池；未分片的 routing、identity、risk 同样占用共享额度，池上限由
`database.shardConnections.unshardedPoolSize` 设置，最小空闲数为 0。Chart 同时检查单服务和共享预算：
各服务峰值之和不得超过 `sharedBudget × (100 - headroomPercent) / 100`。此值不是数据库容量实测值；
预留迁移、运维以及仍在排空的 Pod 所需连接，并在滚动升级和数据库重连时采集实际峰值。

虚拟分片切换期间，操作方先读取当前映射的 `migrationId`、`mappingVersion` 和 UTC `cutoverNotBefore`。
进入 `CUTOVER_PENDING` 或 `ROLLBACK_PENDING` 后，等待该时间点，确认所有写入方（包括后台任务）已冻结且在途事务已结束，
再取得当前主库的复制游标，等目标应用到该游标，按同一快照和稳定顺序校验业务行数与内容摘要。提交的证据结构如下
（值仅示意，必须替换成当次采集结果）：

```json
{"copyCursor":"binlog-file:position","sourceRowCount":375,"targetRowCount":375,
 "sourceChecksum":"digest","targetChecksum":"digest","cdcLag":0,
 "fence":{"migrationId":"current-migration-id","mappingVersion":6,"sampledAt":"2026-07-15T10:00:02Z","writesDrained":true}}
```

把该对象作为 `advance` 或 `rollback` 请求的 `evidence` 字段，`expectedVersion` 也取当前冻结版本。
回切时以**新主库为源**重新取证，不得复用正向结果。旧客户端不传证据将被拒绝并保持冻结；应先升级操作端，
统一控制面与采集器时钟。切主前撤销迁移不需要反向复制。控制面只校验证据，不负责执行 CDC、停止写入或证明采集器可信。

任务租约升级应先排空旧版调度器。新版每次领取都会生成不同令牌，使用数据库时钟续租；
失去租约时只能阻止后续工作，不能撤回已发出的请求，外部副作用仍需业务幂等或条件更新。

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

### 业务键目录计划切主

`routing` 的业务键点查和分页重建必须连接**写端点**，不要按 SQL 是否为 `SELECT` 分流。MySQL 的 `read_only` 或 `super_read_only` 为真时，服务返回不可用，不签发「键不存在」的答复。这个检查不能识别被错误提升的落后主库，也不能替代外部防双主机制。

1. 核对源库和候选库的服务器 UUID、GTID 模式、复制通道及过滤规则。冻结业务键变更，排空所有在途写，在管理面隔离旧主，确认 `@@GLOBAL.super_read_only=1` 之后从同一旧主保存 `@@GLOBAL.gtid_executed`。仅替换 DNS 不会阻断已有连接。
2. 保持候选库只读。在候选上用参数绑定执行 `SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 30)`，传入已保存的完整事务集。只有返回 `0` 才表示这些事务已执行；超时、SQL 错误、复制过滤或存在未解释的额外事务均不能放行。对照源库核对关键业务键的归属、版本、过期时间及注销围栏；GTID 相同不能证明过滤过的表内容相同。
3. 只有旧主仍隔离且核对通过，才由数据库控制面提升候选库并切换写端点。用新连接核对实例 UUID、已知键、缺失键、分页及所有权冲突，再开放业务；检查旧连接仍不能授权。旧主失联且无法证明最后提交位置或排除双主时，按灾备策略保持拒写，不宣称零数据丢失。

这里的 GTID 等待用于计划切换，不是异步复制的自动故障转移保证。参见 [MySQL 8.4 GTID 复制说明](https://dev.mysql.com/doc/refman/8.4/en/replication-gtids-howto.html)。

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

用户注销升级时，先把 user 的 V7、V8 迁移应用到所有物理表，安装 identity V4 和 routing V3。
使用包含上述版本的不可变迁移制品，并给 `migration.imageTag` 分配未使用过的标签。核对各用户库的 Flyway 历史及每个物理表的
`release_proof`、`release_claim_token`，再放行 user。
暂停旧版生命周期写入和消费，先升级 identity 消费者，再切换 user 生产者，然后恢复消费。
积压的 v1、v2 删除完成回执仍可读，但不再触发身份注销；v2 只证明释放过某个号码。
只有当前状态变更周期内、确认本账户和本次绑定的 v3 回执才可删除凭据。先排空所有旧 identity 消费者，再开放 v3 写入；
不可回滚到会接受 v2 完成回执的 identity。identity V4 对旧行以升级时最近发布的版本为保守下界；
后续对账会重发，真实状态切换才推进该下界。若发现已确认版本高于已发布版本，应隔离核查，不能直接降低水位。
切换期间暂停并排空旧版注销写入；旧版写入器不会登记恢复记录。新版本在同一次更新中脱敏档案、登记路由摘要和重试时间。
档案脱敏后身份保持 DELETION_PENDING。后台确认目录释放并记录成功之后，下一次身份对账才发送删除完成回执；
不要以档案 CLOSED 代替该回执。档案从未创建但已占用号码时，也会按身份事件的原始绑定恢复清理。
目录不可用时不跳过清理；监控 `emall.user.mobile.release` 的 retry/completed 计数，并在各用户分表按
`release_due_at` 索引检查最早的积压任务。每次领取使用独立令牌，过期后或被接管的工作进程不能登记完成；
若 `lost-claim` 持续增加，应检查目录延迟、进程停顿和接管频率。任务完成后清空路由摘要与令牌，只保存以字段保护密钥计算的账户与路由 HMAC；
禁止把摘要或证明写入日志。存量完成位没有证明，或当前密钥不能验证证明时，用下一次携带原始绑定的注销对账重新释放；
不回填虚构证明。最终的 DELETED 通知不包含原始绑定，只能核对已经擦除并完成释放的档案，不能用于擦除活跃档案。
升级前已脱敏但身份仍为 DELETION_PENDING 时，可用含原始绑定的身份对账事件恢复。若身份也已彻底删除，则需用受控的历史证据核对用户 ID 和目录键；
不能因为用户是 CLOSED 就释放号码，也不能靠清空 Redis 或整个目录恢复。

手机号目录升级期间，暂停注册、恢复和注销消费及其重试，排空在途绑定与释放，并替换**全部**旧 routing 实例后再放行新 user。
旧目录实例写入时不会检查 `user_mobile_owner_fence`；不能靠一次新版接口探活证明整个集群均已切换。
新 user 只接受 `/user-mobile/{lookupHash}/revoke` 返回的账户和摘要都匹配的回执，不会降级到旧布尔接口。
即使当时没有路由，成功调用也永久禁止该账户再获取任何手机号；同一号码仍可由新账户绑定。
目录的禁绑记录只有账户 ID 和撤销位，不保存号码；不得定时清理。备份、恢复和容量预算须覆盖该表及路由表。
恢复两表到同一个一致性时间点，并核对快照之后的注销再开放写入，不能只恢复路由表。
旧版释放证明只证明曾经释放，并不证明目录已禁止重绑。身份仍在等待注销时，新 user 会重新核验原始绑定并申请新证明。
升级前已完成注销的账户和积压的旧 v3 事件不会自动补上禁绑记录；切流前须核对历史擦除证据并补录、核验，无法确认时保持隔离。

不要对包含全部服务的发布使用全局 `--atomic --wait`，否则单服务迁移故障会人为扩大成整个平台回滚。发布控制器应分别
跟踪 8 个 Job 和 9 个 Rollout 的状态，只重试或回滚失败服务。镜像 tag 不能是 `latest`；生产流水线应进一步使用
不可变 digest，并在预生产环境完成 Server-Side Dry Run、策略检查、容量门禁和渐进式发布后再提升版本。
