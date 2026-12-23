---
title: 配置项
description: 每组 9.x `wow.*` 配置项在 V10 中的去向，哪些配置项有对应项，哪些随它们所配置的东西一起被移除。
---

# 配置项

V10 的配置项也在 `wow.*` 之下，但大多数 9.x 配置项不沿用：V10 不认识的 9.x 配置项不绑定任何东西，服务会拒绝启动，指出这个配置项并指向本页。环境变量只有在 `WOW_` 之后的第一个词是某个 V10 配置项的第一个词时才会被拒绝：V10 没有的分组的变量（如 `WOW_EVENTSOURCING_…`）不受检查，要自己找出来。少数配置项保留名字和含义：`wow.kafka.bootstrap-servers`、`wow.kafka.properties`、`wow.query.sensitivity.display-comparable`（默认值在 9.x 中是 `true`，在 V10 中是 `false`）。把 9.x 服务设置的每个配置项映射到 V10 的对应项，或者把它连同它所配置的东西一起记录为已移除。`wow-migrate` Skill 在改写源码时一并完成这件事。[配置项](../reference/configuration)是从代码生成的 V10 配置项完整列表；[配置服务](../operate/configuration)按任务解释它们。

## 服务与节点 {#the-service-and-its-node}

| 9.x | V10 |
| --- | --- |
| `wow.context-name` | 上下文是代码中的 `@BoundedContext`；服务提供其类路径上的上下文，用 `wow.contexts.include` 和 `exclude` 收窄。服务名是 `wow.service`，默认为 `spring.application.name` |
| `wow.shutdown-timeout`、`wow.shutdown-quiet-period` | `wow.cluster.drain-timeout`，以及 Spring Boot 自己的优雅停机（[Kubernetes](../operate/kubernetes)） |
| `wow.dispatch.*`（`workers`、`max-in-flight`、`throughput`、`spin`） | `wow.executor.*`：节点的 `max-in-flight`，一个聚合的 `lane-capacity` |
| `wow.command.bus.*`、`wow.event.bus.*`、`wow.eventsourcing.state.bus.*`、`local-first` | 已移除：没有总线。订阅读取日志；命令在拥有其聚合分区的节点上运行（`wow.cluster.*`） |
| `wow.command.idempotency.*`（布隆过滤器） | 已移除：带同一个 `Wow-Request-Id` 的重试，由日志本身以它首次的提交回答 |
| `wow.event.ack-on-unrecorded-failure` | 已移除：失败会让聚合停放在失败台账中（`wow.subscription.*`），不会越过它确认任何东西 |

## 存储 {#stores}

| 9.x | V10 |
| --- | --- |
| `wow.eventsourcing.store.storage`、`wow.eventsourcing.snapshot.storage` | `wow.backend`：PostgreSQL 或 MongoDB，默认由应用的 `DataSource` 或 `MongoClient` 选定；`wow.log.store` 和 `wow.snapshot.store` 指明 `wow.stores` 中的存储，每个聚合类型各一个（聚合的 `log.store` 和 `snapshot.store`），聚合的 `query.snapshot.store` 指明它快照的检索副本。9.x 中 `snapshot.storage` 为 `elasticsearch` 的，改为把 Elasticsearch 存储设为类型的 `snapshot.store`，作它唯一的快照存储；命令不能依赖 Elasticsearch 的类型，则快照留在日志所在的数据库，副本放在 Elasticsearch 上（[唯一的存储，还是一份副本](../operate/choosing-storage#only-store-or-copy)） |
| `wow.eventsourcing.storage-routing.*` | `wow.aggregates.[<context>.<aggregate>]` 为聚合的日志和快照指明的存储，例如 `log.store` |
| `wow.eventsourcing.snapshot.strategy`、`version-offset` | `wow.snapshot.*`：快照由内置的 `wow.snapshot` 订阅分批写出（`wow.snapshot.write-batch`）；`maintenance-interval` 与 `rebuild.*` 调整它的维护 |
| `wow.mongo.event-stream-database`、`snapshot-database`、`prepare-database` | `wow.mongo.database`，日志和每个存储共用一个数据库 |
| `wow.mongo.auto-init-schema` | `wow.ddl`（`auto`、`validate`、`none`）用于框架的表、集合、索引和查询索引，以及 Kafka 主题 |
| `wow.mongo.*-batch.*`、`wow.elasticsearch.*-batch.*` | 已移除：日志有自己的批量追加 |
| `wow.prepare.*` | 已移除：预留保存在后端中，在 decide 中获取 |
| `wow.redis.*` | 随 Redis 后端一起移除 |
| `wow.elasticsearch.*`（事件存储） | 作为事件存储已移除；在 V10 中 Elasticsearch 是查询后端 |

## Kafka {#kafka}

| 9.x | V10 |
| --- | --- |
| `wow.kafka.bootstrap-servers` | `wow.kafka.bootstrap-servers`，现在只用于发布的事件流和发往其他上下文的命令 |
| `wow.kafka.properties`、`producer`、`consumer`、`close-timeout` | `wow.kafka.properties`，同一个配置项（[Kafka](../operate/kafka)）；`producer` 和 `consumer` 没有对应项：把它们的设置放进 `wow.kafka.properties`；`close-timeout` 已移除 |
| `wow.kafka.receiver.decode-failure-strategy` | 已移除：订阅无法解码的记录会让它的键所指的聚合停放；键不指向任何聚合时，越过这条记录（`wow.subscription.undecodable.messages` 对它们计数） |
| 按约定命名的 topic | `wow.<context>.commands` 和 `wow.<context>.<aggregate>.state`，按 `wow.kafka.ddl` 的设置创建 |

## HTTP 与查询 {#http-and-queries}

| 9.x | V10 |
| --- | --- |
| `wow.webflux.*`（`global-error`、`batch`、`query.default-list-size`、`state.*`） | 路由用 `wow.http.*`，它们的查询用 `wow.query.budgets.http.*`：`default-list-size`、`max-list-size`、`max-page-size`、`timeout` |
| `wow.webflux.command.request.appender.*` | `wow.http.request-facts`：命令保留的请求头 |
| `wow.query.http.*`（`max-list-size`、`max-page-size`、`max-filter-nodes`、`allow-expensive-operators`……） | `wow.query.budgets.http.*`，名字相同 |
| `wow.query.abac.*`、`wow.query.sensitivity.*` | `wow.query.sensitivity.*`；`wow.query.abac.*` 已移除，启动时拒绝（由访问属性与访问策略取代：[归属与访问](../guide/ownership#write-an-access-policy)） |
| `wow.query.require-authenticated-scope` | 已移除：每个查询都限定在服务从请求解析出的已认证调用方的租户内，没有什么需要再要求的。这个配置项的检查读的是查询路由从不设置的范围，打开时会拒绝每个查内置模型的 HTTP 查询。删掉这个配置项，启动时会拒绝它 |
| `wow.query.require-explicit-entry` | 已移除：每个查询都说明了自己的来源（HTTP 路由说明是 HTTP，进程内代码在进程内运行），没有什么需要再要求的；删掉这个配置项，启动时会拒绝它 |
| `wow.query.schema.*`（`revalidate-interval`、`legacy-declarations`） | 已移除：查询模型来自 Manifest |
| `wow.query.datasets`、`wow.query.clickhouse.*` | `wow.query.dataset.*` 和 `wow.clickhouse.*`（[发布数据集](../guide/datasets)） |
| `wow.openapi.enabled` | `wow.http.openapi.enabled`，springdoc 用 `wow.http.openapi.springdoc.*` |

## 安全、运维与分析 {#security-operations-and-analytics}

| 9.x | V10 |
| --- | --- |
| `wow.cosec.*`、`wow.cosec.abac.*` | `wow.cosec.*`：`mode`、`tenant-level`、`cross-scope`、`authorizer`（[保护部署](../operate/security)），`tenant-level` 和 `cross-scope` 只按 `roles` 指明调用方：早先 V10 预发布版本的 `policies` 键在启动时被拒绝，因为 CoSec 8 不告诉应用主体的策略；`wow.cosec.abac.*` 已移除，查询 ABAC 也已移除（`wow.query.abac.*`，启动时拒绝） |
| `wow.compensation.*`，以及补偿服务自己的配置项 | 每个节点用 `wow.subscription.parked.*`，每个订阅用 `wow.subscriptions.[<context>.<processor.function>].parked.*`；运维路由用 `wow.http.ops.enabled`，webhook 与向运维服务发布用 `wow.ops.webhook.*` 与 `wow.ops.publish.*`（[平台服务](./platform)） |
| `wow.bi.script.*` | 随 BI 同步一起移除：改用 ClickHouse Sink，`wow.clickhouse.sink.*`（[ClickHouse](../operate/clickhouse)） |
| 代码中每个聚合固定的租户 | `wow.aggregates.[<context>.<aggregate>].tenant` |

V10 新增、没有 9.x 对应项的：`wow.log.partitions`（日志建成之后就固定）、`wow.internal.*`（内部端口，默认 9090）、`wow.node.*`、`wow.wait.*`、`wow.tenant.default`、`wow.health.*`、`wow.timers.*` 和 `wow.node.standby`。
