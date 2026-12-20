# 架构设计

本文说明 eMall 的整体架构目标、分层、核心服务边界、交易关键链路、一致性策略和下游恢复策略。

部署和构建包含哪些模块见[模块清单](modules.md)。本文说明它们如何协作；设计取舍和按场景拆解的数据流见
[设计深度说明](design-deep-dive.md)。

## 目标

- 注册用户规模：10 亿。
- 日活用户规模：1 亿。
- 峰值并发：100 万。
- 核心要求：水平扩展、故障隔离、流量治理、最终一致性、自动恢复、可观测、灰度发布。

这些数字是设计目标，不是实测结果。并发数不能直接当作每秒订单数；压测口径、单 Cell 实测与容量外推的边界见[容量验证说明](capacity-verification.md)。

## 总体架构图

![核心交易架构](assets/architecture-overview.svg)

默认只运行网关、商品、库存、订单、支付。生产 Helm 拓扑另部署分片路由服务 `routing`；`migration-runner` 作为数据库迁移 Job 运行，不是在线服务。
身份和风控由外部系统提供，本仓库不部署注册、登录或档案服务。本地 Compose 使用固定测试用户、不验证登录令牌，仅供回环地址调试。

## 核心交易链路

1. Web 和 App 通过同一网关下单。生产网关验证令牌并限流；订单服务按请求号去重，向商品服务取报价，通过风控后向库存服务发起预占。
2. 库存已预占时，订单为 `CREATED`；已释放时为 `CANCELLED`；结果未定时为 `PENDING_RETRY`。客户端不能把 HTTP 请求成功当作预占成功。
3. 支付服务验证渠道回调，将收款、借贷分录和 Outbox 在本地提交，再尝试确认订单。订单接口返回 503 或确认响应丢失时，回调仍可返回 `SUCCEEDED`、`orderConfirmed=false`；前者表示已收款，不表示订单已履约。Kafka 消费和补偿任务可继续确认，不能仅因下游超时就退款。

Saga 在哪一步落库、不同库存结果是否发出订单事件，见[下单事务的真实边界](learning/checkout-and-recovery.md#下单事务的真实边界)。

## 核心交易数据流图

![核心交易数据流图](assets/core-transaction-data-flow.svg)

这张图强调数据不是在一个数据库里完成所有更新，而是由各服务本地写入，再通过事件、补偿和对账协作。

## 一致性策略

- 强一致只放在资金、核心库存写入和订单状态变更等关键位置。
- 缓存中的商品详情允许短暂滞后，不用作成交报价。
- 下单由 Saga 记录进度并协调库存补偿；状态变更通过事务 Outbox 对外发布，不要求订单库、库存库和 Kafka 同时提交。
- MQ 消费必须幂等，业务表需要保存 `request_id`、`message_id` 或独立去重记录。

**升级跨桶预占和订单补偿。**

1. 先执行订单 V19 迁移，核对逻辑表和全部物理分表的 `order_create_saga.quantity`。需要补偿的旧记录若缺少数量，必须转人工核对，不能将空值当作 0 或猜测数量。
2. 先升级库存服务及过期任务，再发布使用带数量确认和取消接口的订单服务。生产配置（`production`）默认禁止新建跨桶预占；单桶不足但总量足够时返回可重试的 `SYSTEM_BUSY`，不持久化为缺货。所有库存实例都能处理跨桶记录后，设置 `emall.inventory.split-reservations-enabled=true` 并滚动更新。
3. 跨桶时按固定顺序在同一事务中预占，内部用 `bucket_no=-1` 标识，分配明细存入 `inventory_stock_ledger`。确认、取消和过期释放只按原流水结算。未结算前不得清理对应流水，缺失或不一致时停止结算并对账。
4. 回退前先关闭新建开关并排空在途请求，保持新版结算任务运行。在每个库存分表执行 `SELECT COUNT(*) FROM inventory_reservation WHERE status='RESERVED' AND bucket_no=-1`（替换为实际表名），全部为零后才可回退到不识别跨桶记录的版本。订单调用方须先回到与旧库存接口兼容的版本。

[下单进程崩溃用例](../order/src/test/java/com/emall/order/saga/OrderSagaCrashIT.java)在订单事务提交前后分别终止进程。恢复时，未提交的订单释放原预占，已提交且与 Saga 一致的订单保留预占；提交证据矛盾则转人工核对。该用例与库存 Dubbo 超时用例都用 `emall.inventory.rpc-jar` 指向本次构建的库存包。

**从无序号事件升级。** 同一消费者、同一聚合尚无已提交的正版本时，仍可处理历史消息；不同历史消息之间的先后不能靠消息 ID 推断。首个正版本建立基线后，已成功的同一消息 ID 仍去重；此前未处理的无序号消息不能再改变业务状态，按契约错误处理。核对原交易和当前状态后再处置死信，不能为重放随意补一个更大的版本号。

切换时先更新并排空旧消费者，再启用新版生产者；旧进程不会因为新进程已部署就自动获得版本保护。MySQL 守卫只保护写入同一消费分片的事务。它不为跨分片写入、独立外部调用或两代服务混跑提供额外保证。

[库存消费者升级用例](../inventory/src/test/java/com/emall/inventory/messaging/InventoryRollingUpgradeIT.java)先退出没有版本保护的原包，再让过渡版本（`emall.inventory.bridge-jar`，`b19d99b`）和新版共同持有分区。引入带序号消息的前提是所有旧实例都已排空，包括待启动的旧副本。混跑和接管之后分别检查迟到消息、提交位点与库存流水。这里只构造消费端消息，真实发布由下述订单用例验证。

[商品回放用例](../product/src/test/java/com/emall/product/messaging/ProductEventRollIT.java)先写一条无序号的历史商品，再使用历史商品包（`emall.product.previous-jar`）、当前包和历史回退进程改价、改名、下架。两个搜索进程从头重放，核对索引、回执、死信和位点。`emall.search.previous-jar` 是归档搜索代码加[启动与版本补丁](../ops/test/previous-search-bootstrap.patch)和当前公共消息组件的 MySQL 兼容包，不是历史原包。无序号消息用版本 0，不能用毫秒时间戳与聚合序号比较；已有错误版本的索引需单独对账或重建。

收件箱 `DEAD` 表示不再重跑业务，**不表示死信主题已收到消息**。此状态重新投递时继续走死信处理，直到发送成功才推进消费位点。发送成功后、提交位点前若进程退出，死信仍可能重复；处理死信时要按原主题、分区和位点去重。

[订单生产者切换用例](../order/src/test/java/com/emall/order/messaging/OrderProducerRollIT.java)让两代订单进程使用独立的发号器编号，共享订单库。升级时由新版取消旧版创建的订单，回退时由旧版确认新版创建的订单；两次都从即将退出的实例读取状态后才停止它。用例核对 Kafka 中的四个业务事件和 Outbox 回执，再用旧库存 JAR 从明确提交的位点 0 重放同一分区，检查消费位点、死信和库存流水。支付确认来自内部 HTTP 命令，不涉及真实支付渠道。

[支付事件回放用例](../payment/src/test/java/com/emall/payment/messaging/PaymentEventRollIT.java)用真实下单取得快照，只向支付进程开放快照查询，不转发 HTTP 确认。这样订单变为 `PAID` 时可以核对支付 Kafka 消息、订单收件箱、确认绑定和库存流水，不会把 HTTP 补偿当成消费成功。退款只核对支付账本，不把退款自动当成退货入库。支付渠道是进程内测试适配器。

复验时将 `emall.inventory.previous-jar`、`emall.order.previous-jar`、`emall.payment.previous-jar` 指向对应历史 JAR。历史支付提交 `a0f7bf33` 的原包不能启动：Spring 无法从防重放组件的两个构造器中选择。构建历史支付变体时仅回移[构造器注入注解](../ops/test/previous-payment-bootstrap.patch)，不改历史事件或账务代码；原包不能作为可回退版本。四个当前服务由同一轮 Maven `verify` 打包。固定提交、构建顺序、用例筛选和容器参数见 [CI 的 rolling-trade-events 作业](../.github/workflows/ci.yml)。本地也可指定 `emall.mysql.home`、`emall.kafka.home` 和 `emall.redis.executable` 启动隔离的原生进程；默认构建跳过这些跨版本用例。

[库存发布与指标重放用例](../inventory/src/test/java/com/emall/inventory/messaging/InventoryPublisherReplayIT.java)只隔断库存生产者到 Kafka 的连接，不阻断测试对 Kafka 的观测。库存旧包留下的两笔待发事件由新包补发，新包留下的两笔由回退的旧包补发。参数 `emall.inventory.publisher-previous-jar` 指向旧发布器（`a0f7bf33`），与测试旧消费者的参数不同。

库存指标的实际订阅者已不在交易核心部署内。测试参数 `emall.analytics.previous-jar` 使用归档分析服务（`540bdcc6`）的 MySQL 模式。原包第一次读数正确，冷启动从位点 0 重放时却会重复计数。重放候选包只回移 `67523a3` 的持久化收件箱配置，并[缩小启动扫描范围](../ops/test/previous-analytics-bootstrap.patch)，不改指标业务代码。旧库若已有指标而没有对应的消费回执，不要直接在原表上从头重放；应从完整事件记录重建到空库，核对业务维度和数值后再切读。Kafka 保留期不足时，需要先找回缺失事件，不能靠重置位点修复。

## 下游平滑恢复

`governance` 模块中的 `AdaptiveRecoveryController` 用于表达下游故障后的平滑恢复思路：

- `OPEN`：熔断打开，快速拒绝请求，保护调用方线程池和下游服务。
- `HALF_OPEN`：只放少量探测流量，例如 5%。
- 连续成功后逐步增加流量。
- 恢复阶段出现失败立即重新打开熔断，避免打爆刚恢复的服务。

真实生产中，这套逻辑应结合 Sentinel 指标、实例健康检查、自动扩缩容事件和发布系统一起使用。
