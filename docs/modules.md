# 模块与验证场景

[项目首页](../README.md)。默认只学习、构建和启动交易核心版，扩展模块仅在验证相应技术时使用。

| 范围 | 模块 | 用来验证什么 |
| --- | --- | --- |
| 默认 | `gateway`、`product`、`inventory`、`order`、`payment` | 接入限流、结算报价、并发库存、幂等下单、支付确认 |
| 默认 | `common`、`governance` | 分片、事务、Outbox 和下游平滑恢复；不是独立服务 |
| 默认 | `smoke`、`loadtest` | 验证交易结果与重复请求，测吞吐、延迟与积压 |
| 按需 | `routing`、`migration-runner` | 分片路由目录和分批数据库迁移 |
| 仅测试 | `chaos` | 校验故障演练、部署和安全清单；不发布 JAR，不运行服务 |

`mvn test` 构建 9 个模块并运行单元测试。验证全部 12 个模块用
`mvn -Pall-modules "-DskipITs=false" verify`，只测路由用 `mvn -Pall-modules -pl routing -am test`。
Maven profile 选择构建模块，Spring profile 选择服务运行行为。

[本地 Compose](../compose.yml) 启动 5 个在线服务；[扩展 Helm 拓扑](../ops/helm/emall/README.md) 部署
6 个在线服务（五个交易服务和分片目录），迁移器作为 Job 运行。两者都不代表百万并发已经验证。
账户、档案和独立风控服务的最后保留版本是 Git 提交 `3f1f98e`。生产交易仍需校验可信身份和风险决策；这些能力通过外部接口接入，不在本仓库重新实现。
原有商城外围实现可从[精简前的 Git 快照](https://github.com/wengjun/eMall/tree/540bdcc)查阅。
