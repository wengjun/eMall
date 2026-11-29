# 国内互联网技术栈适配

[文档索引](README.md) | [架构设计](architecture.md) | [运维配置索引](../ops/README.md)

同一笔订单在本地和生产使用相同的交易逻辑，但找到下游、传输请求和排查故障的方式不同。Java 17 和 Spring Boot 承载服务，MySQL 保存交易记录，Redis 用于缓存和流量控制，Kafka 传递已提交的业务事件。

## 本地和生产如何调用下游

| 调用或配置 | 默认 Compose | Helm 默认值 |
| --- | --- | --- |
| 网关 → 商品、库存、订单、支付 | 通过 Docker 服务名直接发 HTTP，例如 `http://order:8084` | Chart 也注入基于 Kubernetes Service 名的 HTTP 地址，覆盖网关配置文件中的 `lb://` 默认值 |
| 订单 → 商品报价 | HTTP | HTTP；商品不是 Dubbo 提供方 |
| 订单 → 库存；支付 → 订单 | HTTP，`DUBBO_ENABLED=false` | 库存、订单、支付使用 Dubbo，注册中心为 Nacos；网关不参与这些 RPC |
| Nacos 与基础设施 | 不启动 Nacos；使用本地 MySQL、单节点 Redis 和 Kafka | 开启 Nacos 服务发现，默认关闭 Nacos 配置中心，启用 `redis-cluster` profile；相应中间件须由部署环境提供 |

实际取值见 [Compose](../compose.yml)、[Helm values](../ops/helm/emall/values.yaml)、[共享地址配置](../ops/helm/emall/templates/configmap.yaml)和[各服务的 Dubbo 配置](../ops/helm/emall/templates/rollout.yaml)。

Nacos 负责注册发现，Dubbo 负责执行 RPC；启用注册发现不等于所有 HTTP 请求都会经过 Nacos。协议由客户端配置及可用的 RPC 引用决定，不是在 Dubbo 写请求超时后再用 HTTP 重发。否则第一次预占可能已经成功，第二次发送又会引入一次结果未知的写入。参见[库存客户端](../order/src/main/java/com/emall/order/integration/InventoryClient.java)和[订单客户端](../payment/src/main/java/com/emall/payment/integration/OrderClient.java)。

## Sentinel

生产 Chart 启用 Sentinel。报价失败必须拒绝下单，不能用零元继续；库存预占超时不能判断库存是否已扣；支付通知订单失败也不能撤销已经确认的渠道收款。因此保护下游并不等于给所有接口返回同一个默认值。

`order.product.quote`、`order.inventory.reserve` 和 `payment.order.confirm` 是三个可在代码中定位的资源。Sentinel 的 `blockHandler` 处理限流或熔断阻断，`fallback` 处理调用异常；幂等和持久化补偿负责处理未决的业务结果。恢复时如何放量见[流量治理决策](adr/003-sentinel-and-adaptive-recovery.md)。

## MyBatis-Plus

单表 CRUD、分页和条件更新优先使用 Mapper。支付状态从 `CREATED` 切换为 `SUCCEEDED` 时，关键不是少写几行 SQL，而是让更新条件包含预期旧状态，并检查受影响行数。Outbox 领取和任务租约等依赖特定锁或索引的操作保留显式 SQL。具体约定见[持久层规范](persistence-conventions.md)。

## ELK

应用输出结构化日志，不在交易事务中调用 Elasticsearch。扩展环境可用 [Logstash 管道](../ops/elk/logstash.conf)写入 Elasticsearch，通过 Kibana 检索；默认 Compose 不部署这套平台。支付未确认时如何关联支付号、事件和订单，见[可观测性](observability.md)。

## HTTPS/TLS 边缘接入

本地从回环地址通过 HTTP 调试。生产由 [Gateway API 清单](../ops/helm/emall/templates/gateway-api.yaml)声明 HTTPS 监听器、证书引用和路由，由集群中的控制器和 ALB 终止 TLS，再把 HTTP 请求送到交易网关。公网连接已加密并不能代替交易服务校验身份、订单归属和回调签名；内部 mTLS 是独立选项，Chart 默认关闭。

## 生产扩展基线

- **分片：** 订单按用户路由；只拿到订单号时需要先确定归属，不能随便选一个分片写入。权威目录和缓存的区别见[多区域策略](multi-region-strategy.md)。
- **缓存：** 商品展示允许缓存短暂滞后，下单必须取成交报价。引入本地 L1 和 Redis L2 缓存是为了降低读开销，不是为了在报价失败时继续成交。
- **部署与容量：** 在线服务由同一套 [Helm Chart](../ops/helm/emall/README.md)生成。配置了分片、缓存和水平扩容不等于达到目标吞吐；如何取得单 Cell 的实测证据见[容量验证说明](capacity-verification.md)。
