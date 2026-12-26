---
title: 配置项
description: 9.x 与 V10 全部 `wow.*` 配置项的分组对照、未知键启动快速失败规则，以及随旧机制移除的配置项。
---

# 配置项

V10 的配置依然位于 `wow.*` 命名空间下，但随着底层架构重构，绝大多数 9.x 配置项都已更名或移除。请对照下表逐一映射 9.x 服务中设置的所有键（`wow-migrate` Skill 会在改写源码时同步处理）。完整生成的配置清单见[配置项参考](../reference/configuration)，按场景说明见[配置服务](../operate/configuration)。

修改 `application.yml` 前先记住三条规则：

- **未知 `wow.*` 键启动即报错。** YAML 或 properties 中残留任何 V10 不认识的 9.x `wow.*` 配置项，服务都会拒绝启动并点名该键。
- **手动排查 `WOW_*` 环境变量。** 环境变量仅在 `WOW_` 后的首个词命中 V10 顶层分组时才会被拦截；像 `WOW_EVENTSOURCING_*` 这类 V10 不存在的分组会被静默忽略，务必自行清理部署清单和 Helm values。
- **原样沿用的键。** `wow.kafka.bootstrap-servers`、`wow.kafka.properties` 与 `wow.query.sensitivity.display-comparable`（默认值在 9.x 中为 `true`，在 V10 中为 `false`；如需保留 9.x 行为请显式设为 `true`）名称与含义均保持不变。

## 服务与节点 {#the-service-and-its-node}

| 9.x | V10 |
| --- | --- |
| `wow.context-name` | 上下文由代码中的 `@BoundedContext` 声明；服务自动托管类路径上的上下文（可用 `wow.contexts.include` / `exclude` 收窄）。服务名改用 `wow.service`（默认取 `spring.application.name`）。 |
| `wow.shutdown-timeout`、`wow.shutdown-quiet-period` | 改用 `wow.cluster.drain-timeout`，配合 Spring Boot 原生优雅停机（[Kubernetes](../operate/kubernetes)）。 |
| `wow.dispatch.*`（`workers`、`max-in-flight`、`throughput`、`spin`） | 改用 `wow.executor.*`：节点级并发上限 `max-in-flight`，单聚合车道容量 `lane-capacity`。 |
| `wow.command.bus.*`、`wow.event.bus.*`、`wow.eventsourcing.state.bus.*`、`local-first` | 已移除：V10 不再使用事件/命令总线。订阅直接读取日志，命令路由至分区属主执行（`wow.cluster.*`）。 |
| `wow.command.idempotency.*`（布隆过滤器） | 已移除：相同 `Wow-Request-Id` 的重复请求直接由事件日志中的首次提交回答。 |
| `wow.event.ack-on-unrecorded-failure` | 已移除：失败会直接将聚合停放在失败台账中（`wow.subscription.*`），绝不会越过失败确认消息。 |

## 存储 {#stores}

| 9.x | V10 |
| --- | --- |
| `wow.eventsourcing.store.storage`、`wow.eventsourcing.snapshot.storage` | 改用 `wow.backend`（PostgreSQL 或 MongoDB，默认根据应用的 `DataSource` 或 `MongoClient` 自动选定）。通过 `wow.log.store` 与 `wow.snapshot.store` 引用 `wow.stores` 中的命名存储（也可按聚合指定 `log.store`、`snapshot.store` 以及查询副本 `query.snapshot.store`）。9.x 的 `snapshot.storage: elasticsearch` 可迁为 Elasticsearch 唯一快照存储（`snapshot.store`），或由数据库保存主快照、Elasticsearch 保存查询副本（[唯一的存储，还是一份副本](../operate/choosing-storage#only-store-or-copy)）。 |
| `wow.eventsourcing.storage-routing.*` | 在 `wow.aggregates.[<context>.<aggregate>]` 下为指定聚合配置命名存储（如 `log.store`、`snapshot.store`）。 |
| `wow.eventsourcing.snapshot.strategy`、`version-offset` | 改用 `wow.snapshot.*`：内置 `wow.snapshot` 订阅按批写入快照（`wow.snapshot.write-batch`），维护节奏由 `maintenance-interval` 和 `rebuild.*` 控制。 |
| `wow.mongo.event-stream-database`、`snapshot-database`、`prepare-database` | 合并为单一 `wow.mongo.database`，事件日志与各类存储共用同一库。 |
| `wow.mongo.auto-init-schema` | 统一为 `wow.ddl`（`auto`、`validate`、`none`），覆盖表、集合、索引、查询索引与 Kafka 主题。 |
| `wow.mongo.*-batch.*`、`wow.elasticsearch.*-batch.*` | 已移除：事件日志内部自动管理批量追加。 |
| `wow.prepare.*` | 已移除：预留键存于日志后端旁，在决定函数中申请。 |
| `wow.redis.*` | 随 Redis 后端一并移除。 |
| `wow.elasticsearch.*`（事件存储） | 已移除事件存储角色；Elasticsearch 在 V10 中仅作查询/快照后端。 |

## Kafka {#kafka}

| 9.x | V10 |
| --- | --- |
| `wow.kafka.bootstrap-servers` | 保持 `wow.kafka.bootstrap-servers`，现仅用于发布事件流和跨上下文命令。 |
| `wow.kafka.properties`、`producer`、`consumer`、`close-timeout` | 合并至 `wow.kafka.properties`（[Kafka](../operate/kafka)）。取消独立的 `producer` / `consumer` 子块，将其配置项直接并入 `wow.kafka.properties`；`close-timeout` 已移除。 |
| `wow.kafka.receiver.decode-failure-strategy` | 已移除：无法解码的记录会停放其键指向的聚合；键不指向聚合时直接越过（计入 `wow.subscription.undecodable.messages`）。 |
| 按约定命名的主题 | 统一为 `wow.<context>.commands` 与 `wow.<context>.<aggregate>.state`，由 `wow.kafka.ddl` 控制创建行为。 |

## HTTP 与查询 {#http-and-queries}

| 9.x | V10 |
| --- | --- |
| `wow.webflux.*`（`global-error`、`batch`、`query.default-list-size`、`state.*`） | 路由配置迁至 `wow.http.*`，HTTP 查询预算迁至 `wow.query.budgets.http.*`（`default-list-size`、`max-list-size`、`max-page-size`、`timeout`）。 |
| `wow.webflux.command.request.appender.*` | 改用 `wow.http.request-facts` 指定需保留为命令请求事实的 HTTP 请求头。 |
| `wow.query.http.*`（`max-list-size`、`max-page-size`、`max-filter-nodes`、`allow-expensive-operators` 等） | 迁至 `wow.query.budgets.http.*`，子键名称保持一致。 |
| `wow.query.abac.*`、`wow.query.sensitivity.*` | 保留 `wow.query.sensitivity.*`。`wow.query.abac.*` 已移除并在启动时拒绝，由访问属性与访问策略取代（[归属与访问](../guide/ownership#write-an-access-policy)）。 |
| `wow.query.require-authenticated-scope` | 已移除并在启动时拒绝：所有查询已强制限定在已认证调用方的租户内（旧版本开启此项时反而会误拒内置 HTTP 查询）。 |
| `wow.query.require-explicit-entry` | 已移除并在启动时拒绝：每个查询已自动携带来源入口（HTTP 或进程内）。 |
| `wow.query.schema.*`（`revalidate-interval`、`legacy-declarations`） | 已移除：查询模型直接来自 Manifest。 |
| `wow.query.datasets`、`wow.query.clickhouse.*` | 改用 `wow.query.dataset.*` 与 `wow.clickhouse.*`（[发布数据集](../guide/datasets)）。 |
| `wow.openapi.enabled` | 改用 `wow.http.openapi.enabled`，springdoc 配置位于 `wow.http.openapi.springdoc.*`。 |

## 安全、运维与分析 {#security-operations-and-analytics}

| 9.x | V10 |
| --- | --- |
| `wow.cosec.*`、`wow.cosec.abac.*` | 改用 `wow.cosec.*`（`mode`、`tenant-level`、`cross-scope`、`authorizer` —— 见[保护部署](../operate/security)）。`tenant-level` 与 `cross-scope` 仅按 `roles` 匹配：早期预发布版的 `policies` 键会在启动时被拒绝（CoSec 8 不向应用暴露主体策略）。自定义 `CallerResolver` 必须为可访问整个租户的调用方在 `Caller.of` 上显式传入 `tenantLevel = true`（省略所有者不再代表租户级）。`wow.cosec.abac.*` 与 `wow.query.abac.*` 均已移除并在启动时拒绝。 |
| `wow.compensation.*` 及补偿服务配置 | 节点默认配置用 `wow.subscription.parked.*`，按订阅覆写用 `wow.subscriptions.[<context>.<processor.function>].parked.*`；运维路由用 `wow.http.ops.enabled`，Webhook 与向 ops 服务发布用 `wow.ops.webhook.*` 和 `wow.ops.publish.*`（[平台服务](./platform)）。 |
| `wow.bi.script.*` | 随 BI 同步脚本一并移除：改用 ClickHouse Sink（`wow.clickhouse.sink.*`，见[ClickHouse](../operate/clickhouse)）。 |
| 代码中的聚合固定租户 | 改用 `wow.aggregates.[<context>.<aggregate>].tenant`。 |

**V10 新增（无 9.x 对应项）：** `wow.log.partitions`（日志建好后不可变更）、`wow.internal.*`（集群内部端口，默认 `9090`）、`wow.node.*`、`wow.wait.*`、`wow.tenant.default`、`wow.health.*`、`wow.timers.*` 与 `wow.node.standby`。

**数据集订阅：** `wow.query.dataset.catalog.*` 与 `wow.query.dataset.precedence` 属于 `wow-analytics-catalog-client`，不属于宿主。订阅[分析目录](../data/datasets)的服务要加上 `implementation("me.ahoo.wow:wow-analytics-catalog-client")`；不加时这些键是未知键，节点拒绝启动。订阅的健康状态是 Actuator 组件 `wowDatasetCatalog`（10.0 的候选版本把它报为 `wow` 下的 `datasetCatalog`：读它的看板与告警要跟着改）。

**数据集发布流（从 10.0 候选版本升级）：** 目录的 `GET /analytics-catalog/publications` 现在是一条服务路由（`@ServiceRoute`），列在它的 Manifest 与 OpenAPI 文档里。对订阅方的变化：

- 由 CoSec 在目录服务内裁决时（`cosec.pipeline.mode: enforce`），动作是资源 `route/publications` 上的 `analytics-catalog:publications`，不再是该路径上的 `http:GET`；开启 `wow.cosec.authorizer.enabled: true` 后，`CoSecServiceRouteAuthorizer` 也按它裁决。升级目录之前，先为订阅方的身份加一条允许它的策略；没有时订阅方得到 `403`，继续用上次加载的发布提供查询。
- 在 CoSec 网关之后，策略仍写该路径上的 `http:GET`。
- 两种情形都要持有 `(platform)` 中目录四角色之一，与之前相同。
- 未知、重复、空白（含 `contexts` 或 `tags` 中的空项）或读不出的查询参数返回 `400 wow.route.malformed`；候选版本曾把空白文本参数当作未传，并对读不出的参数返回 `wow.request.malformed`。
