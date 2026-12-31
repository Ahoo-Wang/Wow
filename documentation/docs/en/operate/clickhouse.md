---
title: ClickHouse
description: Write every aggregate's commits to ClickHouse with the warehouse sink, the tables and columns it keeps and their DDL, a cluster's layout, deduplication and retention, the wow_catalog, and serving datasets from it.
outline: deep
---

# ClickHouse

ClickHouse is Wow's built-in analytics warehouse—**no external CDC connector or hand-maintained ETL scripts**. The warehouse sink streams every published aggregate's commits from the event log directly into ClickHouse (sustaining **0 lag through 8,000/s** at ~41 B/row compressed on GCP C3 VMs), derives flat state and event tables automatically, registers schema/access/masking metadata in `wow_catalog`, and powers governed cross-service datasets. Because the log remains the single source of truth, the warehouse can always be dropped and refilled online. This page covers setup, DDL, clustered deployments, deduplication, and dataset serving.

## Connect a service

The server must be ClickHouse 25.3 or later (Wow is tested against ClickHouse 25.3). From 25.3 the server carries a dataset's tenant condition into each merged (`FINAL`) source the dataset joins, so a tenant's query reads that tenant's rows of it; an older server reads the whole source for every query, and Wow probes the server version once on first use, logging a warning without refusing startup if it is older than 25.3 ([Minimum supported environment](./upgrades#minimum-supported-environment)).

Put `wow-clickhouse` on the class path, set `wow.clickhouse.endpoint`, the server's HTTP endpoint, and switch the sink on with `wow.clickhouse.sink.enabled: true`. Writing every event to a warehouse is a cost a service chooses, so the sink is off until that setting says otherwise; neither an endpoint nor a client switches it on. The eShop's ordering service does both in its `clickhouse` profile:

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

`wow.clickhouse.username` (`default`) and `password` sign in, and `wow.clickhouse.database` (`default`) holds the tables. The sink writes every aggregate the Manifest publishes. The datasets are served whenever there is a client, unless `wow.clickhouse.dataset.enabled: false`.

Every client Wow builds sets its TCP connect, pool-checkout and socket read/write timeouts (`connection_timeout`, `connection_request_timeout` and `socket_timeout`) from `wow.clickhouse.operation-timeout` (30 seconds by default, matching the other stores' operation timeouts; a value of zero or below, or above `Int.MAX_VALUE` milliseconds, refuses the start naming the key). Without them, client-v2 defaults `socket_timeout` to `0` (unbounded), so a ClickHouse that stops answering holds the sink's writes and dataset queries past their timeouts. It also bounds idle HTTP connection reuse with `wow.clickhouse.keep-alive-timeout` (`http_keep_alive_timeout`, 5 seconds by default, below ClickHouse's 10-second server `keep_alive_timeout`) and caps total pooled connection lifetime with `wow.clickhouse.connection-ttl` (`connection_ttl`, 1 minute by default), so idle connections expire locally before the server drops them instead of triggering stale-connection retries and endpoint quarantine windows. Each budgeted dataset query also sets a per-request network timeout one second past its `max_execution_time`, so a live server returns `TIMEOUT_EXCEEDED` first while a silent server fails near the query's budget instead of waiting for `operation-timeout`.

The sink and the datasets find their client by one rule: a ClickHouse `Client` bean in the context when there is one, which neither closes; otherwise one of these settings, which each opens and closes with the node. When `wow-clickhouse` is on the class path and `wow.clickhouse.endpoint` is set, the Spring Boot host auto-configures one shared `Client` bean (`wowClickHouseClient`, closed with the context) through `ClickHouseClients.of` unless the application declares its own, so the sink and the datasets share one client automatically. A sink switched on with neither a `Client` bean nor an endpoint fails the start, naming both ways. An application that declares its own `Client` bean directly with `Client.Builder()` must set `setSocketTimeout`, `setConnectTimeout`, `setConnectionRequestTimeout`, `setKeepAliveTimeout` and `setConnectionTTL` on it (or build it through `ClickHouseClients.of(settings)`, which sets all of them from `wow.clickhouse.*`), and its bean wins over the host's. The analytics catalog declares its own shared bean in this way; a `Client` bean alone starts no sink:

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

## The tables

For each aggregate type, named after its context, its aggregate and the table, joined with `__` as in every store's names (`eshop_ordering__order__state`):

| Table | Holds |
| --- | --- |
| `<ctx>__<agg>__state_events` | The base table the sink inserts into: one row per commit, its events and the state after it. Partitioned by the month of the commit, ordered by tenant, aggregate and version |
| `<ctx>__<agg>__state` | The current state of each aggregate, filled by a materialized view from the base table: its columns but the events and the headers, which the history keeps, and the access and flat columns ClickHouse computes from them |
| `<ctx>__<agg>__events` | One row per event, filled by a materialized view |
| `<ctx>__<agg>__state_flat` | A view of the current state with its flat columns, each top-level scalar of the state as a typed column, for analytics tools |

`wow.aggregates.[<context>.<aggregate>].sinks.clickhouse.history.enabled: false` keeps only the current state: the sink then writes `_state` directly, and there is no `_state_events` or `_events`. Turning `history.enabled` back on after the sink has already saved a checkpoint above 0 requires raising `sink.generation` (otherwise the sink refuses to create the missing history tables and materialized views at that generation, and every dataset of the aggregate answers `409` `wow.query.dataset-unavailable`; turning it off and on again over existing tables cannot be detected automatically, so raise `sink.generation` then too). On a query-only node that does not run the sink, when `history.enabled` is left unset, dropping either `_state_events` or `_state_mv` alone still answers `409` while both absent together are read as `history.enabled: false`; set `history.enabled: true` explicitly on query nodes to also catch both history objects dropped together, or `false` if history was turned off later and only one object was dropped by hand. `...history.ttl` keeps the history for a time instead of forever, a duration read as every store option reads one: `7d`, `168h` or `P7D`. Set, changed or unset after the tables exist, it is applied by the next start under `auto`, `ALTER TABLE <db>.<table> MODIFY TTL …` (ClickHouse then applies it to the rows already stored, as a mutation) or `REMOVE TTL`; `validate` refuses the tables until it is, naming those statements.

The tables hold each state and event as written, its [`@Sensitive`](../guide/queries#where-masking-stops) values unmasked: a read through Wow masks what it returns (a dataset the columns that [hold a protected value](../guide/datasets#protection) of the state, and those its declaration marks `sensitive`), but whoever queries the tables directly reads the raw values. The database's grants are the boundary.

## The columns and the DDL

With `wow.clickhouse.ddl: auto`, the default, the sink runs these statements before its first write. They are the tables of the `order` aggregate of a `shop` context in the `default` database, with the history kept without a TTL. A test holds this file to the statements the sink runs, so the page cannot differ from the code:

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

The sorting key is a row's identity: a row with the same key as an earlier one replaces it when ClickHouse merges them.

| Table | Engine | Partitioned by | Sorting key |
| --- | --- | --- | --- |
| `_state_events` | `ReplacingMergeTree` | the month of `commit_time` | `(tenant_id, aggregate_id, version)` |
| `_state` | `ReplacingMergeTree(replacing_order)`: the highest version of a key stays, and of one version's rows the newest access attributes | none | `(tenant_id, aggregate_id)` |
| `_events` | `ReplacingMergeTree` | the month of `commit_time` | `(tenant_id, aggregate_id, version, event_index)` |
| `wow_catalog` | `ReplacingMergeTree(written_at)` | none | `(database, table, fingerprint, writer)` |

An imported history keeps its original commit times, so its commits land in the months they were made, and one insert of the sink may span many of them: its inserts set `max_partitions_per_insert_block = 0`, so a batch is never refused for the number of months it touches.

Each table of an aggregate has `SETTINGS non_replicated_deduplication_window = N`, `wow.clickhouse.sink.deduplication-window`. `...history.ttl` adds `TTL toDateTime(commit_time) + toIntervalSecond(<seconds>)` to `_state_events` and `_events`. Without the history there are `_state` and `_state_flat` alone.

**`_state_events` and `_state`**, one row per commit; `_state` has every column but `headers` and `events`:

| Column | Holds |
| --- | --- |
| `id` | The commit's id, `<aggregate reference>@<version>` |
| `tenant_id`, `aggregate_id` | The aggregate's tenant and id; its context and name are the table's |
| `version` | The aggregate's version after the commit |
| `command_id`, `request_id`, `command_type` | The command that made the commit: its id, its idempotency key and its type |
| `commit_time` | When it was committed, in UTC, to the millisecond |
| `owner_id`, `space_id` | The scope of the aggregate after the commit, empty when none |
| `deleted`, `access` | Whether the aggregate is deleted, and its access attributes at the commit as JSON text, the built-in `owner` and `space` among them: information only in `_state_events`; in `_state` the access columns below are computed from it |
| `correlation_id`, `causation_id` | The root command's id and the direct cause, empty for a command a caller sent directly |
| `headers` | The request facts the command carried, leaving out `remote_ip` and `user_agent` by default (set `wow.clickhouse.sink.include-client-facts: true` to retain them for audit); `_state_events` only |
| `operator_id`, `operator_tenant_id`, `operator_acted_elsewhere` | Who committed it; empty and false when none |
| `events` | The commit's events, each `(name, revision, body, index)`: the body, the event's data, as JSON text, and the event's stored position in the commit, from 0; `_state_events` only |
| `state`, `schema_fingerprint` | The state after the commit as JSON text, and the fingerprint of that JSON's shape, which also names the fields the state was computed without ([Protocols](../reference/protocols#snapshot)); also for an aggregate whose events are published without it (`publishState = false`), since the warehouse is the service's own. A large state takes its space in `_state_events` once per commit: `history.ttl` keeps it for a time only, `history.enabled: false` keeps the current one alone. It takes heap too, once per commit that waits for its insert ([How often the sink inserts](#how-often-the-sink-inserts)) |
| `state_numbers` | The exact text of each top-level number of the state, which `_state_flat` reads exact numbers from |
| `access_as_of` | The version of the aggregate its access attributes are of; 0 in a row without attributes |
| `access_as_of_epoch` | The claim epoch of the access attributes; 0 when no walk claim wrote them |

**`_events`**, one row per event: `event_index` (the event's stored position in its commit, from 1: its `index` in `events` plus 1, which an earlier event of the commit retired later does not change), `event_name`, `event_revision` and `body`, the event's data, with the commit's `id`, `tenant_id`, `aggregate_id`, `version`, `command_id`, `request_id`, `command_type`, `commit_time`, `owner_id`, `space_id`, `correlation_id` and `causation_id`.

**The computed columns of `_state`.** After its stored columns, `_state` has columns ClickHouse computes from them when a row is inserted (`MATERIALIZED`): no insert sets them, and `SELECT *` leaves them out, so name them. Each one's comment keeps a fingerprint of its type and expression (`wow:<fingerprint>`). They are:

- **`replacing_order`**, a `UInt128` computed from `version`, `access_as_of` and `access_as_of_epoch`: which of an aggregate's rows stays when ClickHouse merges them. The newest commit's; of one commit's rows, the one whose access attributes are of the newest version; of those, the one of the highest claim epoch (claims start at 1, beating an unclaimed commit's 0); of two rows with the same `(version, access_as_of, access_as_of_epoch)`, the one inserted last. So attributes of an earlier version or an earlier walk claim never replace newer ones, whatever order the inserts arrive in.
- **an access column per access attribute**, `access_<name>`, read from `access`: the built-in `owner` and `space` first, `Nullable(String)`, then each the aggregate declares, `Nullable(String)`, `Nullable(Int64)` or `Nullable(Bool)` by the attribute's type, or `Array(String)`, `Array(Int64)` or `Array(Bool)` for a multiple one. A row without the attribute has `NULL`, or an empty array. A declared attribute is never named `owner` or `space`, so no two columns share a name. A dataset bound to the aggregate reads its access policy's restriction from these columns ([Datasets](../guide/datasets)).
- **a flat column for each top-level scalar property of the state schema**, in its order, read from `state` (an exact number from `state_numbers`), named and typed as below.

**`_state_flat`** is a view of `_state FINAL`: `id`, `tenant_id`, `aggregate_id`, `version`, `commit_time`, `owner_id`, `space_id`, `deleted` and `access`, then the flat columns:

| The property | Its column |
| --- | --- |
| `string`, an enum | `String` |
| `integer` of `format` `int32` or `int64`: an `Int`, a `Long` | `Int64` |
| any other `integer`: a `BigInteger`, a `ULong` | `Int256` |
| `number` of `format` `decimal`: a `BigDecimal` | `Decimal(76, 38)` |
| any other `number`: a `Double` | `Float64` |
| `boolean` | `Bool` |

A property that admits `null` is `Nullable`. In any other column, a property the state's JSON leaves out, as Jackson leaves out those of an unwrapped member that is `null`, reads as its type's empty value (`''`, `0`, `false`). The column follows the property's type, not how the schema spells it: a type written in place, a `$ref` to a shared definition such as an enumeration the module uses twice, a nullable reference and the properties of an unwrapped member (`@JsonUnwrapped`) all give the same columns. Objects, arrays and values of several types are not columns, nor is a union (`anyOf` or `oneOf` of more than one schema besides `null`), even when each of its schemas is of the same type; read them from `state` with ClickHouse's JSON functions.

**An exact number is stored with its every digit, or its commit is not written.** The scale that `@QueryDecimal` or `@QueryMoney` declares is for display and sets no column. ClickHouse says nothing of a number it does not hold, so the sink looks for one itself and refuses its commit before it sends anything:

- **A `BigDecimal` of more than 29 whole or 38 fraction digits.** Its column would cut the digits, read 0, or, with up to 38 whole digits, let a sum wrap around: of 29, the sum of 2^32 numbers still fits. A property of type `Number` has the same column, and one that holds a double's `NaN` or infinity, which it would read as 0, is refused too.
- **A whole number below -2^63 or from 2^64 on**, written without a fraction and an exponent, **or a number past the range of a double**, wherever in the state it is. ClickHouse's JSON functions read nothing of a text that holds one, so every column read from `state` would be empty. A `BigInteger` reaches the warehouse within these bounds only.

The subscription parks that aggregate at once and goes on with the others. The reason of the parked entry names the property, `state property '<property>' has a number clickhouse does not hold`, and the node's log its commit too. Round such a value where the domain computes it, or hold it as a `String`, then skip the parked entry ([The Ops Service and Console](./ops-console)): a retry meets the same commit again. The warehouse then lacks the commits the entry held back, and shows the aggregate as it was before them until its next commit.

**In SQL of your own, convert a decimal before you compute with it.** ClickHouse does not check the arithmetic of 256-bit decimals: a product or a quotient of two `Decimal(76, 38)` passes their digits and comes out as another number, without an error (`10.5 * 2` is `-2.158…`). Write `multiplyDecimal(a, b)` and `divideDecimal(a, b)`, or convert both to the digits you need, `toDecimal128(total, 4)`. Compare with a decimal, `total = toDecimal256('0.1', 38)`: `total = 0.1` compares doubles and is false. Sums, minima, maxima, additions, and a product with an integer are exact while the result has at most 38 whole digits. A dataset's queries and the expressions of the analytics catalog need none of this: they compute with the double nearest each value.

**A column's name** is its property's. It takes the prefix `state_` when the name is one of Wow's own, or would be without the `state_` it starts with:

- a column `_state` has besides the flat ones: those listed above, and `replacing_order`;
- a name that starts with `access_`, as an access attribute's column does;
- a name that starts with `wow_`, as each column a later version of Wow adds to `_state` does.

So `version` is `state_version`, as in the sample, `state_version` is `state_state_version`, `access_region` is `state_access_region`, and `state_note` keeps its name. Nothing else changes a name: adding a property or an access attribute renames no column.

## Delivered once, read once

The sink is a subscription, so a commit may reach it more than once: a retry, a replay, a hand-over. Two mechanisms keep the warehouse exact:

- Every table remembers its last `wow.clickhouse.sink.deduplication-window` (1,000) insert blocks, so a retried insert is dropped, from the views' tables too.
- Beyond that window, the history tables are `ReplacingMergeTree`s keyed by the aggregate, version and event: a replayed row is merged away, and a read with `FINAL` counts every commit and event once.

## How often the sink inserts {#how-often-the-sink-inserts}

Each insert makes a part in each table it reaches, in every month its commits touch: in the base table `_state_events` and in the two tables the views fill, `_state` and `_events` (one part, in `_state`, without the history). ClickHouse then merges those parts, so what costs it is how many inserts it takes, more than how many rows they carry.

- **One insert at a time per aggregate type on each node**, carrying the commits of every aggregate waiting together, each aggregate's in version order, at most `wow.clickhouse.sink.batch-size` (1,000) records and at most `wow.clickhouse.sink.max-batch-bytes` (16 MiB) of `JSONEachRow` payload. Wide states flush early by byte budget: single-record writes stream directly to ClickHouse, while multi-record batches encode each row once into a chunk buffer bounded by `max-batch-bytes` per aggregate type; a single record larger than `max-batch-bytes` flushes any buffered rows first and inserts on its own.
- **At most one insert a `wow.clickhouse.sink.insert-interval` (`PT1S`)** under load: an insert starts no sooner than that after the previous one started, unless a full batch is waiting, or the commits waiting leave no room for another in the sink's memory (below), and the commits arriving meanwhile join it. A commit reaches ClickHouse at most one interval later than it would unpaced. An idle sink inserts at once, and a backlog, in batches that are full or fill that memory, drains at full speed.
- **The ceiling under load** is therefore the nodes × the aggregate types the sink writes ÷ the interval: three nodes writing one aggregate type insert at most three times a second, nine parts a second. It holds as long as the commits of one aggregate type that a node takes in an interval are fewer than `batch-size` and fit the sink's share of the memory: the maximum heap ÷ 10 ÷ the node's sinks, where a commit takes about 1 KiB and 2 bytes for each character of the JSON of its state and events. On the chart's default heap of 768 MiB with 20 sinks, a share is 3.8 MiB, some 170 commits with a state of 10,000 characters: a node that takes 1,000 of those a second inserts about six times a second. More heap or more nodes bring that back under the ceiling; a longer interval does not.
- **The commits waiting for an insert are held in the heap with their states**, so their memory is bounded, not only their number. The sinks of a node share a tenth of its maximum heap evenly ([What Wow derives](./configuration#what-wow-derives)), each over all the partitions the node runs, retries of parked aggregates included. A sink whose share is taken reads the next state only once an insert returns: the commits wait in their order, and no attempt fails or times out for it. The memory a commit takes is estimated from the length of its JSON, and what the inserts themselves buffer, which `max-batch-bytes` bounds, comes on top.
- **A share can be passed for a moment.** How large a state is shows only once it is read, so a sink keeps room for each by the size of those it read lately, at least a sixteenth of its share. When large states come first, or after small ones, up to 16 of them may be read at once before their size is known; from then on, no more are read than fit. Commits larger than the whole share are written all the same, one at a time once their size is known.
- **For large states, more heap makes larger inserts**, since a share holds few of them: [size the heap](./kubernetes#memory) for it. The number of commits is bounded too: each aggregate type's sink holds up to `wow.subscription.max-in-flight` (1,024) in each partition, and retries as many again. Which bound is met first depends on the share: the 21 partitions of a node among three reach that number only with a share above 21 MiB, however small the states. Keep `batch-size` to no more than `max-in-flight`, since a batch that is not full waits for the interval.
- **Node-wide insert concurrency (`wow.clickhouse.sink.max-concurrent-inserts`)** is `0` (no bound) by default. Set it to a positive integer during large multi-service backfills to cap how many ClickHouse `INSERT` requests run concurrently across all aggregate types on the node. Waiting for a permit counts toward the subscription's handler timeout (`wow.subscription.retry.timeout`, 5 minutes by default), so size it alongside the aggregate count and insert latency.

Without the interval (`0`) the sink inserts as often as an insert returns, each carrying what arrived during the last: in the release drill, thousands of inserts a minute of a few rows each, which a ClickHouse limited to 2 GiB refused under load ([#6494](https://github.com/Ahoo-Wang/Wow/issues/6494)). No memory figure for the paced sink is given here until a drill has measured it.

An insert is one attempt within the subscription's handler timeout, and it may wait up to the interval before it starts: a node refuses to start a sink whose interval is more than half that timeout (`wow.subscription.retry.timeout`, or `wow.subscriptions.[<context>.<name>].retry.timeout`), naming both. The timeout is 5 minutes by default, so an interval above `PT2M30S` needs a longer one. A run waiting for its interval is an attempt in flight too: an interval of `wow.subscription.stalled-after` (1 minute) or more reports the sink's partitions stalled on every run, so raise the sink's `wow.subscriptions.[<context>.<name>].stalled-after` with it. Size the batch so that one insert of it fits the timeout too.

The sink does not use ClickHouse's `async_insert`, and does not need it: it batches its inserts itself. If the sink's user has asynchronous inserts turned on, every insert asks for `wait_for_async_insert = 1` itself, so that ClickHouse answers once the rows are in a part instead of letting the checkpoint pass rows that a failed flush would lose. With asynchronous inserts, the deduplication of a retried insert by its token holds only on replicated tables (`async_insert_deduplicate`); beyond it, the `ReplacingMergeTree` keys merge a replayed row away.

## Schema management

**The sink's tables and views are checked as the node starts**, before the node takes a command or a query, without executing any DDL:
- Under `ddl: validate`, any missing or differing table, view, materialized view, column, engine, or TTL refuses startup, naming every affected sink and table at once. A data table or materialized view dropped after a checkpoint of the current generation advanced above 0 does not refuse startup: the node starts and its sink pauses with `SinkDestinationRemovedException`, as below (any remaining visible table that is incompatible or of another format still refuses startup).
- Under `ddl: auto`, missing tables, missing additive stored or computed columns, differing history TTLs, and replaceable `_state_flat` views are left to `auto`; any existing incompatible or foreign table, view, materialized view, retyped computed column, wrong format comment, or non-`View`, wrong-format, or mismatched current-fingerprint `_state_flat` refuses startup.
- Under `ddl: none`, any existing expected table or view declaring another `wow-sink-format` refuses startup, and differing columns or engines are skipped. Missing base tables are skipped until they are created, except a materialized view (`_state_mv` or `_events_mv`) missing beside an existing `_state_events` table: what is inserted there would never reach the table the view fills, so startup is refused (at checkpoint 0), and so are preparation and writes; once checkpoints advanced, the node starts and its sink pauses with `SinkDestinationRemovedException`, as below.
- When ClickHouse is unreachable, metadata reads fail with `497 ACCESS_DENIED` / `401` / `403` (including grant-hidden tables or `Distributed` local tables lacking `SHOW TABLES` or `SHOW COLUMNS`), or checkpoints cannot be read, startup logs a warning and proceeds without refusing (reporting `DEGRADED` in `sinks` health until ClickHouse or grants recover; under `ddl: validate`, preparation still refuses grant-hidden tables with grant advice).

`wow.clickhouse.ddl` decides what the sink does with its tables at startup, before its first write, and again from time to time: `auto` (the default) creates what is missing and validates the rest; `validate` only checks; `none` creates nothing and checks at startup, before its first write, and again after a missing-table or missing-database error or once a missing `_state_events` is created, that no table or view says another format and that no materialized view is missing beside `_state_events`. A table or materialized view holding log rows (`_state_events`, `_state`, `_events`, `_state_mv`, `_events_mv`) that is dropped once a checkpoint of the current generation has advanced above 0 is never recreated empty by `auto` (neither at start, on recheck, nor on writes or access stamps), and under every `ddl` mode (`none` included) a missing destination table, dropped shard `_local` table behind a `Distributed` table (shard membership is inferred first from local `system.tables` evidence—any resolved `_local` target or local `_state_mv`/`_events_mv` view, remembered while the node runs—falling back to `system.clusters` and `system.macros` only when no local evidence exists, which require `SELECT` grants on those system tables under `select_from_system_db_requires_grant = true` to distinguish a shard from a coordinator-only node after a cold restart with `history.enabled: false` or when every local object is dropped together, and checked via `EXISTS TABLE` on local shards or by matching ClickHouse's `60`/`81` errors and all-missing-sink-table `279` errors against `Distributed` targets for remote shards and coordinator-only nodes), or missing database on a write or access stamp fails with `SinkDestinationRemovedException`, pausing only that partition without isolating runs or parking aggregates and surfacing the failure in health (an insert into `_state_events` succeeds without `_state_mv` or `_events_mv`, so the sink looks for the views itself, as the next paragraph says; grant `SHOW TABLES` on all of the sink's tables—including shard `_local` tables on a cluster—so a dropped downstream table is not hidden behind `ACCESS_DENIED`), and every dataset reading or fed by the missing object (including `_state_flat` and access-bound datasets) answers `409` `wow.query.dataset-unavailable` (including under `ddl: none`, and for any missing sink table on a node that runs no sink; a query-only node without the sink and with `history.enabled` unset still answers `409` when only one of `_state_events` or `_state_mv` is missing, and needs `history.enabled: true` set explicitly only to catch both history objects dropped together, or `false` if history was turned off later and one object was dropped by hand) until `wow.clickhouse.sink.generation` is raised and the nodes restart ([Rebuild the warehouse](#rebuild-the-warehouse)). `_state_flat` and `wow_catalog` hold no rows of the log: `auto` still recreates them (`_state_flat` answers `409` until recreated; a missing `wow_catalog` stops no dataset query). A ClickHouse account granted only `_state_flat` still gets answers (including bound datasets whose access policy columns are inlined in the view), provided `_state_flat` uses `SQL SECURITY DEFINER` over a `FINAL`-capable backing `_state` table: `EXISTS TABLE` on backing objects it cannot see returns `ACCESS_DENIED`, which counts as present and is cached for `wow.clickhouse.dataset.metadata-ttl` (1 minute by default, so newly granted privileges take effect within one TTL), relying on Sink DDL validation (`ddl: auto` or `validate`) or operator DDL (`ddl: none`) to guarantee `_state` supports `FINAL` (grant `SHOW TABLES ON <db>.<ctx>__<agg>__state` — plus `<ctx>__<agg>__state_local` for a `Distributed` `_state` — to let query nodes verify `FINAL` without data access; note that `ddl: auto` replaces `_state_flat` without a `SQL SECURITY` clause when the state schema changes, so operators using `ddl: auto` must reapply `SQL SECURITY DEFINER` after a flat-view replacement). An `INVOKER` view, a hidden dataset table (including non-Sink tables or tables with only `SHOW TABLES`), an intact view, `MaterializedView`, or `Distributed` table whose underlying source table was dropped, a dropped backing `_state`, or a query that must fall back to a `_state FINAL` semi-join answers `409` `wow.query.dataset-unavailable` (for bound datasets that cannot inline access, an unreadable `_state` fails at schema compile time). A table emptied in place or recreated by hand cannot be told apart from a complete one: raise `sink.generation` instead. An altered table fails preparation or writes until it is as the sink expects; repeated preparation refusals back off up to 30 seconds, so writes resume within 30 seconds once the tables are repaired.

**A materialized view dropped (or dropped and recreated) while the sink is writing** is detected after the insert, by whether the view exists and by its UUID, under every `ddl` mode: the write fails and retries. At checkpoint 0, `ddl: auto` recreates the view before the retry, and `validate` and `none` refuse until you create it with the published statements; once checkpoints advanced, a view that is still missing pauses the partition with `SinkDestinationRemovedException`. The records inserted again reach the table the view fills, and the other tables take them once. On a cluster the sink sees only the views of the node it connects to ([Run it on a cluster](#run-it-on-a-cluster)).

Every table and view the sink keeps says the format of the sink's tables in its comment, `wow-sink-format:1`. A table or view the sink expects is the sink's when it exists, has at least the columns above, each of its type, in any order, and says that format: other columns, an operator's own (stored, `MATERIALIZED` or `ALIAS`) or a later version's within the format, are no reason. Otherwise the sink refuses startup (and writes if altered while running), naming each one and what is wrong with it (`<table> is not of format 1`, `<table> has no <column> <type>`, `<table> has <column> <type>, not <type>`). A table is the sink's only when it also keeps its rows as the sink's does: its engine (`ReplacingMergeTree`, with `replacing_order` for `_state`; a `Replicated…` or `Shared…` one is the same engine), its `ORDER BY` and its `PARTITION BY` (`<table> is ordered by (tenant_id), where the Sink orders it by (tenant_id, aggregate_id)`), since a read with `FINAL` counts otherwise under another; a `Distributed` table is checked by the local table it names on the node the sink reaches, and its sharding key must be an accepted deterministic expression referencing columns of the local `ORDER BY` sorting key only. A materialized view (`_state_mv`, `_events_mv`) is the sink's only when its engine is `MaterializedView`, its `TO` clause targets `_state` or `_events` (resolved to the local table when the table is `Distributed`), and its `SELECT` matches the sink's definition (`<view> is a View, where the Sink makes a MaterializedView`, `<view> writes to …, where the Sink writes to …`, `<view> selects (…), where the Sink selects (…)`). `auto` creates what is missing with the comment; of a table that exists, it adds only a column Wow adds within the format, with its default (`ALTER TABLE <db>.<table> ADD COLUMN IF NOT EXISTS <column> <type> DEFAULT <default>`), and the computed columns below, and `validate` names those statements. A table of another format is refused under every mode, `none` included, and left as it is; one that lacks another column of the format or has one of another type is refused under `auto` and `validate`. The tables hold nothing the log does not: drop them, and a new generation of the sink fills them again ([Rebuild the warehouse](#rebuild-the-warehouse)) — unless the table is of a newer format, in which case run the version of Wow that created it. `none` checks at startup, before its first write—and again after a missing-table or missing-database error, or once a missing `_state_events` is created—that no expected table or view declares another format (leaving tables without a format in their comment alone) and that neither `_state_mv` nor `_events_mv` is missing beside `_state_events`, and refreshes `wow_catalog` UUIDs on recovery, while skipping every other schema check, but no write loses a value without a word: every insert sets `input_format_skip_unknown_fields=0` and `input_format_json_ignore_unknown_keys_in_named_tuple=0`, so a field the table has no column for, or no element of its named tuple, refuses the insert, naming the field; the subscription retries it and parks the aggregate in the end. The parked entry's reason names ClickHouse's error code, `com.clickhouse.client.api.ServerException: clickhouse server error code 117`, never the field, since ClickHouse's message may go on to quote the row; the field is in the node's warning of the park, `Subscription wow.clickhouse-sink@2.<aggregate> parks <context>.<aggregate>/<tenant>/<id> from version <n> after <n> attempts.`, whose exception is ClickHouse's message. A column the sink does not write, an operator's own, takes its default.

Raising the generation is the only supported way to fill `_state` again. Do not fill it from `_state_events`: the history keeps what each commit was written with, while an access walk or a later change stamps the current state alone, and a history with a TTL has lost its oldest commits. The replay reads the log, whose streams hold the attributes as stamped.

The sink neither checks nor changes a column's codec, so a table an earlier version created keeps the codecs it was created with. To give it the codecs above, run `ALTER TABLE <db>.<table> MODIFY COLUMN <column> <type> CODEC(<codec>)` for each column, which applies to the parts written and merged from then on, or drop the sink's tables and raise its generation so that it fills them again ([Rebuild the warehouse](#rebuild-the-warehouse)).

During a rolling upgrade, two versions of a service may write two state schemas at once. The flat view keeps the fingerprints of the definitions it was created with in its comment, after the format (`wow-sink-format:1 wow-sink-flat:<fingerprint>,…`), and a writer replaces it only with a newer one, so an older node that restarts does not undo a newer one's view.

When a service rolls back to an earlier state schema (or a later release brings back the same flat columns as an earlier one) after a newer writer replaced `_state_flat` without a removed property or access attribute, the sink still leaves the view as it is. If the view lacks a column that this version's flat view expects, the `sinks` component of `/actuator/health/wow` reports `DEGRADED` naming the view and the missing columns (never failing readiness), and the node logs a warning holding the `CREATE OR REPLACE VIEW` statement with this version's fingerprint last. Run that statement once no node of the other version is running (add `ON CLUSTER '{cluster}'` on a cluster; do not drop the view instead). Health returns to `UP` after the sink's next check: at a restart, or with a write, at most every 15 minutes.

### Upgrade from a release candidate {#upgrade-from-a-release-candidate}

- Before the first node of 10.0.0 starts, drop the tables and views that a pre-release's sink made, `wow_catalog` included. A dataset with `"lineage": "none"` over an old table is no longer refused for its protected values, and would serve them raw.
- Whoever still needs a retired service's tables keeps the old database and gives 10.0.0 a new one (`wow.clickhouse.database`): no running sink writes their rows of `wow_catalog` again, and only those say that an access policy governs them.

### When the state schema changes

`_state` is the sink's when it has at least the computed columns a writer expects, each with its fingerprint. A computed column it does not expect, another writer's, is left as it is.

- **A property or an access attribute added.** `auto` adds its column, `ALTER TABLE <db>.<ctx>__<agg>__state ADD COLUMN IF NOT EXISTS <column> <type> MATERIALIZED <expression> COMMENT 'wow:<fingerprint>' AFTER <the column before it>`, before the flat view selects it. This changes metadata only: a part written before is computed when it is read, until a merge rewrites it, which `_state`'s merges do as rows are written. To compute it in every part at once, run `ALTER TABLE <db>.<ctx>__<agg>__state MATERIALIZE COLUMN <column>`, a mutation, which is optional. With `validate`, the sink refuses startup (and writes if altered while running) and names the statements that add the columns. An older writer finds a column it does not compute, and writes on.
- **A property's type changed** (a field that became nullable, a `Double` that became a `BigDecimal`, a string that became a number). The column is of another definition, and ClickHouse cannot change it without rewriting every row: the sink refuses startup under `auto` and `validate` (and refuses writes if altered while running), naming the column, its type and the one this version computes. A type change cannot roll: the older writers keep writing until they are replaced; then drop the tables and raise the sink's generation ([Rebuild the warehouse](#rebuild-the-warehouse)). A dataset of the analytics catalog that reads such a column is served no more until it is published again ([When a source changes](../data/datasets#when-a-source-changes)).
- **A property removed.** Its column stays, and is still computed on every insert, until you drop it: `ALTER TABLE <db>.<ctx>__<agg>__state DROP COLUMN <column>`, once no writer computes it.
- **An access attribute declared later** has its column at once, but a row keeps the attributes it was written with: an aggregate's newest row has no value of it until the access walk of the new version stamps it, once the last node of the earlier version has stopped ([Replay](./replay#access-attributes)), or until its next commit.

On a cluster, a column is added to the local tables and to the Distributed one, the two statements the sink cannot run itself:

```sql
ALTER TABLE `default`.`shop__order__state_local` ON CLUSTER '{cluster}'
    ADD COLUMN IF NOT EXISTS `weight` Float64 MATERIALIZED JSONExtract(state, 'weight', 'Float64') COMMENT 'wow:<fingerprint>' AFTER `state_version`;
ALTER TABLE `default`.`shop__order__state` ON CLUSTER '{cluster}'
    ADD COLUMN IF NOT EXISTS `weight` Float64 MATERIALIZED JSONExtract(state, 'weight', 'Float64') COMMENT 'wow:<fingerprint>' AFTER `state_version`;
```

`validate` prints the single-node statement with the column's fingerprint, which these take.

## Run it on a cluster

Wow 9.x created its tables `ON CLUSTER '{cluster}'` by default: replicated `_local` tables with a Distributed table in front, sharded by the tenant and the aggregate id. The Wow 10 sink creates single-node tables only. Each statement above runs on the one node the sink's endpoint reaches, and no setting makes the sink write `ON CLUSTER`, a replicated engine or a Distributed table. Generating a cluster's DDL is a candidate for a 10.x release, not part of 10.0. On a cluster, create the tables yourself, with the columns, views and keys above, and have the sink check them.

The sink inserts into and reads its tables by the names above, so those names are Distributed tables, with replicated `_local` tables behind them on each shard. The views run on every node, from their own shard's local tables. These statements are the sink's, written for a cluster that defines the macros `{cluster}`, `{shard}` and `{replica}`, for the same `shop` order:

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

- **Set `wow.clickhouse.ddl: validate`.** The sink then creates nothing, and refuses startup (and writes if altered while running) while a table or view it expects is missing, lacks a column of the format or has one of another type, keeps its rows by another engine, order or partition, defines a materialized view with another engine, target or `SELECT`, or does not say the sink's format, naming it. A `Distributed` table is checked by its local table on the node the sink reaches, its sharding key must be an accepted deterministic expression referencing columns of the local sorting key only, and the materialized views are checked against those local tables; a history TTL that differs is named with the statement on the local table `ON CLUSTER`. The same `Distributed` + `FINAL` rule applies to dataset queries with `"deduplicate": "FINAL"`, to `_state_flat` views and access-policy `_state` reads, and to analytics catalog views: a `Distributed` table over a merging local engine is read through `FINAL` only when its local table is inspectable and its sharding key references columns of the local sorting key only, a `Distributed` table over a plain non-merging storage engine is read directly, and a table of any engine but the `MergeTree` family, `Memory`, the `Log` family, `Distributed` and `View` (such as `Merge`, `Buffer`, `Alias`, `Dictionary` or a table made of a table function, which may read others), any other `Distributed` table (including indirect local engines such as `View`, `MaterializedView`, `Merge`, `Buffer`, `Alias`, or nested `Distributed`), or `_state_flat` over an unsupported `_state` are refused by name (read the underlying table instead). The Distributed tables pass, since ClickHouse reports their columns as their local tables'. The sink reads the format from their own comments, which `AS` does not copy, so the example gives each one its `COMMENT`. `auto` would create what is missing on the one node its endpoint reaches, as a single-node table; `none` checks only that no table or view says another format, and that no materialized view is missing beside `_state_events` on the node the sink reaches.
- **Shard by the aggregate.** The sharding key is `sipHash64(tenant_id, aggregate_id)`, as in 9.x, so all of an aggregate's commits are on one shard: `_state` keeps the highest version of a key, and the history tables merge a replayed row away by their keys, each within a shard.
- **Replicate by one replica per shard.** Set `<internal_replication>true</internal_replication>` on the cluster's shards, as for any replicated table: a Distributed insert then writes one replica of a shard, and the replicas copy it.
- **Watch the materialized views on every shard.** The sink inspects materialized views on the node it connects to, and a coordinator-only node holds none, so a `_state_mv` or `_events_mv` dropped solely on a remote shard is not detected by the sink: inserts routed to that shard's `_state_events_local` will not populate its `_state_local` or `_events_local`, and no write fails. If that happens, drop the view `ON CLUSTER` and create it again `ON CLUSTER`, then raise `wow.clickhouse.sink.generation` to rebuild from the log ([Rebuild the warehouse](#rebuild-the-warehouse)). Do not create it on that shard alone, where it would get a UUID of its own; `CREATE … IF NOT EXISTS … ON CLUSTER` without the drop does just that, since the other nodes keep the view they have. Create the views `ON CLUSTER`, as above, so that a view has one UUID on every node: behind an endpoint that balances over several nodes, a view created on each node by hand looks recreated whenever another node answers, and writes fail and retry.
- **Insert synchronously.** By default ClickHouse answers an insert into a Distributed table once the rows are on the receiving node's disk, and sends them to the shards afterwards. The sink takes an answer as the commit being in the warehouse, and moves its checkpoint on. Make the sink's user insert synchronously, which answers once the shards have the rows:

  ```sql
  CREATE SETTINGS PROFILE IF NOT EXISTS wow_sink ON CLUSTER '{cluster}' SETTINGS insert_distributed_sync = 1 TO wow;
  ```

  `wow` is the user in `wow.clickhouse.username`.

- **Stale replicas.** The access walk writes back what it reads of `_state`, and the check for a restored event log looks for the newest row a table holds, so through a `Distributed` table both reads take no replica more than a second behind: the sink sends `max_replica_delay_for_distributed_queries = 1` and `fallback_to_stale_replicas_for_distributed_queries = 0`, and its user must be allowed to change both. While every replica of a shard lags further, ClickHouse answers `369` (`ALL_REPLICAS_ARE_STALE`), which counts as unavailable: the sink waits and retries, and parks nothing.
- **Deduplication.** `non_replicated_deduplication_window` does not apply to a replicated table, whose counterpart is `replicated_deduplication_window`; the example sets it to the sink's default. `wow.clickhouse.sink.deduplication-window` sets the tables the sink creates only.
- **The flat view** is the sink's statement with `ON CLUSTER`. Its columns, and `_state`'s computed ones, come from the aggregate's state schema and access attributes: to get the statements for another aggregate, let the sink create them once against a single-node ClickHouse, and read `SHOW CREATE TABLE <ctx>__<agg>__state` and `SHOW CREATE VIEW <ctx>__<agg>__state_flat`. The Distributed `_state` takes the computed columns from `_state_local` by `AS`, and reads them from the shards by name.
- **`wow_catalog`** is not in the example. The analytics catalog reads it, and the sink writes it through the node its endpoint reaches. Without it the sink logs the failed write and goes on; to use the catalog, create it from the statement above where the sink and the catalog both reach it.
- **`GLOBAL` semi-joins and joins.** Dataset access semi-joins emit `GLOBAL IN` (with `allow_push_predicate_ast_for_distributed_subqueries = 0`), and analytics catalog views emit `GLOBAL INNER JOIN` and `GLOBAL LEFT JOIN` unconditionally (`ARRAY JOIN` stays plain). On multi-shard `Distributed` tables this avoids ClickHouse error `288` (`DISTRIBUTED_IN_JOIN_SUBQUERY_DENIED`) and prevents remote shards from silently evaluating a node-local right-hand table or same-named shard-local `_state` copy; on single-node tables ClickHouse ignores `GLOBAL` at planning time while preserving primary-key pruning. For a `Distributed` subject, the initiator materializes the semi-join set or right-hand join side in memory and ships it to every shard (counted against the initiator's memory budget, without enforcing `max_rows_to_transfer` on that transfer, including during `LIMIT 0` `describe` planning over a bare `Distributed` subject), so size initiator memory for the right-hand side of wide-table joins and access sets. Disabling AST pushdown is required through at least ClickHouse 26.8 LTS (where lazily connected shards still evaluate pushed `GLOBAL IN` subqueries locally without shipping the initiator's external table): direct `Distributed` tables and local tables keep full filter pushdown, while a **view over a `Distributed` table** queried with a semi-join streams unfiltered remote shard rows to the initiator before filtering (measured `1 -> 100` shard `read_rows` on a 100-row filtered shard). When upgrading, republish existing joined analytics catalog datasets so their views pick up `GLOBAL` joins, and ensure locked ClickHouse user profiles allow changing `allow_push_predicate_ast_for_distributed_subqueries`.

## Commands are not written

Wow 9.x's BI sync also created a table of commands, `<ctx>_<agg>_command`, filled from the command topic. Wow 10 writes no command to ClickHouse: the sink copies commits, so a command that was rejected, or changed nothing, leaves no row. What a commit keeps of its command is in `_state_events`: `command_id`, `request_id` and `command_type`; the operator in `operator_id`, `operator_tenant_id` and `operator_acted_elsewhere`; `correlation_id` and `causation_id`, which for a saga's command is the commit it handled; the request facts in `headers`; and the events the command produced, with their bodies. The command's body is not kept. For a history of commands:

- **Read it from the commits**, for which command changed an aggregate, when, and for whom:

  ```sql
  SELECT version, command_type, commit_time, operator_id, request_id
  FROM shop__order__state_events FINAL
  WHERE tenant_id = 't1' AND aggregate_id = 'order-1'
  ORDER BY version
  ```

- **Put into the event what an audit needs of the command.** A command's business data reaches an event's body, which `_events.body` keeps per event.
- **Read rejections where they happen**, not in the warehouse: `wow.command.rejections` counts them and the rejection log lists them ([Health, Metrics and Tracing](./observability)).

## wow_catalog

The sink appends one row per table it keeps to the database's `wow_catalog`, from the Manifest rather than from the table's name: the table and its role (`state_events`, `state`, `events`, `state_flat`), the service, context and aggregate it belongs to, the aggregate's ownership and the columns of its tenant, owner and space, its sensitive values and references by path (a schedule's command among the sensitive ones, whole: `body.command` of `_events`, `events.body.command` of `_state_events`, since any command may be scheduled), its events' revisions, the expected columns and their ClickHouse types (`columns`), whether an access policy of the aggregate decides its rows (`access`: `policy` or `default`, as the service's access policies say; only `default` reads as ungoverned, any other value as a policy's), and the sub-paths the state and event schemas declare inside its JSON document columns (`declared_paths`, `{key}` for a typed map's values; open objects declare no sub-paths below themselves), plus declared JSON sub-path types and array depths (`path_types`) on `state` tables. Analytics tools and the analytics catalog read it to know what a table holds and how to scope and mask it; the catalog adopts a trusted writer's row when every column it lists exists on the table with the same type (in any order; a row listing no columns is refused), binds only columns listed by the adopted row and declared sub-paths of its document columns, reads a table whose aggregate has a policy under that policy ([Datasets](../data/datasets#define-a-dataset)), takes a row of a `format` it does not support as a policy's and never adopts it, and keeps a superseded release's late row from restoring a differing access rule until the service's running nodes agree. Running sinks periodically refresh their `wow_catalog` rows so active nodes keep `written_at` current. A failed write to it is logged and never fails the sink; instead, the sink retries in the background with backoff until every table is described and reports the `sinks` health component as `DEGRADED` (never `DOWN`), naming the undescribed tables and either the columns `wow_catalog` lacks or the failure's exception class ([Health](./observability#health)). Where `wow_catalog` lacks columns under `ddl: validate` or `none`, the warning gives the `ALTER TABLE` statements that add them; once added, the background retry writes the rows without waiting for a new commit. A database without `wow_catalog` (`UNKNOWN_TABLE`) stays `UP` and is not retried.

**A node whose sink feeds the analytics catalog runs a query engine.** Only a node with one knows the service's access policies: a sink on a node without it leaves `access` empty, which reads as a policy's, so no dataset of the catalog reads a table only such nodes write. With a query engine the row says `default` or `policy`.

`writer` is the account that inserted a row. The constraint `writer_is_the_account` refuses an insert that states another, and `writer` is part of the table's key, so a row replaces only an earlier one of the same account. **Grant `INSERT` on `wow_catalog` to the sinks' accounts alone.** That grant is the boundary: the table does not guarantee the writer, and an account that holds it is as trusted as every writer the analytics catalog trusts. Grant the analytics catalog's account `SELECT` on `<db>.wow_catalog` for every configured database (even databases without a `wow_catalog` table) so it can distinguish a grant-hidden table from an absent one; without it, syncing and insert-grant auditing refuse that database rather than treating `wow_catalog` as absent. The catalog warns of other accounts that hold `INSERT`, when it may read the grants ([The Analytics Catalog and Its Console](./analytics-catalog-console)).

Do not drop the table to have it created again: the rows of tables no running sink keeps, such as a retired service's, are written by nobody again, and with them goes what they say of an access policy.

On a cluster, keep one `ReplacingMergeTree` or `ReplicatedReplacingMergeTree` that the sinks and the analytics catalog both reach: the catalog does not read a `Distributed` one.

## Datasets

A service declares datasets over its tables (`META-INF/wow/dataset/<context>.<dataset>.json`), which the node queries in ClickHouse: the ordering's sales dataset over its orders. `wow.clickhouse.dataset.enabled` serves them, on by default; `wow.clickhouse.dataset.settings.<name>` sets the ClickHouse settings every dataset query runs under, such as `max_memory_usage`. Only the resource settings listed below are accepted, none of which changes what a query answers; another one, whatever its value, is refused: the node does not start, and the failure names the setting. The execution time is not among them: it comes from each query's budget. A query over a limit fails instead of answering part of the result, whether the limit is set here or in the profile of the ClickHouse user; the reads of a table's columns run under the limits too. A performance setting that changes no answer belongs in the settings profile of the ClickHouse user, which the server's administrator holds. Some settings let a read with `FINAL` answer a row that was replaced: those that leave rows out of the merge (`use_skip_indexes_if_final`, `do_not_merge_across_partitions_select_final`, `optimize_move_to_prewhere_if_final`), an overflow mode other than `throw`, and `use_query_cache`. The dataset queries and the sink's reads of `_state` send each at its safe value whatever the profile says (and dataset access semi-joins also send `allow_push_predicate_ast_for_distributed_subqueries = 0`), and their `system.*` metadata reads also send `final`, `limit`, `offset`, `additional_result_filter`, the overflow modes and `use_query_cache` at their safe values, so the user must be allowed to change them, and on a cluster the shards' user too. A `FINAL` read then uses no skipping index. The analytics catalog sends the same metadata settings when it reads `wow_catalog`, `system.*` and dataset views, and with them `additional_table_filters` and `output_format_json_named_tuples_as_objects`; its user must be allowed to change these too, or its reads fail. `wow.query.dataset.max-concurrent` bounds how many run at once, so analytics queries cannot take a warehouse the sink is writing to.

The settings a dataset query may run under:

- memory, and what spills to disk: `max_memory_usage`, `max_memory_usage_for_user`, `memory_overcommit_ratio_denominator`, `memory_overcommit_ratio_denominator_for_user`, `memory_usage_overcommit_max_wait_microseconds`, `max_bytes_before_external_group_by`, `max_bytes_ratio_before_external_group_by`, `max_bytes_before_external_sort`, `max_bytes_ratio_before_external_sort`, `max_temporary_data_on_disk_size_for_query`, `max_temporary_data_on_disk_size_for_user`;
- the rows, bytes, partitions and columns of one query: `max_rows_to_read`, `max_bytes_to_read`, `max_rows_to_read_leaf`, `max_bytes_to_read_leaf`, `max_rows_to_group_by`, `max_rows_to_sort`, `max_bytes_to_sort`, `max_rows_in_distinct`, `max_bytes_in_distinct`, `max_rows_in_set`, `max_bytes_in_set`, `max_rows_in_join`, `max_bytes_in_join`, `max_rows_to_transfer`, `max_bytes_to_transfer`, `max_result_rows`, `max_result_bytes`, `max_partitions_to_read`, `max_columns_to_read`, `max_temporary_columns`, `max_temporary_non_const_columns`, with their overflow modes (`read_overflow_mode`, `read_overflow_mode_leaf`, `group_by_overflow_mode`, `sort_overflow_mode`, `distinct_overflow_mode`, `set_overflow_mode`, `join_overflow_mode`, `transfer_overflow_mode`, `result_overflow_mode`) as `throw` only;
- threads, bandwidth and concurrency: `max_threads`, `max_final_threads`, `max_execution_speed`, `max_execution_speed_bytes`, `max_local_read_bandwidth`, `max_local_write_bandwidth`, `max_remote_read_network_bandwidth`, `max_remote_write_network_bandwidth`, `max_network_bandwidth`, `max_network_bandwidth_for_user`, `max_network_bandwidth_for_all_users`, `max_network_bytes`, `max_concurrent_queries_for_user`, `max_concurrent_queries_for_all_users`, `priority`, `workload`.

**Cancelling a dataset query** (the client disconnects, or the query times out) sends `KILL QUERY WHERE query_id = {id:String} ASYNC`, so that ClickHouse stops the statement at once. The ClickHouse account that runs the dataset queries needs these grants for it:

- `GRANT SELECT ON system.processes TO <account>`, which `KILL QUERY` reads to find the query;
- `GRANT KILL QUERY ON *.* TO <account>` as well, only where the ClickHouse server's RBAC policy requires it.

The sink and the datasets sign in with the same `wow.clickhouse.username`, so a per-service account granted only what the sink needs is affected too while `wow.clickhouse.dataset.enabled` is on. The grants are optional. Without them, on the first `497` (`ACCESS_DENIED`) Wow logs a single `WARN` and skips every later `KILL QUERY`, so that `system.query_log` is not flooded; server-side cancellation then continues to rely on `cancel_http_readonly_queries_on_client_close = 1`, which every dataset query sends, and on the query's own `max_execution_time`. Restart the node after granting them: it sends no `KILL QUERY` again until then.

While ClickHouse cannot be reached or cannot take writes (a refused or timed-out connection, too few live replicas), a dataset query answers `wow.storage.unavailable` with 503 and `Retry-After`, and the sink's subscription pauses its partition until ClickHouse is back, without parking an aggregate. While it is at capacity (too many queries at once, no free connection), queries answer the same, and the sink throttles its partition and retries with backoff, parking an aggregate only once its backpressure budget, `wow.subscription.backpressure.max-attempts`, is spent.

## Rebuild the warehouse

The sink is a subscription with checkpoints of its own, so the warehouse is never the only copy of anything: a new generation of the sink fills it again from the log, from the beginning.

Before starting and before writing, the sink checks the newest row of `_state_events` (when history is enabled) and `_state` against the event log under every `ddl` mode. When the event log has been restored to an earlier backup while ClickHouse still holds later or diverged commits, startup is refused (or preparation pauses with `ClickHouseStateAheadException` if ClickHouse or the log was unreachable at startup) until you drop the aggregate's ClickHouse tables and views **and** raise `wow.clickhouse.sink.generation` (raising generation alone is not enough while stale tables remain). Grant the sink account `SELECT` on `_state` (and `_state_events` when history is enabled) so this check can run. What it cannot check falls into two kinds:

- **It never will**: an account without `SELECT`, a cap of the settings profile on the data a query may read (`158` `TOO_MANY_ROWS`, `307` `TOO_MANY_BYTES`, `396` `TOO_MANY_ROWS_OR_BYTES`), or incompatible `ddl: none` columns. The table settles as uncheckable: it blocks neither startup nor writes, and is reported under `sinks` health (`restoreCheck`, `DEGRADED`, without affecting readiness).
- **It may next time**: a limit on time or memory (`159` `TIMEOUT_EXCEEDED`, `160` `TOO_SLOW`, a per-query or per-user `241` `MEMORY_LIMIT_EXCEEDED`), which says how busy ClickHouse was. Startup warns once and proceeds, but preparation does not settle: it fails with `StorageUnavailableException`, so the partition pauses, writes nothing, and checks again on each retry until the table is proven to be aligned with the log. If it keeps failing, raise `max_execution_time`, `max_memory_usage` and `max_memory_usage_for_user` of the sink's account.

To fill the warehouse again:

1. Wait until `wow.access.walk.pending` reads `1` for none of the aggregate types the sink writes. When that cannot wait, stop every node and start them all in step 4 instead of rolling them; if a node of an older access schema ran beside the walk, raise the access revision with it ([Access attributes](./replay#access-attributes)).
2. Drop the sink's tables and views ([The tables](#the-tables)) of the aggregate types to fill again, or the sink's database.
3. Set `wow.clickhouse.sink.generation` to one more than the highest generation that ever ran, which may be higher than the value set now (`GET /wow/ops/subscriptions` lists it under `orphans`). The default is 2, so the first raise is 3. Rename every `wow.subscriptions.[…wow.clickhouse-sink@<n>.<aggregate>]` key with it: one left under the old generation's name refuses the start.
4. Roll the nodes.

The sink then runs as new subscriptions, `wow.clickhouse-sink@<n>.<aggregate>`, one for every stream it writes, and writes each from the beginning of the log; under `ddl: auto` it creates its tables again before its first insert, whereas under `ddl: validate` you must create the replacement empty tables and views before rolling the nodes (since the new generation starts at checkpoint 0, startup refuses missing tables). Only raise the generation: a lower one resumes that generation's checkpoints, and what was dropped is not written again. While the nodes roll, the old generation and the new one both write, which the tables absorb as they absorb a replay: their `ReplacingMergeTree` engines, keyed by a commit's `ref@version`, keep each commit once. Raised without dropping the tables, the new generation writes every commit again, and the tables merge the second copy away. That does not refresh a row of `_state` the access walk stamped, which stays over its commit's row written again, state and flat columns included: to fill `_state` anew, drop it and `_state_mv` first. The merge holds for `_events` too when an event has been retired since the last fill: each event left in its commit keeps the `event_index` of its stored position, so its row written again replaces the one before it, and a `FINAL` query neither sees it moved nor counts it twice. What the replay does not replace is the row the retired event itself left, which nothing writes again: it stays in `_events` until `history.ttl` expires it, or until you drop `_events` and `_events_mv` as well before raising the generation. Of the history, a read with `FINAL`, as the flat views read, counts each commit and event once at once, while a read of a table without `FINAL` may count one twice until ClickHouse merges its parts. The old generation's checkpoints stay, and so do the entries it parked: each node warns of them at its first start under the old name, and `GET /wow/ops/subscriptions` lists them as `orphans` ([Rename and rewind](./ops-console#rename-and-rewind)). Those parked entries belong to a destination that was emptied: skip them in the ops console. A lowered generation shows the higher one as an orphan the same way, which is why the generation is only raised.

**Datasets of the analytics catalog over a table whose columns changed type**, a `Float64` that is a `Decimal(76, 38)` now, are published again before they are read. Their views were made for the former type, and ClickHouse says nothing: it casts what such a view gives to the type it was made with, 0.1 to 0.09999999999999999, and computes past the bits of two decimals. The catalog ends their serving, naming each column that changed, once it has read the new table, within its `refresh-interval` (30 seconds) of the table being made ([When a source changes](../data/datasets#when-a-source-changes)). Until then a former view answers over the new table: keep the catalog's service running through the rebuild, and trust no figure of such a dataset before it is published again. With `wow.analytics.catalog.watch.enabled: false` it notices no change of a type at all, and compiles a dataset you publish again for the former types: switch the watch on first.

**A view of your own over such a table** keeps the types the table's columns had when you made it, and nothing finds it: ClickHouse goes on listing its columns as they were, so the catalog sees no change. A `price * rate` made over two `Float64` columns now gives `-2.158…` for `10.5 * 2`, and so does a dataset that reads the view, published again or not. Create the view again, with its decimals converted ([The columns and the DDL](#the-columns-and-the-ddl)), before you publish the datasets that read it. **Do not place manual views or analytical tables inside a Sink database**: dropping or rebuilding the Sink database drops everything inside it; keep custom SQL views in an independent database managed outside the Sink.
