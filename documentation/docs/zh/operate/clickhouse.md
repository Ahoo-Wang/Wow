---
title: ClickHouse
description: 用数仓 Sink 把每个聚合的提交写入 ClickHouse，它保存的表与列及其 DDL、集群的建表方式、去重与保留、wow_catalog，以及从中提供数据集。
outline: deep
---

# ClickHouse

ClickHouse 是 Wow 内置的分析数仓——**无需外部 CDC 连接器或手写 ETL 脚本**。数仓 Sink 直接从事件日志流式写入每个已发布聚合的提交（GCP C3 实测在 **8,000/s** 下保持 **0 积压**，压缩后约 41 B/行），自动衍生扁平当前状态表与事件明细表，并将 schema、访问策略与敏感字段元数据写入 `wow_catalog`，支撑跨服务受治理数据集查询。日志始终是唯一事实来源，数仓随时可清空并在线重建。本页说明接入配置、DDL、集群部署、去重与数据集服务。

## 连接服务 {#connect-a-service}

服务器须为 ClickHouse 25.3 或更新版本（Wow 针对 ClickHouse 25.3 测试）。从 25.3 起，服务器会把数据集的租户条件带进它所连接的每个合并（`FINAL`）来源，租户的查询只读该来源中这个租户的行；更旧的服务器每次查询都会读整个来源，Wow 首次使用时探测一次服务端版本，低于 25.3 时记录一条告警（不拒绝启动；见[最低支持环境](./upgrades#minimum-supported-environment)）。

把 `wow-clickhouse` 放到类路径上，设置 `wow.clickhouse.endpoint`（服务器的 HTTP 端点），并用 `wow.clickhouse.sink.enabled: true` 开启 Sink。把每个事件写入数据仓库是服务主动选择承担的开销，所以在该设置开启之前 Sink 一直关闭；端点和客户端都不会开启它。eShop 的 ordering 服务在它的 `clickhouse` profile 中两者都做了：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#clickhouse -->

```yaml
spring:
  config:
    activate:
      on-profile: clickhouse
wow:
  clickhouse:
    # The order stream is written to ClickHouse by the Sink (eshop_ordering__order__state_flat, ...), and the sales
    # dataset, META-INF/wow/dataset/eshop-ordering.sales.json, is queried there: /wow/dataset/eshop-ordering/sales/query.
    endpoint: http://localhost:8123
    sink:
      enabled: true
```

`wow.clickhouse.username`（`default`）和 `password` 用于登录，`wow.clickhouse.database`（`default`）存放这些表。Sink 写入 Manifest 发布的每个聚合。只要有客户端，数据集就会提供服务，除非设置 `wow.clickhouse.dataset.enabled: false`。

Wow 构建的每个客户端都用 `wow.clickhouse.operation-timeout`（默认 30 秒，与其他存储的操作超时一致；零、负值或超过 `Int.MAX_VALUE` 毫秒会拒绝启动并指出该配置键）设置 TCP 连接、连接池借用与套接字读写超时（`connection_timeout`、`connection_request_timeout` 与 `socket_timeout`）。否则 client-v2 默认 `socket_timeout` 为 `0`（无上限），停止应答的 ClickHouse 会让 Sink 写入和数据集查询超过自身超时仍一直阻塞。客户端同时用 `wow.clickhouse.keep-alive-timeout`（`http_keep_alive_timeout`，默认 5 秒，低于 ClickHouse 服务端默认的 10 秒 `keep_alive_timeout`）限制空闲 HTTP 连接的复用时长，并用 `wow.clickhouse.connection-ttl`（`connection_ttl`，默认 1 分钟）限制连接池中单条连接的总存活时长，使空闲连接在服务端断开前先在本地过期，避免命中失效长连接而触发重试与端点隔离窗口。带有预算的数据集查询还会按 `max_execution_time` 再加 1 秒设置单次请求的网络超时，使存活的服务器先返回 `TIMEOUT_EXCEEDED`，而静默的服务器在接近查询预算时即失败，而不必等到 `operation-timeout`。

Sink 和数据集按同一条规则取得客户端：上下文中有 ClickHouse `Client` bean 时复用它，两者都不关闭它；否则各自用这些设置打开一个客户端，并随节点关闭。当类路径上有 `wow-clickhouse` 且设置了 `wow.clickhouse.endpoint`、应用又未自行声明 `Client` bean 时，Spring Boot 宿主会通过 `ClickHouseClients.of` 自动装配一个共享的 `Client` bean（`wowClickHouseClient`，随上下文关闭），使 Sink 和数据集自动共用同一个客户端。开启了 Sink 却既没有 `Client` bean 也没有端点时，启动失败，并指出这两种方式。若应用直接用 `Client.Builder()` 声明自己的 `Client` bean，必须自行设置 `setSocketTimeout`、`setConnectTimeout`、`setConnectionRequestTimeout`、`setKeepAliveTimeout` 与 `setConnectionTTL`（或通过 `ClickHouseClients.of(settings)` 构建，它会按 `wow.clickhouse.*` 一并设置），应用自己的 bean 会优先生效。分析目录服务就是以这种方式声明共享客户端的；仅有 `Client` bean 不会开启 Sink：

<!-- sample: platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/AnalyticsCatalogConfiguration.kt#shared-client -->

```kotlin
@Bean(destroyMethod = "close")
@OptIn(WowSpi::class)
@ConditionalOnProperty(prefix = ClickHouseClients.PREFIX, name = ["endpoint"])
fun analyticsCatalogClickHouseClient(environment: Environment): Client {
    val settings = Binder.get(environment)
        .bind(ClickHouseClients.PREFIX, Bindable.mapOf(String::class.java, String::class.java))
        .orElse(emptyMap())
        .orEmpty()
    return ClickHouseClients.of(settings)
}
```

## 表 {#the-tables}

每个聚合类型一组，以它的上下文、聚合和表命名，像每个存储的名字一样用 `__` 连接（`eshop_ordering__order__state`）：

| 表 | 保存 |
| --- | --- |
| `<ctx>__<agg>__state_events` | Sink 插入的基表：每次提交一行，带着它的事件和提交之后的状态。按提交的月份分区，按租户、聚合和版本排序 |
| `<ctx>__<agg>__state` | 每个聚合的当前状态，由物化视图从基表填充：基表的列，但没有事件与 headers，它们由历史保留；以及 ClickHouse 由它们计算的访问列与展平列 |
| `<ctx>__<agg>__events` | 每个事件一行，由物化视图填充 |
| `<ctx>__<agg>__state_flat` | 当前状态的一个视图，带它的展平列：状态的每个顶层标量都是一个有类型的列，供分析工具使用 |

`wow.aggregates.[<context>.<aggregate>].sinks.clickhouse.history.enabled: false` 只保留当前状态：Sink 随后直接写 `_state`，也就没有 `_state_events` 和 `_events`。若 Sink 已保存大于 0 的检查点后再重新开启 `history.enabled`，必须调高 `sink.generation`（否则 Sink 拒绝在该代创建缺失的历史表和物化视图，该聚合的所有数据集都会应答 `409` `wow.query.dataset-unavailable`；在已有表上关闭再开启无法自动区分，同样须调高 `sink.generation`）。在不运行 Sink 的纯查询节点上，若未设置 `history.enabled`，仅缺失 `_state_events` 或 `_state_mv` 其一仍会应答 `409`，两者同时不存在才视为 `history.enabled: false`；仅当需要同时捕获两个历史对象一起被删除时才须在查询节点显式设置 `history.enabled: true`，或在之后关闭历史并手工删掉其一时设为 `false`。`...history.ttl` 则让历史保留一段时间，而不是永久保留；它是一个时长，读法与每个存储选项相同：`7d`、`168h` 或 `P7D`。表已存在之后再设置、修改或取消它，下一次 `auto` 启动会应用它：`ALTER TABLE <db>.<table> MODIFY TTL …`（ClickHouse 随后以 mutation 把它应用到已存的行）或 `REMOVE TTL`；在此之前 `validate` 拒绝这些表，并给出这些语句。

这些表按写入时的样子保存每个状态和事件，其中的 [`@Sensitive`](../guide/queries#where-masking-stops) 值没有脱敏：经 Wow 的读取在返回时脱敏（数据集按[持有状态受保护值](../guide/datasets#protection)的列，以及其声明里标为 `sensitive` 的字段），但直接查询这些表的人读到的是原始值。数据库的授权就是边界。

## 列与 DDL {#the-columns-and-the-ddl}

`wow.clickhouse.ddl: auto`（默认）时，Sink 在第一次写入之前运行下面这些语句。它们是 `shop` 上下文的 `order` 聚合在 `default` 数据库中的表，历史不设 TTL。一个测试把这个文件与 Sink 实际运行的语句比对，所以本页不会与代码走样：

<!-- sample: backends/clickhouse/src/test/resources/sink/shop_order.sql -->

```sql
CREATE TABLE IF NOT EXISTS `default`.`wow_catalog`
(
    `format` UInt32,
    `database` String,
    `table` String,
    `table_uuid` UUID,
    `role` LowCardinality(String),
    `service` String,
    `context` String,
    `aggregate` String,
    `ownership` LowCardinality(String),
    `tenant_column` String,
    `owner_column` String,
    `space_column` String,
    `sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)),
    `references` Array(Tuple(path String, context String, aggregate String)),
    `event_revisions` Map(String, UInt32),
    `fingerprint` String,
    `columns_hash` String,
    `columns` Array(Tuple(name String, type String)),
    `access` LowCardinality(String),
    `declared_paths` Array(String),
    `access_attributes` Array(Tuple(name String, type String, multiple Bool)),
    `access_policy_mode` LowCardinality(String),
    `access_policy_digest` String,
    `access_policy_rule` String,
    `path_types` String,
    `written_at` DateTime64(3, 'UTC') DEFAULT now64(3),
    `writer` String MATERIALIZED currentUser(),
    CONSTRAINT writer_is_the_account CHECK writer = currentUser()
)
ENGINE = ReplacingMergeTree(written_at)
ORDER BY (`database`, `table`, fingerprint, writer);

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state_events`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `headers` Map(String, String) CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `events` Array(Tuple(name LowCardinality(String), revision UInt32, body String, index UInt32)) CODEC(ZSTD(1)),
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1))
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1)),
    `replacing_order` UInt128 MATERIALIZED bitOr(bitShiftLeft(toUInt128(version), 64), bitOr(bitShiftLeft(toUInt128(access_as_of), 32), toUInt128(access_as_of_epoch))) COMMENT 'wow:566a5e8e0c7317c8',
    `access_owner` Nullable(String) MATERIALIZED JSONExtract(access, 'owner', 'Nullable(String)') COMMENT 'wow:cb2ca92a12a84185',
    `access_space` Nullable(String) MATERIALIZED JSONExtract(access, 'space', 'Nullable(String)') COMMENT 'wow:d04ee76ae254029d',
    `status` String MATERIALIZED JSONExtractString(state, 'status') COMMENT 'wow:7770d215250c3cc1',
    `note` Nullable(String) MATERIALIZED JSONExtract(state, 'note', 'Nullable(String)') COMMENT 'wow:8e528fd6dd433f30',
    `quantity` Int64 MATERIALIZED JSONExtract(state, 'quantity', 'Int64') COMMENT 'wow:de224aeb8bf7629c',
    `total` Decimal(76, 38) MATERIALIZED toDecimal256OrZero(state_numbers['total'], 38) COMMENT 'wow:4911008890d2a307',
    `price` Decimal(76, 38) MATERIALIZED toDecimal256OrZero(state_numbers['price'], 38) COMMENT 'wow:a1b2e1adf56199e7',
    `discount` Nullable(Decimal(76, 38)) MATERIALIZED toDecimal256OrNull(state_numbers['discount'], 38) COMMENT 'wow:a539c666b4fa2204',
    `rate` Float64 MATERIALIZED JSONExtract(state, 'rate', 'Float64') COMMENT 'wow:7bd9491e8e41a742',
    `paid` Bool MATERIALIZED JSONExtract(state, 'paid', 'Bool') COMMENT 'wow:9239a7d46de01f6e',
    `state_version` Int64 MATERIALIZED JSONExtract(state, 'version', 'Int64') COMMENT 'wow:4e0c748d3474d842'
)
ENGINE = ReplacingMergeTree(replacing_order)
ORDER BY (tenant_id, aggregate_id)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__events`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `event_index` UInt32,
    `event_name` LowCardinality(String),
    `event_revision` UInt32,
    `body` String CODEC(ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1))
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version, event_index)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__state_mv` TO `default`.`shop__order__state` AS
(SELECT id, tenant_id, aggregate_id, version, command_id, request_id, command_type, commit_time, owner_id, space_id, deleted, access, correlation_id, causation_id, operator_id, operator_tenant_id, operator_acted_elsewhere, state, schema_fingerprint, state_numbers, access_as_of, access_as_of_epoch
FROM `default`.`shop__order__state_events`)
COMMENT 'wow-sink-format:1';

CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__events_mv` TO `default`.`shop__order__events` AS
(SELECT id, tenant_id, aggregate_id, version, toUInt32(event.index + 1) AS event_index, event.name AS event_name, event.revision AS event_revision, event.body AS body, command_id, request_id, command_type, commit_time, owner_id, space_id, correlation_id, causation_id
FROM `default`.`shop__order__state_events`
ARRAY JOIN events AS event)
COMMENT 'wow-sink-format:1';

CREATE OR REPLACE VIEW `default`.`shop__order__state_flat` AS
SELECT `id`, `tenant_id`, `aggregate_id`, `version`, `commit_time`, `owner_id`, `space_id`, `deleted`, `access`, `access_owner`, `access_space`, `status`, `note`, `quantity`, `total`, `price`, `discount`, `rate`, `paid`, `state_version`
FROM `default`.`shop__order__state` FINAL
COMMENT 'wow-sink-format:1 wow-sink-flat:8d639ecb9904295c';
```

排序键就是一行的身份：键与先前某行相同的行，在 ClickHouse 合并时替换它。

| 表 | 引擎 | 分区 | 排序键 |
| --- | --- | --- | --- |
| `_state_events` | `ReplacingMergeTree` | `commit_time` 所在的月 | `(tenant_id, aggregate_id, version)` |
| `_state` | `ReplacingMergeTree(replacing_order)`：同一个键保留版本最高的行，同一版本的行中保留访问属性最新的 | 无 | `(tenant_id, aggregate_id)` |
| `_events` | `ReplacingMergeTree` | `commit_time` 所在的月 | `(tenant_id, aggregate_id, version, event_index)` |
| `wow_catalog` | `ReplacingMergeTree(written_at)` | 无 | `(database, table, fingerprint, writer)` |

导入的历史保留它原来的提交时间，所以它的提交落在各自发生的月份里，Sink 的一次插入可能跨越其中许多个月：它的插入设置 `max_partitions_per_insert_block = 0`，所以一批数据永远不会因为涉及的月份数量而被拒绝。

聚合的每张表都带 `SETTINGS non_replicated_deduplication_window = N`，N 即 `wow.clickhouse.sink.deduplication-window`。`...history.ttl` 会给 `_state_events` 和 `_events` 加上 `TTL toDateTime(commit_time) + toIntervalSecond(<秒数>)`。不保留历史时只有 `_state` 和 `_state_flat`。

**`_state_events` 与 `_state`**，每次提交一行；`_state` 有除 `headers` 与 `events` 之外的每一列：

| 列 | 保存 |
| --- | --- |
| `id` | 提交的 id，`<聚合引用>@<版本>` |
| `tenant_id`、`aggregate_id` | 聚合的租户和 id；它的上下文和名称是表名的一部分 |
| `version` | 提交之后聚合的版本 |
| `command_id`、`request_id`、`command_type` | 产生这次提交的命令：它的 id、幂等键和类型 |
| `commit_time` | 提交的时间，UTC，精确到毫秒 |
| `owner_id`、`space_id` | 提交之后聚合的作用域，没有则为空 |
| `deleted`、`access` | 聚合是否已删除，以及提交时的访问属性（JSON 文本，含内置的 `owner` 与 `space`）：在 `_state_events` 中只作信息；`_state` 下文的访问列由它计算 |
| `correlation_id`、`causation_id` | 根命令的 id 和直接原因；调用方直接发出的命令则为空 |
| `headers` | 命令携带的请求事实，默认不含 `remote_ip` 与 `user_agent`（审计需要时设置 `wow.clickhouse.sink.include-client-facts: true` 保留）；仅 `_state_events` 有 |
| `operator_id`、`operator_tenant_id`、`operator_acted_elsewhere` | 谁提交的；没有时为空和 false |
| `events` | 这次提交的事件，每个是 `(name, revision, body, index)`：body 即事件的数据，为 JSON 文本；index 是事件在提交中的存储位置，从 0 开始；仅 `_state_events` 有 |
| `state`、`schema_fingerprint` | 提交之后的状态（JSON 文本）和这段 JSON 的形状的指纹，指纹还会写明计算状态时略过的字段（[线上协议](../reference/protocols#snapshot)）；发布事件但不带状态的聚合（`publishState = false`）也有，因为数仓是服务自己的。大的状态每次提交都在 `_state_events` 占一份空间：`history.ttl` 让它只留一段时间，`history.enabled: false` 只留当前状态。它也占堆，每个等待插入的提交一份（[Sink 多久插入一次](#how-often-the-sink-inserts)） |
| `state_numbers` | 状态每个顶层数字的原文，`_state_flat` 从中读取精确的数 |
| `access_as_of` | 访问属性所属的聚合版本；没有访问属性的行为 0 |
| `access_as_of_epoch` | 访问属性所属的遍历纪元；没有遍历声明写入时为 0 |

**`_events`**，每个事件一行：`event_index`（事件在它所属提交中的存储位置，从 1 开始，即 `events` 中的 `index` 加 1；同一提交中靠前的事件日后退役，它也不变）、`event_name`、`event_revision` 和 `body`（事件的数据），以及这次提交的 `id`、`tenant_id`、`aggregate_id`、`version`、`command_id`、`request_id`、`command_type`、`commit_time`、`owner_id`、`space_id`、`correlation_id` 和 `causation_id`。

**`_state` 的计算列。** 在存储列之后，`_state` 还有 ClickHouse 在插入一行时由它们计算的列（`MATERIALIZED`）：任何插入都不设置它们，`SELECT *` 也不包含它们，所以要按名字读。每一列的注释记着它的类型与表达式的指纹（`wow:<指纹>`）。它们是：

- **`replacing_order`**，由 `version`、`access_as_of` 和 `access_as_of_epoch` 计算的 `UInt128`：ClickHouse 合并时保留一个聚合的哪一行。先取最新的提交；同一提交的多行中，取访问属性所属版本最新的；再相同时，取遍历纪元更高的（遍历纪元从 1 开始，高于无声明提交的 0）；三者都相同时，取后插入的。所以无论插入以什么顺序到达，较早版本或较早遍历纪元的属性都不会替换更新的属性。
- **每个访问属性一列**，`access_<name>`，从 `access` 读取：先是内置的 `owner` 与 `space`，`Nullable(String)`，再是聚合声明的每一个，按属性的类型是 `Nullable(String)`、`Nullable(Int64)` 或 `Nullable(Bool)`，多值属性是 `Array(String)`、`Array(Int64)` 或 `Array(Bool)`。没有该属性的行是 `NULL` 或空数组。声明的属性不会叫 `owner` 或 `space`，所以不会有两列同名。绑定到该聚合的数据集按这些列读取其访问策略的限制（[数据集](../guide/datasets)）。
- **状态 schema 的每个顶层标量属性一列展平列**，顺序与 schema 相同，从 `state` 读取（精确的数从 `state_numbers` 读取），列名与类型见下文。

**`_state_flat`** 是 `_state FINAL` 的视图：`id`、`tenant_id`、`aggregate_id`、`version`、`commit_time`、`owner_id`、`space_id`、`deleted` 和 `access`，随后是展平列：

| 属性 | 它的列 |
| --- | --- |
| `string`、枚举 | `String` |
| `format` 为 `int32` 或 `int64` 的 `integer`：`Int`、`Long` | `Int64` |
| 其他 `integer`：`BigInteger`、`ULong` | `Int256` |
| `format` 为 `decimal` 的 `number`：`BigDecimal` | `Decimal(76, 38)` |
| 其他 `number` | `Float64` |
| `boolean` | `Bool` |

允许 `null` 的属性是 `Nullable`。在其他列中，状态 JSON 里没有的属性读作该类型的空值（`''`、`0`、`false`）；例如展开成员为 `null` 时，Jackson 不写出它的任何属性。列取决于属性的类型，与 schema 的写法无关：就地写出的类型、指向共享定义的 `$ref`（例如模块里用到两次的枚举）、可空的引用，以及展开成员（`@JsonUnwrapped`）的属性，得到的列都相同。对象、数组和有多种类型的值不生成列；联合（`anyOf` 或 `oneOf` 中除 `null` 外不止一个 schema）也不生成列，即使其中每个 schema 的类型都相同；用 ClickHouse 的 JSON 函数从 `state` 读取。

**精确的数要么每一位都存下，要么这次提交不写入。** `@QueryDecimal`、`@QueryMoney` 声明的小数位数只管显示，不决定列。ClickHouse 遇到它装不下的数什么也不说，所以由 Sink 自己找出来，在发送任何内容之前就拒绝这次提交：

- **整数部分超过 29 位，或小数部分超过 38 位的 `BigDecimal`。** 它的列会切掉多出的位数，或者读成 0；整数部分到 38 位虽然装得下，求和却会绕回：29 位时，2^32 个数的和仍装得下。类型为 `Number` 的属性用同样的列；它装着双精度的 `NaN` 或无穷大时，列会读成 0，所以也拒绝。
- **小于 -2^63 或不小于 2^64、写出来不带小数和指数的整数，以及超出双精度范围的数**，不论在状态的哪一层。文本里有这样一个数，ClickHouse 的 JSON 函数就什么也读不出来，从 `state` 读取的列都会是空的。所以 `BigInteger` 只有在这个范围内才进得了数仓。

订阅立即停放这一个聚合，其他聚合照常进行。停放条目的原因写明是哪个属性：`state property '<property>' has a number clickhouse does not hold`，节点的日志还写明是哪次提交。请在领域计算这个值的地方舍入，或者把它存成 `String`，再跳过停放的条目（[ops 服务与控制台](./ops-console)）：重试遇到的仍是同一次提交。此后数仓里缺少这个条目拦下的那些提交，在该聚合下一次提交之前，看到的是它们之前的状态。

**自己写 SQL 时，先转换小数再计算。** ClickHouse 不检查 256 位小数的运算：两个 `Decimal(76, 38)` 的积或商超出它们的位数，得到的是另一个数，而且不报错（`10.5 * 2` 得 `-2.158…`）。请写 `multiplyDecimal(a, b)`、`divideDecimal(a, b)`，或者把两边都转换到需要的位数，如 `toDecimal128(total, 4)`。比较时用小数，`total = toDecimal256('0.1', 38)`：`total = 0.1` 比较的是双精度值，结果为假。求和、最小值、最大值、加减，以及与整数的积，只要结果的整数部分不超过 38 位，都是精确的。数据集的查询和分析目录的表达式不必这样做：它们用离每个值最近的双精度值计算。

**列名**就是属性名。属性名属于 Wow，或者去掉开头的 `state_` 之后属于 Wow 时，加前缀 `state_`：

- `_state` 在展平列之外已有的列名：上面列出的各列，以及 `replacing_order`；
- 以 `access_` 开头的名字，访问属性的列就是这样命名的；
- 以 `wow_` 开头的名字，Wow 以后的版本给 `_state` 增加的列都这样命名。

所以 `version` 的列是 `state_version`（见示例），`state_version` 的列是 `state_state_version`，`access_region` 的列是 `state_access_region`，而 `state_note` 保持原名。此外没有别的因素影响列名：新增属性或访问属性不会让任何列改名。

## 投递一次，读取一次 {#delivered-once-read-once}

Sink 是一个订阅，所以一次提交可能不止一次到达它：重试、重放、交接。有两个机制让数仓保持精确：

- 每张表记住它最近的 `wow.clickhouse.sink.deduplication-window`（1,000）个插入块，所以重试的插入会被丢弃，视图的表也一样。
- 超出这个窗口时，历史表是以聚合、版本和事件为键的 `ReplacingMergeTree`：重放的行会在合并中去掉，用 `FINAL` 读取时每次提交、每个事件都只计一次。

## Sink 多久插入一次 {#how-often-the-sink-inserts}

每次插入都会在它到达的每张表中、在它的提交涉及的每个月份里生成一个 part：基表 `_state_events`，以及两个视图写入的 `_state` 与 `_events`（不保留历史时只有 `_state` 一个 part）。ClickHouse 随后合并这些 part，所以它的开销取决于接收多少次插入，而不是这些插入携带多少行。

- **每个节点上每个聚合类型一次只有一个插入**，携带所有聚合一同等待的提交，每个聚合的按版本顺序，最多 `wow.clickhouse.sink.batch-size`（1,000）条，且单次插入的 `JSONEachRow` 载荷不超过 `wow.clickhouse.sink.max-batch-bytes`（16 MiB）。宽状态会按字节上限提前刷写：单条写入直接流式写出到 ClickHouse，多条批写入将每行编码一次写入按聚合类型不超过 `max-batch-bytes` 的分块缓冲区；单条超过 `max-batch-bytes` 的记录会先刷出已缓冲的行，再单独插入。
- **负载下每个 `wow.clickhouse.sink.insert-interval`（`PT1S`）最多插入一次**：一次插入不早于上一次开始之后这么久开始，除非已有满批在等待，或等待的提交已使该 Sink 的内存（见下）放不下下一个；其间到达的提交并入这次插入。一个提交到达 ClickHouse 的时间，最多比不限速时晚一个间隔。空闲的 Sink 立即插入；积压的提交以满批，或占满这份内存的批写入，按全速清空。
- **因此负载下的上限**是节点数 × Sink 写入的聚合类型数 ÷ 间隔：三个节点写一个聚合类型，每秒最多插入三次，每秒九个 part。前提是一个节点在一个间隔内收到的某个聚合类型的提交少于 `batch-size`，并且放得进该 Sink 的内存份额：最大堆 ÷ 10 ÷ 节点的 Sink 数，其中一个提交约占 1 KiB，外加其状态与事件的 JSON 每个字符 2 字节。以 chart 默认的 768 MiB 堆、20 个 Sink 为例，一个份额是 3.8 MiB，约合 170 个状态为 10,000 个字符的提交：每秒收到 1,000 个这种提交的节点，每秒约插入六次。加大堆或增加节点能让它回到上限之内；调长间隔不能。
- **等待插入的提交连同状态留在堆中**，所以限定的不只是条数，还有它们占用的内存。一个节点的各个 Sink 平均分摊最大堆的十分之一（[Wow 推导的值](./configuration#what-wow-derives)），每个 Sink 的份额涵盖节点运行的所有分区，也包括被搁置聚合的重试。份额用完后，Sink 要等有插入返回才读取下一个状态：提交按原有顺序等待，不会因此有尝试失败或超时。一个提交占用的内存按其 JSON 的长度估算；插入本身的缓冲由 `max-batch-bytes` 限定，不计在内。
- **份额可能被短暂超出。** 状态有多大，读出来才知道，所以 Sink 按最近读到的大小为每个状态预留内存，至少是份额的十六分之一。大状态最先到来，或跟在小状态之后到来时，在知道其大小之前，可能同时读出至多 16 个；此后只读放得下的那些。比整个份额还大的提交照样写入，知道其大小之后一次只读一个。
- **状态很大时，堆越大，每次插入就越大**，因为一个份额只放得下几个这样的状态：请按此[确定堆的大小](./kubernetes#memory)。条数同样有上限：每个聚合类型的 Sink 在每个分区中至多持有 `wow.subscription.max-in-flight`（1,024）个提交，重试还可能再持有同样多。先到哪个上限取决于份额：三个节点中的一个运行 21 个分区，状态再小，也要份额超过 21 MiB 才会先到条数上限。`batch-size` 不要大于 `max-in-flight`，因为不满的批要等到间隔。
- **节点级并发插入上限（`wow.clickhouse.sink.max-concurrent-inserts`）**默认为 `0`（不限）。多服务大规模重建数仓时可将其设为正整数，限制本节点上所有聚合类型的 Sink 同时发往 ClickHouse 的 `INSERT` 请求数。等待许可的时间计入订阅的处理函数超时（`wow.subscription.retry.timeout`，默认 5 分钟），请结合聚合类型数与单次插入耗时一并配置。

不设间隔（`0`）时，Sink 在每次插入返回后立即开始下一次，每次只携带上一次插入期间到达的提交：在发布演练中，这是每分钟数千次、每次几行的插入，内存限制为 2 GiB 的 ClickHouse 在负载下拒绝了它们（[#6494](https://github.com/Ahoo-Wang/Wow/issues/6494)）。限速后的 Sink 需要多少内存，在演练测得之前，这里不给数字。

一次插入是订阅处理器超时之内的一次尝试，而它开始之前可能要等待最多一个间隔：间隔超过该超时的一半时，节点拒绝启动这个 Sink，并指出两个设置（`wow.subscription.retry.timeout`，或 `wow.subscriptions.[<context>.<name>].retry.timeout`）。超时默认 5 分钟，所以超过 `PT2M30S` 的间隔需要更长的超时。等待间隔的一次运行同样是一次在途的尝试：间隔达到 `wow.subscription.stalled-after`（1 分钟）及以上时，Sink 的分区每次运行都会被报告为停滞，所以要同时调高该 Sink 的 `wow.subscriptions.[<context>.<name>].stalled-after`。批大小也要让一次满批的插入能在超时之内完成。

Sink 不使用 ClickHouse 的 `async_insert`，也不需要它：Sink 自己把插入成批。若为 Sink 的用户开启了异步插入，每次插入都会自行带上 `wait_for_async_insert = 1`，让 ClickHouse 在行进入 part 之后才应答，避免检查点越过在刷写失败时丢失的行。异步插入下，按令牌对重试的插入去重只在复制表上成立（`async_insert_deduplicate`）；除此之外，由 `ReplacingMergeTree` 的键把重放的行合并掉。

## schema 管理 {#schema-management}

**节点启动时会先检查 Sink 的表与视图**（在接收任何命令或查询之前，且不执行任何 DDL）：
- 在 `ddl: validate` 下，期望的表、视图、物化视图、列、引擎或 TTL 缺失或不符时，启动即被拒绝，并在一条失败信息中列出全部问题 Sink 与表。若当前一代的检查点已超过 0 后数据表或物化视图被删除，则不拒绝启动：节点正常启动，其 Sink 按下文以 `SinkDestinationRemovedException` 暂停（但其余可见表若仍存在不兼容或错误格式，仍会在启动时拒绝）。
- 在 `ddl: auto` 下，缺失的表、缺失的增量存储列或计算列、不同的历史 TTL 以及可替换的 `_state_flat` 视图均交由 `auto` 处理；而已存在的不兼容或外部表、视图、物化视图、类型改变的计算列、错误格式注释，以及非 `View`、格式不符或指纹匹配但列不符的 `_state_flat` 会在启动时被拒绝。
- 在 `ddl: none` 下，任意已存在的期望表或视图声明了其他 `wow-sink-format` 时会在启动时被拒绝，列或引擎差异则跳过检查。缺失的基表在创建之前跳过检查，唯一的例外是已有 `_state_events` 表而旁边缺少物化视图（`_state_mv` 或 `_events_mv`）：插入 `_state_events` 的行永远到不了该视图所填的表，因此启动会被拒绝（检查点为 0 时），准备与写入同样被拒绝；检查点推进之后，节点正常启动，其 Sink 按下文以 `SinkDestinationRemovedException` 暂停。
- 当 ClickHouse 不可达、元数据读取遇到 `497 ACCESS_DENIED` / `401` / `403`（含因缺少 `SHOW TABLES` 或 `SHOW COLUMNS` 权限而不可见的表或 `Distributed` 本地表）或无法读取检查点时，启动仅记录告警并放行（在 `sinks` 健康检查中报告 `DEGRADED`，直至恢复或补齐授权；在 `ddl: validate` 下，随后的准备阶段仍会按授权提示拒绝不可见表）。

`wow.clickhouse.ddl` 决定 Sink 在启动时、第一次写入之前以及之后不时怎样对待它的表：`auto`（默认）创建缺失的部分并校验其余部分；`validate` 只检查；`none` 不创建表，在启动时、首次写入前、遇到缺表或库错误后以及原先缺失的 `_state_events` 建好之后，核对没有表或视图写着其他格式，且 `_state_events` 旁边不缺物化视图。当前一代的检查点超过 0 后，存放日志行的表或物化视图（`_state_events`、`_state`、`_events`、`_state_mv`、`_events_mv`）若被删除，`auto` 绝不会把它重新建为空表（启动、定时复核、写入和访问盖章都不会），且在所有 `ddl` 模式（包括 `none`）下，写入或访问盖章遇到缺失的目标表、`Distributed` 表背后被删的分片 `_local` 表（先凭本地 `system.tables` 证据——任一已解析 `_local` 目标或本地 `_state_mv`/`_events_mv`，并在节点运行期间记住——判断接入节点是否属于分片，仅在无本地证据时回退查询 `system.clusters` 与 `system.macros`——在默认 `select_from_system_db_requires_grant = true` 下，若冷启动时 `history.enabled: false` 或所有本地对象被一并删除，需对这两张系统表授予 `SELECT` 权限以区分分片节点与纯协调节点；确认本节点属分片后按 `EXISTS TABLE` 检查，远端分片与纯协调节点按 ClickHouse `60`/`81` 及全部尝试均报目标表缺失的 `279` 匹配 `Distributed` 目标）或缺失的数据库时，Sink 都会以 `SinkDestinationRemovedException` 失败，仅暂停该分区而不逐条隔离或停放聚合，并在健康检查中报出（缺少 `_state_mv` 或 `_events_mv` 时插入 `_state_events` 仍会成功，因此 Sink 自己查找这两个视图，见下一段；请为 Sink 账号授予所有 Sink 表——含集群上的分片 `_local` 表——的 `SHOW TABLES` 权限，避免被删的下游表因 `ACCESS_DENIED` 而被视为存在）；读取或依赖缺失对象的所有数据集（包括 `_state_flat` 与绑定访问策略的数据集）都会应答 `409` `wow.query.dataset-unavailable`（`ddl: none` 下同样拒绝，不运行 Sink 的节点对缺失的 Sink 表也一律应答 `409`；纯查询节点未设置 `history.enabled` 时，仅缺失 `_state_events` 或 `_state_mv` 其一仍会应答 `409`，仅在需要捕获两者一起被删时才须显式设置 `history.enabled: true`，或事后关闭历史并手工删掉其一时设为 `false`），直到调高 `wow.clickhouse.sink.generation` 并重启节点（[重建数仓](#rebuild-the-warehouse)）。`_state_flat` 和 `wow_catalog` 不存放日志行：`auto` 仍会重建它们（`_state_flat` 在重建前应答 `409`；缺少 `wow_catalog` 不影响数据集查询）。只授予 `_state_flat` 权限的 ClickHouse 账号仍可正常查询（包括访问策略列已内联到该视图的绑定数据集），前提是 `_state_flat` 为 `SQL SECURITY DEFINER` 视图且底层 `_state` 表支持 `FINAL`：对无权查看的底层对象执行 `EXISTS TABLE` 返回 `ACCESS_DENIED` 时视为存在，并按 `wow.clickhouse.dataset.metadata-ttl`（默认 1 分钟，新授予的权限在一个 TTL 内生效）缓存，底层 `_state` 的 `FINAL` 能力由 Sink 的 DDL 校验（`ddl: auto` 或 `validate`）或运维 DDL（`ddl: none`）保证（对 `<db>.<ctx>__<agg>__state` 授予 `SHOW TABLES`——`Distributed` `_state` 另须对 `<ctx>__<agg>__state_local` 授 `SHOW TABLES`——即可让查询节点在不读数据的前提下校验 `FINAL`；注意：状态 schema 变化时 `ddl: auto` 重建 `_state_flat` 不会附带 `SQL SECURITY` 子句，使用 `ddl: auto` 的运维需在视图替换后重新设置 `SQL SECURITY DEFINER`）。若视图为 `INVOKER`、数据集自身表不可见（含非 Sink 表或仅有 `SHOW TABLES` 权限）、视图、`MaterializedView` 或 `Distributed` 表本身仍在但底层来源表已删、底层 `_state` 已被删除，或查询需要回退到 `_state FINAL` 半连接，则会应答 `409` `wow.query.dataset-unavailable`（无法内联访问的绑定数据集在 `_state` 不可读时于 schema 编译期即答 409）。原地清空或手工重建的表无法与完整表区分：请改为调高 `sink.generation`。被修改过的表会让准备或写入失败，直到恢复成 Sink 期望的样子；连续的准备阶段拒绝会退避至多 30 秒，因此表修复后写入会在 30 秒内恢复。

**Sink 写入期间被删除（或删除后又重建）的物化视图**，在所有 `ddl` 模式下都会在插入之后按视图是否存在以及它的 UUID 查出：这次写入失败并重试。检查点为 0 时，`ddl: auto` 在重试前重建该视图，`validate` 与 `none` 则一直拒绝，直到你用发布的语句把它建好；检查点推进之后，仍然缺失的视图会让分区以 `SinkDestinationRemovedException` 暂停。重新插入的记录会到达该视图所填的表，其他表只收下它们一次。在集群上，Sink 只看得到它所连节点上的视图（[在集群上运行](#run-it-on-a-cluster)）。

Sink 保有的每张表和每个视图都在注释里写明 Sink 表的格式：`wow-sink-format:1`。Sink 期望的表或视图存在、至少有上面的列且各列类型相同（顺序不限）、并写明这个格式，才算 Sink 的：其他列，无论是运维自己加的（普通、`MATERIALIZED` 或 `ALIAS`）还是更新版本在同一格式内加的，都不构成理由。否则 Sink 拒绝启动（运行中被改动时亦拒绝写入），逐一指出是哪一个、哪里不对（`<table> is not of format 1`、`<table> has no <column> <type>`、`<table> has <column> <type>, not <type>`）。表还必须以 Sink 的方式保存行，才算 Sink 的：它的引擎（`ReplacingMergeTree`，`_state` 带 `replacing_order`；`Replicated…` 或 `Shared…` 视为同一个引擎）、`ORDER BY` 和 `PARTITION BY`（`<table> is ordered by (tenant_id), where the Sink orders it by (tenant_id, aggregate_id)`），因为换了它们，`FINAL` 读取的计数就不同；`Distributed` 表按它指向的本地表（Sink 所连节点上的那张）检查，且其分片键必须是受支持的确定性表达式，并且只能引用本地表 `ORDER BY` 排序键中的列。物化视图（`_state_mv`、`_events_mv`）还必须满足引擎为 `MaterializedView`、`TO` 指向 `_state` 或 `_events`（分布式表下解析为其本地表），且 `SELECT` 与 Sink 的定义一致（`<view> is a View, where the Sink makes a MaterializedView`、`<view> writes to …, where the Sink writes to …`、`<view> selects (…), where the Sink selects (…)`）。`auto` 用这个注释创建缺失的部分；对已存在的表，只添加 Wow 在同一格式内新增的列（带默认值：`ALTER TABLE <db>.<table> ADD COLUMN IF NOT EXISTS <column> <type> DEFAULT <default>`）以及下面的计算列，`validate` 会给出这些语句。别的格式的表在任何模式下（包括 `none`）都会被拒绝并保持原样；缺少格式中其他列、或列类型不同的表在 `auto` 和 `validate` 下会被拒绝。这些表里没有日志之外的东西：删掉它们，Sink 的新一代即可从日志重新填充（[重建数仓](#rebuild-the-warehouse)）——除非表属于更新的格式，此时应使用创建它们的 Wow 版本。`none` 在启动时、首次写入前、遇到缺表或库错误后以及原先缺失的 `_state_events` 建好之后，检查没有期望的表或视图声明了其他格式（注释中没有格式的表照常写入），且 `_state_events` 旁边不缺 `_state_mv` 与 `_events_mv`，并在恢复时刷新 `wow_catalog` 中的表 UUID，不检查其余结构，但任何写入都不会悄悄丢掉值：每次插入都设置 `input_format_skip_unknown_fields=0` 与 `input_format_json_ignore_unknown_keys_in_named_tuple=0`，所以表里没有对应列、或其具名元组里没有对应元素的字段会让插入被拒绝，并指出该字段；订阅会重试，最终搁置该聚合。搁置条目的原因写的是 ClickHouse 的错误码 `com.clickhouse.client.api.ServerException: clickhouse server error code 117`，不写字段，因为 ClickHouse 的消息还可能接着引用该行；字段见节点搁置时的警告日志 `Subscription wow.clickhouse-sink@2.<aggregate> parks <context>.<aggregate>/<tenant>/<id> from version <n> after <n> attempts.`，其异常即 ClickHouse 的消息。Sink 不写的列（运维自己的列）取其默认值。

提高 generation 是重新填充 `_state` 的唯一受支持的方式。不要用 `_state_events` 来填充：历史保留的是每次提交写入时的内容，而访问属性的遍历或之后的变更只标记当前状态，带 TTL 的历史也已失去最早的提交。重放读取的是日志，日志中的流带有标记后的属性。

Sink 既不检查也不更改列的编解码器，所以早先版本建的表保留建表时的编解码器。要让它用上面的编解码器，对每一列执行 `ALTER TABLE <db>.<table> MODIFY COLUMN <column> <type> CODEC(<codec>)`，此后写入与合并的部分会用它；或者删掉 Sink 的表并调高它的代数，让它重新填满（[重建数仓](#rebuild-the-warehouse)）。

滚动升级期间，一个服务的两个版本可能同时写入两种状态 schema。展平视图在注释里、格式之后，记住创建它所用的定义的指纹（`wow-sink-format:1 wow-sink-flat:<指纹>,…`），写入者只会用更新的定义替换它，所以重启的旧节点不会撤销新节点的视图。

当较新的写入者移除某个属性或访问属性并替换了 `_state_flat` 之后，服务回滚到较早的状态 schema（或之后的版本恢复了与较早版本相同的展平列），Sink 仍会让视图保持原样。若该视图缺少当前版本的展平视图所期望的列，`/actuator/health/wow` 的 `sinks` 组件会报告 `DEGRADED` 并写明视图和缺少的列（不影响就绪检查），节点日志则会发出一条告警，给出把当前版本指纹排在最后的 `CREATE OR REPLACE VIEW` 语句。待另一版本再无节点运行后执行该语句即可（集群上加上 `ON CLUSTER '{cluster}'`；不要改用删除视图）。Sink 下一次检查后健康恢复为 `UP`：重启时，或随写入最多每 15 分钟一次。

### 从候选版升级 {#upgrade-from-a-release-candidate}

- 在 10.0.0 的第一个节点启动之前，删掉预发布版 Sink 创建的表和视图，包括 `wow_catalog`。对旧表使用 `"lineage": "none"` 的数据集不再因其受保护值而被拒绝，会直接原样返回它们。
- 仍需要已下线服务的表时，保留旧数据库，给 10.0.0 一个新的数据库（`wow.clickhouse.database`）：没有运行中的 Sink 会再写它们在 `wow_catalog` 中的行，而只有那些行说明了某个访问策略决定着它们的行。

### 状态 schema 变化时 {#when-the-state-schema-changes}

`_state` 至少有写入者期望的计算列、且每一列的指纹相同，才算 Sink 的。写入者不期望的计算列（别的写入者的）保持原样。

- **新增属性或访问属性。** `auto` 在展平视图选取它之前加上它的列：`ALTER TABLE <db>.<ctx>__<agg>__state ADD COLUMN IF NOT EXISTS <列> <类型> MATERIALIZED <表达式> COMMENT 'wow:<指纹>' AFTER <它前面的列>`。这只改元数据：之前写入的 part 在读取时计算，直到合并重写它，而 `_state` 随写入不断合并。要立即在每个 part 里算出来，可执行 `ALTER TABLE <db>.<ctx>__<agg>__state MATERIALIZE COLUMN <列>`，这是一次 mutation，可选。在 `validate` 下，Sink 拒绝启动（运行中被改动时亦拒绝写入），并给出添加这些列的语句。旧的写入者遇到自己不计算的列，照常写入。
- **属性的类型变了**（字段变为可空、`Double` 变成 `BigDecimal`、字符串变成数字）。这一列的定义不同，ClickHouse 不重写每一行就无法修改它：Sink 在 `auto` 与 `validate` 下拒绝启动（运行中被改动时亦拒绝写入），指出这一列、它的类型以及这个版本计算的类型。类型变化不能滚动进行：旧的写入者会一直写到被替换；之后删除这些表并调高 Sink 的代数（[重建数仓](#rebuild-the-warehouse)）。分析目录中读取这一列的数据集停止提供，直到重新发布（[源改变时](../data/datasets#when-a-source-changes)）。
- **删除属性。** 它的列保留，每次插入仍然计算，直到你删除它：没有写入者再计算它之后，执行 `ALTER TABLE <db>.<ctx>__<agg>__state DROP COLUMN <列>`。
- **后来声明的访问属性** 立即有它的列，但每一行保留写入时的属性：聚合最新的一行没有这个属性的值，直到旧版本的最后一个节点停下之后新版本的访问遍历为它盖章（[重放](./replay#access-attributes)），或直到它的下一次提交。

在集群上，一列要加到本地表和分布式表上，这两条语句 Sink 自己无法执行：

```sql
ALTER TABLE `default`.`shop__order__state_local` ON CLUSTER '{cluster}'
    ADD COLUMN IF NOT EXISTS `weight` Float64 MATERIALIZED JSONExtract(state, 'weight', 'Float64') COMMENT 'wow:<fingerprint>' AFTER `state_version`;
ALTER TABLE `default`.`shop__order__state` ON CLUSTER '{cluster}'
    ADD COLUMN IF NOT EXISTS `weight` Float64 MATERIALIZED JSONExtract(state, 'weight', 'Float64') COMMENT 'wow:<fingerprint>' AFTER `state_version`;
```

`validate` 打印的单机语句带有这一列的指纹，这里用的就是它。

## 在集群上运行 {#run-it-on-a-cluster}

Wow 9.x 默认用 `ON CLUSTER '{cluster}'` 建表：复制的 `_local` 表，前面是一张按租户和聚合 id 分片的分布式表。Wow 10 的 Sink 只建单机表。上面的每条语句只在 Sink 的端点所连的那个节点上运行，没有任何设置能让 Sink 写 `ON CLUSTER`、复制引擎或分布式表。生成集群的 DDL 是 10.x 的候选，不在 10.0 之内。在集群上，请自己用上面的列、视图和键建表，并让 Sink 检查它们。

Sink 按上面的名字插入和读取它的表，所以这些名字是分布式表，每个分片上它们背后是复制的 `_local` 表。视图在每个节点上运行，读取并写入自己分片的本地表。下面的语句是 Sink 的语句，改写成适合定义了宏 `{cluster}`、`{shard}` 和 `{replica}` 的集群，仍是同一个 `shop` 订单：

<!-- sample: backends/clickhouse/src/test/resources/sink/shop_order.cluster.sql -->

```sql
-- Run on any node of the cluster; {cluster}, {shard}, {replica} and {database} are the macros ClickHouse defines for it.
-- The Sink inserts into and reads the Distributed tables, which carry the names it expects; a _local table is one shard's replicated copy.

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state_events_local` ON CLUSTER '{cluster}'
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `headers` Map(String, String) CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `events` Array(Tuple(name LowCardinality(String), revision UInt32, body String, index UInt32)) CODEC(ZSTD(1)),
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1))
)
ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/{database}/{table}', '{replica}')
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version)
SETTINGS replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

-- _state has the columns of _state_events but the events and the headers, and computes the flat ones.
CREATE TABLE IF NOT EXISTS `default`.`shop__order__state_local` ON CLUSTER '{cluster}'
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1)),
    `replacing_order` UInt128 MATERIALIZED bitOr(bitShiftLeft(toUInt128(version), 64), bitOr(bitShiftLeft(toUInt128(access_as_of), 32), toUInt128(access_as_of_epoch))) COMMENT 'wow:566a5e8e0c7317c8',
    `access_owner` Nullable(String) MATERIALIZED JSONExtract(access, 'owner', 'Nullable(String)') COMMENT 'wow:cb2ca92a12a84185',
    `access_space` Nullable(String) MATERIALIZED JSONExtract(access, 'space', 'Nullable(String)') COMMENT 'wow:d04ee76ae254029d',
    `status` String MATERIALIZED JSONExtractString(state, 'status') COMMENT 'wow:7770d215250c3cc1',
    `note` Nullable(String) MATERIALIZED JSONExtract(state, 'note', 'Nullable(String)') COMMENT 'wow:8e528fd6dd433f30',
    `quantity` Int64 MATERIALIZED JSONExtract(state, 'quantity', 'Int64') COMMENT 'wow:de224aeb8bf7629c',
    `total` Decimal(76, 38) MATERIALIZED toDecimal256OrZero(state_numbers['total'], 38) COMMENT 'wow:4911008890d2a307',
    `price` Decimal(76, 38) MATERIALIZED toDecimal256OrZero(state_numbers['price'], 38) COMMENT 'wow:a1b2e1adf56199e7',
    `discount` Nullable(Decimal(76, 38)) MATERIALIZED toDecimal256OrNull(state_numbers['discount'], 38) COMMENT 'wow:a539c666b4fa2204',
    `rate` Float64 MATERIALIZED JSONExtract(state, 'rate', 'Float64') COMMENT 'wow:7bd9491e8e41a742',
    `paid` Bool MATERIALIZED JSONExtract(state, 'paid', 'Bool') COMMENT 'wow:9239a7d46de01f6e',
    `state_version` Int64 MATERIALIZED JSONExtract(state, 'version', 'Int64') COMMENT 'wow:4e0c748d3474d842'
)
ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/{database}/{table}', '{replica}', replacing_order)
ORDER BY (tenant_id, aggregate_id)
SETTINGS replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__events_local` ON CLUSTER '{cluster}'
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `event_index` UInt32,
    `event_name` LowCardinality(String),
    `event_revision` UInt32,
    `body` String CODEC(ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1))
)
ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/{database}/{table}', '{replica}')
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version, event_index)
SETTINGS replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

-- Every commit of an aggregate goes to one shard: the sharding key is its tenant and id. The Sink reads the format from
-- the comment of the tables it expects, these Distributed ones, which `AS` does not copy.
CREATE TABLE IF NOT EXISTS `default`.`shop__order__state_events` ON CLUSTER '{cluster}'
AS `default`.`shop__order__state_events_local`
ENGINE = Distributed('{cluster}', `default`, `shop__order__state_events_local`, sipHash64(tenant_id, aggregate_id))
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state` ON CLUSTER '{cluster}'
AS `default`.`shop__order__state_local`
ENGINE = Distributed('{cluster}', `default`, `shop__order__state_local`, sipHash64(tenant_id, aggregate_id))
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__events` ON CLUSTER '{cluster}'
AS `default`.`shop__order__events_local`
ENGINE = Distributed('{cluster}', `default`, `shop__order__events_local`, sipHash64(tenant_id, aggregate_id))
COMMENT 'wow-sink-format:1';

-- The views run on every node, from its own shard's local tables.
CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__state_mv` ON CLUSTER '{cluster}' TO `default`.`shop__order__state_local` AS
(SELECT id, tenant_id, aggregate_id, version, command_id, request_id, command_type, commit_time, owner_id, space_id, deleted, access, correlation_id, causation_id, operator_id, operator_tenant_id, operator_acted_elsewhere, state, schema_fingerprint, state_numbers, access_as_of, access_as_of_epoch
FROM `default`.`shop__order__state_events_local`)
COMMENT 'wow-sink-format:1';

CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__events_mv` ON CLUSTER '{cluster}' TO `default`.`shop__order__events_local` AS
(SELECT id, tenant_id, aggregate_id, version, toUInt32(event.index + 1) AS event_index, event.name AS event_name, event.revision AS event_revision, event.body AS body, command_id, request_id, command_type, commit_time, owner_id, space_id, correlation_id, causation_id
FROM `default`.`shop__order__state_events_local`
ARRAY JOIN events AS event)
COMMENT 'wow-sink-format:1';

CREATE OR REPLACE VIEW `default`.`shop__order__state_flat` ON CLUSTER '{cluster}' AS
SELECT `id`, `tenant_id`, `aggregate_id`, `version`, `commit_time`, `owner_id`, `space_id`, `deleted`, `access`, `access_owner`, `access_space`, `status`, `note`, `quantity`, `total`, `price`, `discount`, `rate`, `paid`, `state_version`
FROM `default`.`shop__order__state` FINAL
COMMENT 'wow-sink-format:1 wow-sink-flat:8d639ecb9904295c';
```

- **设置 `wow.clickhouse.ddl: validate`。** 此时 Sink 不创建任何东西，期望的表或视图缺失、缺少格式中的列或列类型不同、以另一种引擎、排序或分区保存行、物化视图的引擎、目标或 `SELECT` 不符，或没有写明 Sink 的格式时拒绝启动（运行中被改动时亦拒绝写入），并指出是哪一个。`Distributed` 表按 Sink 所连节点上的本地表检查，其分片键必须是受支持的确定性表达式且只能引用本地表排序键中的列，物化视图也按这些本地表检查；历史 TTL 不同时，给出的语句作用于本地表并带 `ON CLUSTER`。同样的 `Distributed` + `FINAL` 规则适用于带 `"deduplicate": "FINAL"` 的数据集查询、`_state_flat` 视图与访问策略的 `_state` 读取以及分析目录视图：基于合并类本地引擎的 `Distributed` 表，只有在本地表可检查且分片键仅引用本地排序键列时才通过 `FINAL` 读取；基于普通非合并存储引擎的 `Distributed` 表直接读取；`MergeTree` 系列、`Memory`、`Log` 系列、`Distributed` 与 `View` 之外任何引擎的表（如 `Merge`、`Buffer`、`Alias`、`Dictionary` 或由表函数建成的表，它们可能读取其他表）、其他 `Distributed` 表（包括本地引擎为 `View`、`MaterializedView`、`Merge`、`Buffer`、`Alias` 或嵌套 `Distributed` 等间接引擎）以及底层 `_state` 不满足条件的 `_state_flat` 一律按表名拒绝（须改读其底层表）。分布式表能通过，因为 ClickHouse 报告它们的列与本地表相同。Sink 从分布式表自己的注释读取格式，`AS` 不会复制注释，所以示例给每一张都写了 `COMMENT`。`auto` 会在端点所连的那一个节点上把缺失的表建成单机表；`none` 只检查没有表或视图写着其他格式，以及 Sink 所连节点上的 `_state_events` 旁边不缺物化视图。
- **按聚合分片。** 分片键是 `sipHash64(tenant_id, aggregate_id)`，与 9.x 相同，所以一个聚合的所有提交都在同一个分片上：`_state` 保留同一个键版本最高的行，历史表按各自的键合并掉重放的行，两者都只在一个分片之内生效。
- **每个分片一个副本接收写入。** 在集群的分片上设置 `<internal_replication>true</internal_replication>`，与任何复制表一样：分布式插入于是只写分片的一个副本，由副本互相复制。
- **每个分片上的物化视图要自己看住。** Sink 检查的是它所连节点上的物化视图，而纯协调节点上没有物化视图，所以只在某个远端分片上被删除的 `_state_mv` 或 `_events_mv`，Sink 检测不到：路由到该分片 `_state_events_local` 的插入不再填充它的 `_state_local` 或 `_events_local`，也没有写入会失败。遇到这种情况，先用 `ON CLUSTER` 删除该视图，再用 `ON CLUSTER` 重新创建，然后调高 `wow.clickhouse.sink.generation`，从日志重新填充（[重建数仓](#rebuild-the-warehouse)）。不要只在那个分片上创建，那样它会有自己的 UUID；不先删除就执行 `CREATE … IF NOT EXISTS … ON CLUSTER` 也是同样的结果，因为其他节点保留着原有的视图。请像上面那样用 `ON CLUSTER` 创建视图，使同一个视图在每个节点上的 UUID 相同：端点在多个节点间做负载均衡时，在各节点上手工分别创建的视图，换一个节点应答就像被重建过，写入会失败并重试。
- **同步插入。** 默认情况下，ClickHouse 对分布式表的插入在行落到接收节点的磁盘后就应答，之后才把它们发往各分片。Sink 把应答当作提交已在数仓中，并推进它的检查点。让 Sink 的用户同步插入，这样应答就表示各分片已收到这些行：

  ```sql
  CREATE SETTINGS PROFILE IF NOT EXISTS wow_sink ON CLUSTER '{cluster}' SETTINGS insert_distributed_sync = 1 TO wow;
  ```

  `wow` 是 `wow.clickhouse.username` 中的用户。

- **落后的副本。** 访问遍历会把读到的 `_state` 写回，恢复日志检查则要查找表中最新的行，因此两者经由 `Distributed` 表读取时，都不使用落后超过一秒的副本：Sink 发送 `max_replica_delay_for_distributed_queries = 1` 与 `fallback_to_stale_replicas_for_distributed_queries = 0`，必须允许它的用户更改这两项设置。若某个分片的所有副本都落后更多，ClickHouse 返回 `369`（`ALL_REPLICAS_ARE_STALE`），按不可用处理：Sink 等待并重试，不搁置任何聚合。
- **去重。** `non_replicated_deduplication_window` 对复制表不适用，对应的设置是 `replicated_deduplication_window`；示例把它设为 Sink 的默认值。`wow.clickhouse.sink.deduplication-window` 只设置 Sink 自己创建的表。
- **展平视图** 就是 Sink 的语句加上 `ON CLUSTER`。它的列，以及 `_state` 的计算列，来自聚合的状态 schema 与访问属性：要得到另一个聚合的语句，让 Sink 先对一个单机 ClickHouse 创建一次，再读取 `SHOW CREATE TABLE <ctx>__<agg>__state` 与 `SHOW CREATE VIEW <ctx>__<agg>__state_flat`。分布式的 `_state` 通过 `AS` 从 `_state_local` 取得计算列，并按名字从分片读取。
- **`wow_catalog`** 不在示例中。分析目录读取它，Sink 通过端点所连的节点写入它。没有它时，Sink 记录写入失败并继续；要使用分析目录，就按上面的语句，在 Sink 和分析目录都能访问到的地方创建它。
- **`GLOBAL` 半连接与表连接。** 数据集访问半连接无条件输出 `GLOBAL IN`（并附 `allow_push_predicate_ast_for_distributed_subqueries = 0`），分析目录视图无条件输出 `GLOBAL INNER JOIN` 与 `GLOBAL LEFT JOIN`（`ARRAY JOIN` 保持不变）。在多分片 `Distributed` 表上，这既避免 ClickHouse 报 `288`（`DISTRIBUTED_IN_JOIN_SUBQUERY_DENIED`），又防止远端分片静默读取节点本地的右表或同名分片本地 `_state` 副本；在单机表上 ClickHouse 在计划期忽略 `GLOBAL` 并保留主键剪枝。主表为 `Distributed` 时，发起节点会在内存中物化半连接集合或右表并分发给每个分片（计入发起节点的内存预算，且该路径不检查 `max_rows_to_transfer`，裸 `Distributed` 主表上 `describe` 的 `LIMIT 0` 计划阶段亦同），请为宽表连接右表与访问集合预留发起节点内存。关闭 AST 下推在至少 ClickHouse 26.8 LTS 及之前版本上都是必需的（惰性连接分片对下推的 `GLOBAL IN` 仍按分片本地 `IN` 求值，未接收发起节点的外部表）：直接查 `Distributed` 表与单机表仍保留完整过滤下推，但对**套在 `Distributed` 表之上的视图**做半连接时会把未过滤的远端分片行流回发起节点后再过滤（100 行过滤分片实测 `read_rows` 由 `1` 增至 `100`）。升级后请重新发布已有的连接类分析目录数据集以生成带 `GLOBAL` 的视图，并确保受限的 ClickHouse 用户 profile 允许修改 `allow_push_predicate_ast_for_distributed_subqueries`。

## 命令不写入 {#commands-are-not-written}

Wow 9.x 的 BI 同步还会创建一张命令表 `<ctx>_<agg>_command`，由命令主题填充。Wow 10 不往 ClickHouse 写命令：Sink 复制的是提交，所以被拒绝的命令、或没有产生变化的命令不会留下任何一行。提交对它的命令保留的内容在 `_state_events` 中：`command_id`、`request_id` 和 `command_type`；操作者 `operator_id`、`operator_tenant_id` 和 `operator_acted_elsewhere`；`correlation_id` 和 `causation_id`（Saga 的命令对应它所处理的那次提交）；`headers` 中的请求事实；以及这个命令产生的事件和它们的 body。命令的正文不保存。要得到命令的历史：

- **从提交中读取**，看哪个命令在什么时候、为谁改变了一个聚合：

  ```sql
  SELECT version, command_type, commit_time, operator_id, request_id
  FROM shop__order__state_events FINAL
  WHERE tenant_id = 't1' AND aggregate_id = 'order-1'
  ORDER BY version
  ```

- **把审计需要的命令信息放进事件。** 命令的业务数据通常会进入事件的 body，`_events.body` 按事件保存它。
- **拒绝在发生之处读取**，而不是在数仓中：`wow.command.rejections` 统计它们，拒绝日志列出它们（[健康、指标与追踪](./observability)）。

## wow_catalog {#wow-catalog}

Sink 为它保存的每张表，在数据库的 `wow_catalog` 中追加一行，内容来自 Manifest 而不是表名：表及其角色（`state_events`、`state`、`events`、`state_flat`），它所属的服务、上下文和聚合，聚合的归属以及租户、所有者和空间所在的列，按路径列出的敏感值和引用（敏感值中包括调度的命令，整体列出：`_events` 的 `body.command`、`_state_events` 的 `events.body.command`，因为任何命令都可能被调度），它的事件的修订号，表期望的列及其 ClickHouse 类型（`columns`），该聚合的访问策略是否决定它的行（`access`：按服务的访问策略为 `policy` 或 `default`；只有 `default` 读作不受策略约束，其他任何值都读作受策略约束），以及状态和事件的 schema 在它的 JSON 文档列内声明的子路径（`declared_paths`，类型化映射的值用 `{key}` 表示；开放对象不声明其下的子路径），以及 `state` 表各 JSON 子路径的声明类型与数组深度（`path_types`）。分析工具和分析目录读取它，以了解一张表保存什么、怎样限定范围和脱敏；当受信任写入者的行所列的每一列都在表中以相同类型存在（顺序不限；未列出任何列的行会被拒绝）时，分析目录采纳这一行，数据集只绑定被采纳行所列的列以及文档列中 `declared_paths` 声明的子路径，聚合有策略的表按该策略读取（[数据集](../data/datasets#define-a-dataset)），`format` 不受支持的行按受策略约束处理且从不被采纳，已被取代的旧版本行迟写时不会恢复不同的访问规则，直到运行中的节点达成一致。运行中的 Sink 会定期刷新 `wow_catalog` 中的行，以保持活跃节点的 `written_at` 最新。写入它失败只记日志，从不让 Sink 失败；同时 Sink 在后台按退避重试直到每张表都登记完成，并将 `sinks` 健康组件报告为 `DEGRADED`（从不 `DOWN`），写明未登记的表以及 `wow_catalog` 缺少的列或失败的异常类名（[健康](./observability#health)）。在 `ddl: validate` 或 `none` 下若 `wow_catalog` 缺少列，警告日志会给出补列的 `ALTER TABLE` 语句；补齐后后台重试会立即写出登记行，无需等待新的提交。没有 `wow_catalog` 表的数据库（`UNKNOWN_TABLE`）保持 `UP`，不再重试。

**其 Sink 为分析目录供数的节点要运行查询引擎。** 只有带查询引擎的节点才知道服务的访问策略：没有它的节点，其 Sink 会让 `access` 留空，读作受策略约束，因此只由这类节点写入的表，分析目录的任何数据集都不读取。有了查询引擎，这一行就会写明 `default` 或 `policy`。

`writer` 是插入该行的账号。约束 `writer_is_the_account` 拒绝声明其他账号的插入，`writer` 又是表的键的一部分，因此一行只替换同一账号先前写入的行。**只把 `wow_catalog` 的 `INSERT` 授予各 Sink 的账号。** 这项授权才是边界：表并不保证写入者，持有它的账号与分析目录所信任的每个写入者同样可信。同时须为分析目录账号在每个配置库（含尚无 `wow_catalog` 的库）上授予 `<db>.wow_catalog` 的 `SELECT`，以便目录区分“无权看见”与“表不存在”；缺少该授权时，目录会拒绝同步与审计该库而非将其当作无 `wow_catalog`。分析目录在能读取授权时，会对持有 `INSERT` 的其他账号发出警告（[分析目录与控制台](./analytics-catalog-console)）。

不要为了让它重新创建而删除该表：没有运行中的 Sink 保存的表（例如已下线的服务的表），它们的行不会再有人写入，其中关于访问策略的说明也随之丢失。

在集群上，请保留一张 Sink 与分析目录都能访问到的 `ReplacingMergeTree` 或 `ReplicatedReplacingMergeTree`：分析目录不读取 `Distributed` 表。

## 数据集 {#datasets}

服务在它的表之上声明数据集（`META-INF/wow/dataset/<context>.<dataset>.json`），节点在 ClickHouse 中查询它们：例如 ordering 基于它的订单的销售数据集。`wow.clickhouse.dataset.enabled` 提供它们，默认打开；`wow.clickhouse.dataset.settings.<name>` 设置每个数据集查询运行时的 ClickHouse 设置，例如 `max_memory_usage`。只接受下面列出的资源设置，它们都不改变查询的答案；列表之外的设置，无论取值是什么都会被拒绝：节点不会启动，失败信息会指出是哪个设置。执行时间不在其中，它来自每个查询的预算。超出限制的查询会失败，而不是返回部分结果，无论限制设置在这里还是在 ClickHouse 用户的 profile 中；读取表的列也在这些限制之下运行。不改变答案的性能设置应放在 ClickHouse 用户的 settings profile 中，由服务端的管理者负责。有些设置会让 `FINAL` 读取返回已被替换的行：跳过部分行的合并的设置（`use_skip_indexes_if_final`、`do_not_merge_across_partitions_select_final`、`optimize_move_to_prewhere_if_final`）、`throw` 以外的溢出模式，以及 `use_query_cache`。无论 profile 怎样设置，数据集查询与 Sink 对 `_state` 的读取都以安全的取值发送它们（数据集访问半连接还会发送 `allow_push_predicate_ast_for_distributed_subqueries = 0`），且二者的 `system.*` 元数据读取也会以安全取值发送 `final`、`limit`、`offset`、`additional_result_filter`、各溢出模式与 `use_query_cache`，因此必须允许该用户更改这些设置，在集群上分片的用户也一样。`FINAL` 读取因此不使用跳数索引。分析目录读取 `wow_catalog`、`system.*` 与数据集视图时，发送同样的元数据设置，并一同发送 `additional_table_filters` 与 `output_format_json_named_tuples_as_objects`；也必须允许它的用户更改这些设置，否则它的读取会失败。`wow.query.dataset.max-concurrent` 限制同时运行的数量，这样分析查询就不会占满 Sink 正在写入的数仓。

数据集查询可以使用的设置：

- 内存，以及溢写到磁盘的部分：`max_memory_usage`、`max_memory_usage_for_user`、`memory_overcommit_ratio_denominator`、`memory_overcommit_ratio_denominator_for_user`、`memory_usage_overcommit_max_wait_microseconds`、`max_bytes_before_external_group_by`、`max_bytes_ratio_before_external_group_by`、`max_bytes_before_external_sort`、`max_bytes_ratio_before_external_sort`、`max_temporary_data_on_disk_size_for_query`、`max_temporary_data_on_disk_size_for_user`；
- 单个查询的行数、字节数、分区数和列数：`max_rows_to_read`、`max_bytes_to_read`、`max_rows_to_read_leaf`、`max_bytes_to_read_leaf`、`max_rows_to_group_by`、`max_rows_to_sort`、`max_bytes_to_sort`、`max_rows_in_distinct`、`max_bytes_in_distinct`、`max_rows_in_set`、`max_bytes_in_set`、`max_rows_in_join`、`max_bytes_in_join`、`max_rows_to_transfer`、`max_bytes_to_transfer`、`max_result_rows`、`max_result_bytes`、`max_partitions_to_read`、`max_columns_to_read`、`max_temporary_columns`、`max_temporary_non_const_columns`，其溢出模式（`read_overflow_mode`、`read_overflow_mode_leaf`、`group_by_overflow_mode`、`sort_overflow_mode`、`distinct_overflow_mode`、`set_overflow_mode`、`join_overflow_mode`、`transfer_overflow_mode`、`result_overflow_mode`）只能是 `throw`；
- 线程、带宽和并发：`max_threads`、`max_final_threads`、`max_execution_speed`、`max_execution_speed_bytes`、`max_local_read_bandwidth`、`max_local_write_bandwidth`、`max_remote_read_network_bandwidth`、`max_remote_write_network_bandwidth`、`max_network_bandwidth`、`max_network_bandwidth_for_user`、`max_network_bandwidth_for_all_users`、`max_network_bytes`、`max_concurrent_queries_for_user`、`max_concurrent_queries_for_all_users`、`priority`、`workload`。

**取消数据集查询时**（客户端断开连接，或查询超时），Wow 会发送 `KILL QUERY WHERE query_id = {id:String} ASYNC`，让 ClickHouse 立即停止该语句。为此，执行数据集查询的 ClickHouse 账号需要以下授权：

- `GRANT SELECT ON system.processes TO <account>`：`KILL QUERY` 通过读取它找到要停止的查询；
- `GRANT KILL QUERY ON *.* TO <account>`：仅当 ClickHouse 服务器的 RBAC 策略要求时才需要。

Sink 与数据集使用同一个 `wow.clickhouse.username` 登录，因此在 `wow.clickhouse.dataset.enabled` 开启时，只授予了 Sink 所需权限的服务账号同样受影响。这些授权是可选的。缺少它们时，Wow 在首次遇到 `497`（`ACCESS_DENIED`）时只记录一条 `WARN`，并跳过之后的所有 `KILL QUERY`，避免大量失败记录涌入 `system.query_log`；服务端的取消则继续依靠每个数据集查询都会发送的 `cancel_http_readonly_queries_on_client_close = 1`，以及查询自身的 `max_execution_time`。补齐授权后请重启节点：在此之前它不会再发送 `KILL QUERY`。

ClickHouse 无法连接或不能写入时（连接被拒绝或超时、存活副本过少），数据集查询以 503 和 `Retry-After` 回答 `wow.storage.unavailable`，Sink 的订阅暂停它的分区直到 ClickHouse 恢复，不会搁置任何聚合。ClickHouse 达到容量时（同时运行的查询过多、没有空闲连接），查询同样这样回答，Sink 则限流它的分区并退避重试，只有用完背压预算（`wow.subscription.backpressure.max-attempts`）才搁置聚合。

## 重建数仓 {#rebuild-the-warehouse}

Sink 是一个有自己检查点的订阅，所以数仓从来不是任何东西唯一的副本：Sink 的新一代从日志开头把它重新填满。

在启动与首次写入准备前，Sink 会在所有 `ddl` 模式下抽查 `_state_events`（启用历史时）与 `_state` 的最新一行并对照事件日志核验。若事件日志已恢复到更早的备份而 ClickHouse 仍留有更晚或分叉的提交，节点会拒绝启动（启动时 ClickHouse 或日志不可达则随后在准备阶段以 `ClickHouseStateAheadException` 暂停），直到你删掉该聚合的 ClickHouse 表与视图**并**调高 `wow.clickhouse.sink.generation`（仅调高代数而保留旧表仍会被拒绝）。请为 Sink 账号授予 `_state`（启用历史时连同 `_state_events`）的 `SELECT` 权限以运行此检查。无法核验的情况分两种：

- **再查也查不了**：账号缺少 `SELECT` 权限、触到 settings profile 对单个查询读取数据量的上限（`158` `TOO_MANY_ROWS`、`307` `TOO_MANY_BYTES`、`396` `TOO_MANY_ROWS_OR_BYTES`），或 `ddl: none` 下表列不兼容。该表就此记为无法核验：不阻塞启动或写入，并在 `sinks` 健康检查中报告（`restoreCheck`，`DEGRADED`，不影响就绪状态）。
- **下次可能查得了**：触到时间或内存的限制（`159` `TIMEOUT_EXCEEDED`、`160` `TOO_SLOW`、单个查询或单个用户的 `241` `MEMORY_LIMIT_EXCEEDED`），这只说明 ClickHouse 当时有多忙。启动时只告警一次并放行；准备阶段则不会就此放行：以 `StorageUnavailableException` 失败，分区暂停，什么也不写，每次重试都重新核验，直到证明该表与日志一致。若一直失败，请调高 Sink 账号的 `max_execution_time`、`max_memory_usage` 与 `max_memory_usage_for_user`。

重新填充数仓的步骤：

1. 等到该 Sink 所写的聚合类型没有一个的 `wow.access.walk.pending` 为 `1`。等不了时，先停下所有节点，在第 4 步把它们全部启动，不要滚动重启；如果遍历期间运行过更旧访问模式的节点，同时提高访问修订号（[访问属性](./replay#access-attributes)）。
2. 删掉要重新填充的聚合类型的 Sink 表与视图（[表](#the-tables)），或者 Sink 的整个数据库。
3. 把 `wow.clickhouse.sink.generation` 设为运行过的最高代数加一；最高代数可能比当前配置的值更高（`GET /wow/ops/subscriptions` 会在 `orphans` 里列出它）。默认是 2，所以第一次调高是调到 3。每个 `wow.subscriptions.[…wow.clickhouse-sink@<n>.<aggregate>]` 配置项也要一起改名：留在旧代数名字下的配置项会让启动被拒绝。
4. 滚动重启节点。

Sink 随后作为新的订阅 `wow.clickhouse-sink@<n>.<aggregate>` 运行，它写的每个流一个，各自从日志开头写起；在 `ddl: auto` 下，它在第一次插入之前重新建表；在 `ddl: validate` 下，滚动重启节点前须先建好空的替代建表与视图（新一代的检查点从 0 开始，启动会拒绝缺失的表）。代数只能调高：调低会续用那一代的检查点，已删除的不会再写。节点滚动期间新旧两代都在写，表会像吸收重放一样吸收它：它们的 `ReplacingMergeTree` 引擎以提交的 `ref@version` 为键，每个提交只留一份。不删表就调高代数，新一代会把每个提交再写一遍，表会把第二份合并掉。这不会刷新 `_state` 中访问遍历盖过章的行：它留在重新写入的提交行之上，状态和扁平列也不变；要重新填充 `_state`，先删掉它和 `_state_mv`。上次填充之后有事件退役时，这一合并对 `_events` 同样成立：提交中留下的每个事件都保持其存储位置的 `event_index`，重新写入的行替换它先前的那一行，带 `FINAL` 的查询既不会看到它移位，也不会把它多算一次。重放替换不掉的是退役事件自己先前写下的行，因为不会再有写入覆盖它：它留在 `_events` 中，直到 `history.ttl` 让它过期，或者你在调高代数之前把 `_events` 和 `_events_mv` 也一并删掉。对历史表，带 `FINAL` 的读取（扁平视图就是这样读的）立刻只数到每个提交和事件一次，不带 `FINAL` 读表则可能在 ClickHouse 合并分片之前数到两次。旧一代的检查点留着，它停放的条目也留着：每个节点首次启动时以旧名字告警它们，`GET /wow/ops/subscriptions` 把它们列为 `orphans`（[改名与回卷](./ops-console#rename-and-rewind)）。这些停放条目属于已清空的目标：在 ops 控制台里跳过它们。调低代数，较高的那一代也会这样显示为遗留，这正是代数只能调高的原因。

**分析目录的数据集，如果它读取的表里有列换了类型**（例如 `Float64` 现在是 `Decimal(76, 38)`），要重新发布之后才能读取。它们的视图是按原来的类型建的，而 ClickHouse 什么也不说：视图给出的值被强制转换成建视图时的类型，0.1 变成 0.09999999999999999；两个小数相乘则超出它们的位数。分析目录读到新表之后，即新表建好后的一个 `refresh-interval`（30 秒）之内，就停止提供这些数据集，并写明换了类型的每一列（[源改变时](../data/datasets#when-a-source-changes)）。在那之前，原来的视图会在新表上给出答案：重建期间请让分析目录的服务保持运行，重新发布之前不要采信这种数据集的任何数字。设了 `wow.analytics.catalog.watch.enabled: false` 时，它完全注意不到类型的改变，重新发布的数据集仍按原来的类型编译：请先打开它。

**你自己建在这种表上的视图**保留着建视图时表中各列的类型，而且没有什么会发现它：ClickHouse 列出的视图列仍是原来的样子，所以分析目录看不到改变。在两个 `Float64` 列上建的 `price * rate`，现在对 `10.5 * 2` 给出 `-2.158…`；读取这个视图的数据集也一样，不论是否重新发布。请重新创建这个视图，并先转换其中的小数（[列与 DDL](#the-columns-and-the-ddl)），再发布读取它的数据集。**切勿把手工视图或自定义分析表建在 Sink 数据库内**：删除或重建 Sink 库时会把库内所有手工对象一并删除，自建视图应放在独立于 Sink 之外的数据库中管理。
