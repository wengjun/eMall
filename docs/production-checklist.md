# 十亿用户电商生产检查清单

本文是生产就绪检查清单。它用于提醒大型电商系统上线前需要验证的能力，不表示当前本地工程已经完成所有真实生产要求。

## 业务正确性

- 下单必须幂等，重复 `requestId` 不能创建重复订单。
- 库存预占、确认和释放必须防止超卖。
- 支付回调必须幂等，重复回调不能重复记账。
- 退款、售后、对账必须能发现并修复不一致。
- 价格和优惠必须保存下单快照，历史订单不能被新规则改写。

## 高并发和性能

- 网关需要限流、鉴权、防刷和热点保护。
- 热点 SKU 需要库存桶、预热、排队或令牌机制。
- 商品、价格、搜索等读多数据需要缓存和失效策略。
- 秒杀流量应与普通下单链路隔离。
- 压测必须覆盖读多、热点 SKU、支付回调和 MQ 积压场景。

## 数据和一致性

- 每个服务拥有自己的数据库 schema 和 Flyway 历史。
- 跨服务流程使用本地事务、Outbox、幂等和补偿。
- MQ 消费者必须可以重复消费。
- 定时任务需要分布式锁或分片调度。
- 关键账务需要对账和人工修复入口。
- 历史数据需要归档、冷热分层和恢复方案。

## 安全和风控

- 敏感字段需要加密或脱敏存储。
- 内部运维接口必须有内部令牌、操作人和审计记录。
- 外部开放平台必须校验签名、时间戳、nonce 和配额。
- 登录、注册、优惠券、下单、支付、退款、秒杀都需要风控。
- 生产密钥必须通过密钥管理系统轮换，不能写死在配置中。
- 平台团队必须预先创建 `ClusterSecretStore/emall-platform-vault`；仓库中的 `ExternalSecret` 只引用该受管入口，
  不保存 Vault 地址、认证材料或静态 Kubernetes `Secret`。
- 生产运行保护器必须默认开启；缺失密钥、占位值、弱密钥、非 HTTPS 支付渠道和不安全降级配置都必须阻止 Pod 启动。

## 发布和运维

- 所有服务需要健康检查、优雅关闭和资源限制。
- 发布需要灰度、回滚和自动化校验。
- 重要 Topic、延迟预算和回放计划需要治理。
- 故障处理必须有 Runbook。
- 生产变更需要审批、审计和责任人。

## 动态配置

- 限流阈值、熔断参数、降级开关、灰度比例应支持动态配置。
- 关键配置变更需要审计。
- 配置下发失败时，服务应继续使用安全的本地默认值。
- 配置中心故障不能影响核心交易链路。

## 灰度发布

- 发布前需要定义成功指标、失败阈值和回滚条件。
- 灰度流量应从小比例开始逐步放大。
- 支持按用户、设备、区域、商家或单元做灰度。
- 灰度期间需要观察错误率、延迟、支付成功率、库存失败率和告警。

## 所有权和流程

- 每个服务需要明确 owner。
- 每个数据库、Topic、缓存 key、配置项需要明确 owner。
- 每个告警需要明确处理人和 Runbook。
- 每次重大发布需要容量评估、风险评估和回滚方案。

## 当前工程状态

当前工程已经具备很多生产基线能力，例如多模块微服务、MySQL/Flyway、Redis、Kafka Outbox、补偿、对账、
可观测、Kubernetes 清单、单元测试和集成测试。但真实生产前仍需要真实基础设施、持续压测、安全合规、
运维流程和团队值守体系。

## 待补齐的验收证据

[历史审查记录](review-history.md)仍有代码已修复但外部验收未闭环的事项。以下复选框记录发布前需补齐的证据，
通过相应验收后，关联发布版本与报告再勾选；代码修复或历史测试通过数量不能代替当前发布验证。

- [ ] 库存 MySQL 复验：执行
  [InventoryRepositoryIT](../inventory/src/test/java/com/emall/inventory/repository/InventoryRepositoryIT.java)，
  验证库存模式切换、补货幂等、并发预占及库存流水一致性，保留未跳过的测试报告。
- [ ] 搜索真实组件与规模复验：执行
  [ElasticsearchSearchRepositoryIT](../search/src/test/java/com/emall/search/repository/ElasticsearchSearchRepositoryIT.java)，
  并在百万文档和目标中文分词配置下验证召回、稳定分页、索引切换及延迟，不能以默认小数据集替代。
- [ ] 全组件和部署后链路验收：按[集成测试说明](integration-testing.md)启用 Docker 强制检查与所需 Smoke 开关，
  保存 MySQL、Redis、Kafka、Elasticsearch 和下单支付、补偿等链路的执行结果，核对跳过项及原因。
- [ ] 预生产容量与故障验收：按[容量验证说明](capacity-verification.md)记录流量模型、长时间稳定性、
  多可用区及多区域恢复结果；关联镜像版本、部署配置、数据规模和原始报告后才能确认目标达标。

### P0-05 支付消费事务复核

2026-11-27 复核发现历史完成标记遗漏了支付消息消费者的外层事务，以下单独记录修复和验证边界：

- [x] 支付消费者只在本地事务中保存待确认意图、消息处理状态和聚合版本；路由及所有权检查位于事务前。
- [x] 支付、取消先持久化处理方向再调用下游；CAS 比较状态及待重试原因，旧任务不能覆盖相反方向。
- [x] 编排入口拒绝已有数据库事务；消费事务及失败记录事务直接配置本地事务超时预算，默认 3 秒。
- [x] 新增事务契约覆盖消息记录失败回滚、重启补偿、下游不可用、取消冲突、旧快照更新拒绝、
  支付取消同时读取旧状态后的竞争、订单与 Outbox 原子提交、外层事务误用。
- [ ] 在 Docker 环境执行同一组 MySQL 契约和生产 Flyway 迁移，保留未跳过的报告。
- [ ] 在真实 Kafka、RPC 和分片部署下验证重投、节点退出与补偿恢复；确认事务时长及连接占用预算。

H2 验证入口为
[PaymentEventConsumerTransactionIT](../order/src/test/java/com/emall/order/messaging/PaymentEventConsumerTransactionIT.java)，
真实 MySQL 验证入口为
[PaymentEventConsumerMySqlIT](../order/src/test/java/com/emall/order/messaging/PaymentEventConsumerMySqlIT.java)。
H2 使用测试表结构，MySQL 使用生产迁移；本地测试通过不等于 MySQL、消息中间件及生产容量验收通过。

本次验证命令：

```powershell
mvn -pl order -am verify '-DskipITs=false' '-Dit.test=PaymentEventConsumer*IT' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

2026-11-27 结果：构建、Checkstyle 和 240 项单元测试通过（`common` 188、`governance` 6、`order` 46）；
8 项 H2 事务集成测试通过，8 项 MySQL 测试因没有可用的 Docker 环境而跳过。本命令只选择支付消费集成测试，
不代表全工程集成测试已执行。发布验收必须增加 `-Demall.integration.require-docker=true`，并完成上面的真实链路检查。
