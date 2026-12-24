---
title: 从服务发布数据集
description: 在一个文件中基于服务的数仓表声明数据集，把它的行限定给调用方，为字段脱敏，并像快照模型一样查询它。
outline: deep
---

# 从服务发布数据集

数据集是一张用于分析的只读表，基于服务的数仓表声明，像快照模型一样查询：过滤、分组和指标，限定在调用方的作用域内。服务在文件中声明它自己的数据集；分析目录则定义跨服务的数据集。本页声明一个数据集。

## 声明数据集 {#declare-a-dataset}

数据集是一个名为 `<context>.<dataset>.json` 的 JSON 文件，位于类路径的 `META-INF/wow/dataset/` 下。数据集文件格式在 10.0 中为实验性：10.x 的次版本可能改动其键或结构。eShop 的 ordering 服务基于它订单的 ClickHouse 视图声明它的销售数据：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/META-INF/wow/dataset/eshop-ordering.sales.json -->

```json
{
  "title": "Sales",
  "identity": "id",
  "eventTime": "commit_time",
  "scope": { "tenant": "tenant_id", "owner": "owner_id", "space": "space_id" },
  "storage": { "table": "eshop_ordering__order__state_flat" },
  "fields": {
    "id": { "types": ["string"], "nullable": false, "description": "The commit of the order's current state: ref@version." },
    "tenant_id": { "types": ["string"], "nullable": false },
    "aggregate_id": { "types": ["string"], "nullable": false, "description": "The order's id." },
    "owner_id": { "types": ["string"], "nullable": false, "description": "The buyer whose checkout the order is: its owner." },
    "space_id": { "types": ["string"], "nullable": false },
    "version": { "types": ["integer"], "nullable": false },
    "commit_time": { "types": ["string"], "semantic": { "type": "temporal-date" }, "nullable": false },
    "deleted": { "types": ["boolean"], "nullable": false },
    "status": { "types": ["string"], "nullable": false, "description": "SUBMITTED, AWAITING_VALIDATION, STOCK_CONFIRMED, PAID, SHIPPED or CANCELLED." },
    "totalAmount": { "types": ["decimal"], "nullable": false, "description": "The order's total: each line's unit price times its quantity." }
  }
}
```

| 属性 | 声明 |
| --- | --- |
| `title` | 数据集叫什么 |
| `identity` | 在租户内标识一行的列：id 过滤的目标，也是每个列表、分页和游标在租户列之后的决胜排序列，所以不能是敏感列（[见下文](#protection)） |
| `eventTime` | 相对时间过滤默认读取的列，也是 FIRST 和 LAST 指标的排序依据：同样不能是敏感列 |
| `scope` | 每一行的租户、所有者和空间所在的列：只有作用域包含某一行的调用方才能看到它。改用 `"tenantless": true` 则声明一张没有租户列的表：它的每一行都属于默认租户，由该租户的调用方读取；ClickHouse sink 写的每张表都有租户列 `tenant_id`，所以基于它的 tenantless 数据集，或指明别的租户列的数据集，会被拒绝（[见下文](#protection)）。`access` 指明每一行属于哪个聚合，此时由该聚合的访问策略决定能读哪些行（[见下文](#rows-of-an-aggregate-with-an-access-policy)） |
| `storage` | 后端的绑定：在 ClickHouse 上，是它读取的 `table` 以及可选的 `deduplicate`（默认为 `"NONE"`，或在合并类 MergeTree 引擎，或本地引擎为合并类且分片键仅引用本地排序键列的 `Distributed` 表上设为 `"FINAL"`）。`<ctx>__<agg>__state` 是 `ReplacingMergeTree`，因此直接基于 `_state` 声明却不写 `"deduplicate": "FINAL"` 的数据集，在 ClickHouse 合并分区之前会读到每次提交尚未合并的所有行；优先使用已经按 `_state FINAL` 读取且无需 `deduplicate` 的 `<ctx>__<agg>__state_flat`，或在 `_state` 上设置 `"deduplicate": "FINAL"` |
| `lineage` | 它的保护从哪里来：`source`（默认）或 `none`（[见下文](#protection)） |
| `fields` | 每一列：它的 `types`、`nullable`、可选的 `semantic` 类型、`enum` 值和 `description`。状态里的 `BigDecimal` 是 `decimal` 列，`BigInteger` 是 `integer` 列，每一位都保留（[ClickHouse](../operate/clickhouse#the-columns-and-the-ddl)）；ClickHouse 答复的小数不带末尾的零，`2.50` 答 `2.5` |

字段也可以用 `"sensitive": {"level": "confidential", "keepSuffix": 4}` 声明自己的脱敏方式，只能比它的来源更严（[见下文](#protection)）。把 `keepSuffix` 换成 `"redact": true`，答复就是 `null`；保密级别的数字这样脱敏，因为它没有可以保留一部分的文本。

工作目录中 `<wow.query.dataset.config-directory>/wow/dataset/`（默认 `config/wow/dataset/`）下的文件，优先于类路径上的同名文件，所以运维人员不用重新构建就能调整一个数据集。

## 保护跟随来源 {#protection}

数据集的列按它的来源受保护，无论数据集是否把它声明为 `sensitive`。当表是 ClickHouse sink 为本服务 Manifest 中某个聚合写的表时，持有状态标为 [`@Sensitive`](./queries#describe-what-types-cannot) 的值的列，在每个结果里都被脱敏，比较时也像状态读取那样受限：`CONFIDENTIAL` 的列不能按值过滤或排序。Wow 用 sink 写 `wow_catalog` 行时的同一个函数、从同一份 Manifest 读出这份保护，所以数据集里从不另存一份。

| 表 | 它受保护的列 |
| --- | --- |
| `<ctx>__<agg>__state_flat` | 状态属性带 `@Sensitive` 的每个扁平列，按状态的方式脱敏 |
| `<ctx>__<agg>__state` | 同样的扁平列；以及 `state`、`state_numbers` 列，即含有受保护值的文档 |
| `<ctx>__<agg>__state_events`、`<ctx>__<agg>__events` | `state`、`state_numbers`、`events` 和 `body` 列，即含有受保护值的文档 |
| `<ctx>__<agg>__state_mv`、`<ctx>__<agg>__events_mv` | 同 `_state` 和 `_events`：这两个视图填充并读作这两张表 |

- **声明只能收紧。** 字段可以声明 `sensitive`：级别更高，或者脱敏后保留的部分更少，就按声明脱敏。比来源更松的声明（级别更低，或保留得更多）会被拒绝，节点不会启动；错误信息指明状态里的路径。服务自己的数据集没有审批人，所以放宽保护就是修改状态上的 `@Sensitive`，随代码评审。需要降低保护的数据集应放在[分析目录](../data/datasets#sources)里。
- **身份列和事件时间列从不受保护。** 数据集按原值比较这两列：`identity` 用于 id 过滤，并在租户列之后作为每个列表、分页和游标的决胜排序列；`eventTime` 是 FIRST 和 LAST 指标的排序依据。数据集的 `identity` 或 `eventTime` 指向它声明为 `sensitive` 的列（无论哪个级别）、来源所保护的列，或其内部或上层有敏感字段的列，都会被拒绝，节点不会启动；错误信息指明该列、它的角色以及那个敏感字段。应用的 `QuerySchemaSource` bean 若保护了这两列之一，该数据集的每个查询都会以 `500 wow.query.failed` 失败，并指出该列。请改用不持有敏感值的列。分析目录同样拒绝这样的定义（[数据集与分析目录](../data/datasets)）。
- **受保护的租户列仍决定次序。** 身份只在租户内唯一，所以跨租户的列表和分页在并列的行之间还按租户列排序，`any`、`first` 和 `last` 也按它选取，即使声明、来源或数据集策略保护了这一列。它的原值不会显示；指明它的过滤或排序像对任何受保护的列那样被拒绝，游标也被拒绝，因为位置里持有它的值。但并列的行的次序仍会让跨租户读取的调用方看出哪些行属于同一个租户。
- **不读文档列。** 字段只能整列脱敏，不能只遮其中一个值，所以读取含有受保护值的文档列的数据集会被拒绝。请从这个值自己的列读它，即 `_state_flat` 里的那一列。
- **每个聚合的事件里都可能有调度的命令。** 调度事件（`wow.schedule.ScheduleSet`）完整地持有它将发送的命令，而任何决策都可以调度任何命令，包括其他上下文的命令，因此没有哪个 schema 能限定它持有什么。所以 `_state_events` 的 `events` 文档和 `_events` 的 `body` 文档始终持有受保护的值（`confidential`），读取其中任一列的数据集都会被拒绝，无论该聚合的状态和事件持有什么。
- **不是状态的表要声明 `"lineage": "none"`。** 运营方自己的视图、关联的结果、别的服务的表或非 Wow 服务的表里有什么，Wow 无从得知。基于这类表的数据集要声明 `"lineage": "none"`，这是作者的断言：这张表里没有状态标为 `@Sensitive` 的值；这样的数据集只按它声明的 `sensitive` 脱敏。对于 sink 写的表，Wow 能够分辨，因此在有受保护列的这类表上声明 `none` 会被拒绝，节点不会启动。只有当数据集后端从服务的 Manifest 读取 sink 的表时，Wow 才能分辨一张表里有什么，例如 Manifest 是应用的资源时的 ClickHouse 后端。没有 Manifest，或使用应用自己的数据集绑定时，基于 sink 表的 `none` 数据集按声明提供，这里以及下文的作用域与绑定检查都不会进行，节点会记录一次日志。没有这一声明时，数据集以不可用状态提供：它的查询答 `409 wow.query.dataset-unavailable`，节点启动时在日志里写明原因。

## 有访问策略的聚合的行 {#rows-of-an-aggregate-with-an-access-policy}

如果数据集的每一行都属于某一个聚合，就在作用域里指明这个聚合，以及存放每行聚合 id 的列：

<!-- sample: fragment -->

```json
"scope": { "tenant": "tenant_id", "access": { "aggregate": "shop.order", "id": "order_id" } }
```

该聚合有访问策略时（[编写访问策略](./ownership#write-an-access-policy)），由策略的 `read` 决定能读哪些行，取代所有者和空间列：

- **按聚合现在的样子。** 调用方能读某行所属聚合现在的样子时，这一行才显示，与这一行写入时记录了什么无关。在 ClickHouse 上，用的是 Sink 写入的数据库里 `<context>__<aggregate>__state` 中该聚合最新一次提交的属性，所以转移或属性变更会在 Sink 写入那次提交之后反映到数据集里。服务的后续版本新声明的属性，在该版本的 Sink 启动时就在 `_state` 上有了它的列（`access_<name>`），但每一行保留写入时的属性，所以该聚合最新一行里没有它的值，直到旧版本的最后一个节点停下之后，该版本的访问遍历为这一行盖章（[重放](../operate/replay#access-attributes)），或直到聚合的下一次提交。
- **一个聚合的行要么全显示，要么全不显示。** 策略的整个谓词按聚合判定，从不按某一行自己的列判定；数据集的每种操作（列表、分页、计数、聚合）读到的都是同样的行。
- **没有属性，就没有行。** 数仓里没有某个聚合的属性时，对受策略限制的每个调用方，这个聚合的行都隐藏：Sink 还没写入的聚合。对某个调用方授予全部聚合的策略，让它读到所有行。
- **服务与受信任代码。** 以服务自身身份读取的服务，以及受信任的进程内代码，不受访问策略约束，只受租户限制，与任何查询一样。

id 列是 `String` 列，聚合必须是本服务的聚合：绑定到本服务没有的聚合的数据集会被拒绝。对于 ClickHouse sink 写的表，在节点知道它的情况下（[保护](#protection)），绑定该表的聚合时要指明它的 id 列 `aggregate_id`：别的列会按另一个聚合的属性读取每一行，因此会被拒绝。基于按访问策略读取的聚合的表的数据集，要绑定到这个聚合：不绑定任何聚合或绑定到别的聚合的数据集会绕过该策略读取这些行，因此会被拒绝，节点不会启动。这样的聚合是指：服务的策略中有它的策略（节点承载该聚合，或策略指明了它 `accessPolicy(aggregate = …)`），或者其 Manifest 声明了访问属性。绑定之后，只有承载该聚合的节点才提供它，不承载它的节点在拒绝时会说明这一点。对于节点不承载、没有声明属性、且节点持有的策略都没有指明的聚合的表，节点看不到它的策略，绑定与否由作者声明。没有访问策略的聚合，其行仍由所有者和空间列决定，与任何数据集一样。

## 行从哪里来 {#where-the-rows-come-from}

装配了数据集后端时才提供数据集：ClickHouse 的后端，类路径上有 `wow-clickhouse`，并设置了 `wow.clickhouse.endpoint` 或声明了 ClickHouse `Client` bean；或 PostgreSQL 的后端，有 `wow-postgres` 和 `DataSource` bean，并设置了 `wow.postgres.dataset.enabled: true`。ClickHouse Sink 由 `wow.clickhouse.sink.enabled: true` 开启，它把每个发布的聚合的提交写入数据集所读取的表，例如 `<context>__<aggregate>__state_flat`，即以状态的标量字段为列的当前状态（[ClickHouse](../operate/clickhouse)）。

## 查询它 {#query-it}

| 请求 | 返回 |
| --- | --- |
| `POST /wow/dataset/<context>/<dataset>/query` | 对数据集的一次查询 |
| `GET /wow/dataset/<context>/<dataset>/query` | 它的能力描述 |
| `GET /wow/dataset` | 调用方能看到的数据集 |

请求体是一个[查询语言](../reference/query-language)写成的查询：例如某个买家按状态分组的销售额，就是一个按 `status` 分组、对 `totalAmount` 求和的 `aggregate`。每个调用方只读取它自己的租户、所有者和空间的行。在 Kotlin 中，`QueryApi.of(caller).datasets(DatasetName.of(context, dataset), rowType)` 执行同样的查询。

`wow.query.dataset.max-concurrent`（8）限制一个节点同时运行的数据集查询数量，它们在自己的舱壁下运行，所以分析永远不会占满 Sink 正在写入的数仓；超出的查询会短暂等待，然后返回 `429 wow.query.busy`。已提供但当前无法查询的数据集（例如订阅的目录所发布的保护，本节点无法读取）返回 `409 wow.query.dataset-unavailable`，未知的数据集返回 `404 wow.query.dataset-not-found`。冷启动时在 Sink 创建已知聚合表之前，事件日志为空会返回精确的 `0`；若该聚合类型的事件日志已有提交，则在 Sink 创建表之前，HTTP 应答带 `Wow-Rebuilding: true`，计数与分页总数返回 `exact: false`。

浮点列可能持有 `NaN` 或无穷大，它们不是答复能携带的数字。任何读到这种存储值的查询——无论它在返回的记录、过滤比较、排序、`terms` 或 `histogram` 分组、聚合指标（普通列或表达式，含 `first`/`last` 排序键和指标过滤）还是游标位置里——都会在 `having` 或 `limit` 截断之前，在所有后端上一致以 `500 wow.query.failed` 失败并指明字段、分组或指标名（按带索引的浮点列排序并带 `limit` 时，存储层可能在读完前面的有限行后提前停止，而未访问到后面的非有限行）。被非浮点过滤、租户或访问策略排除的行不会被读取，也不会令查询失败。有限输入经过计算超出双精度范围时，仍遵循[表达式溢出规则](../reference/query-language#search-and-expressions)。

要提供这样的行，就通过一个把该值变成 `NULL` 的视图来读——ClickHouse 上是 `ifNotFinite(ratio, NULL) AS ratio`，PostgreSQL 上是 `CASE WHEN ratio IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8) THEN NULL ELSE ratio END AS ratio`——并把该列声明为 `"nullable": true`。

## 跨服务的数据集 {#datasets-across-services}

关联多个服务的表的数据集，或者由分析师定义和评审、不需要发版的数据集，属于分析目录，它把每个版本发布为一个 ClickHouse 视图，由它自己的节点提供，也由以 `wow.query.dataset.catalog.enabled: true` 订阅的每个服务的节点提供（[数据集与分析目录](../data/datasets)）。
