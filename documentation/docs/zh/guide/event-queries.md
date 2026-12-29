---
title: 查询事件流
description: 直接查询聚合类型已提交的事件流（每次提交一行），支持按事件条件过滤与逐事件聚合分析，并自动执行可见性与未固定聚合防护。
outline: deep
---

# 查询事件流

无需构建定制 ETL 或专门的审计投影表，直接基于事件日志即可回答聚合时间线、“谁在何时改了什么”以及按事件维度的统计分析。除检索当前状态的快照查询（[查询快照](./queries)）和单聚合状态/轨迹点查（[读取状态](./reading-state)）外，每个聚合类型都会自动提供 `events` 查询模型，沿用统一的[查询语言](../reference/query-language)，同时强制执行当前调用方可见性与 `@Sensitive` 脱敏。

## 每次提交一行 {#one-row-per-commit}

通过 `POST /<context>/<aggregate>/events/query`（或在 Kotlin 中调用 `QueryApi.of(caller).events(type)`）查询已提交的事件流。每一行对应一次提交：

| 字段 | 含义 |
| --- | --- |
| `aggregateId`、`tenantId`、`version` | 聚合标识及提交后的版本号 |
| `commitTime` | 提交时间戳（纪元毫秒） |
| `commandId`、`requestId`、`commandType` | 触发该次提交的命令信息 |
| `ownerId`、`spaceId`、`access`、`operator` | 提交时的作用域、当前已盖章的访问属性（含所有者与空间，未盖章时为 `null`）以及发起命令的操作人 |
| `events` | 本次提交的有序事件列表，每项包含 `name`、`revision` 与 `body` |

以下示例展示 eShop 目录服务读取商品时间线、统计含 `ProductPublished` 事件的提交数，以及按事件名分组统计数量：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#events -->

```kotlin
val events = catalog.post(PRODUCT_EVENTS, """{"kind":"list","filter":{"op":"id","value":"$product"}}""", BUYER)
    .assertOk().json["list"]
events.values().map { it["version"].asInt() }.assert().containsExactly(1, 2)
events.values().map { it["events"][0]["name"].asString() }.assert()
    .containsExactly("eshop-catalog.product.ProductCreated", "eshop-catalog.product.ProductPublished")
// On the unified engine: an event condition is an element match; per-event analytics expand.
val published = """{"op":"element-match","field":"events","predicate":""" +
    """{"op":"eq","field":"name","value":"eshop-catalog.product.ProductPublished"}}"""
catalog.post(
    PRODUCT_EVENTS,
    """{"kind":"count","filter":{"op":"and","operands":[{"op":"id","value":"$product"},$published]}}""",
    BUYER,
).assertOk().json["count"].asLong().assert().isEqualTo(1)
val perEvent = catalog.post(
    PRODUCT_EVENTS,
    """{"kind":"aggregate","filter":{"op":"id","value":"$product"},"elements":[{"path":"events"}],""" +
        """"groupBy":[{"type":"terms","field":"name","alias":"event"}],"metrics":[{"type":"count","alias":"n"}]}""",
    BUYER,
).assertOk().json["rows"]
perEvent.values().map { it["event"].asString() to it["n"].asLong() }.assert().containsExactly(
    "eshop-catalog.product.ProductCreated" to 1L,
    "eshop-catalog.product.ProductPublished" to 1L,
)
```

常用查询模式：

- **时间线：** 用 `id`（`aggregateId`）过滤并按 `version` 排序的 `list` 查询。
- **事件条件过滤：** 在 `events` 上使用 `element-match`——只要提交中存在任一事件满足谓词即命中（谓词字段相对于事件本身书写，如 `name` 或事件体字段）。
- **逐事件分析：** 先通过 `"elements":[{"path":"events"}]` 展开事件，使每个事件独立成行，再执行 `groupBy` 与 `metrics`。因单次提交可能包含多个事件，不展开即对事件字段计算指标会被拒绝。

事件演进与字段脱敏在 `events` 查询中的规则：

- **升级读取与原始体过滤限制：** 返回的事件会自动升级到当前修订号；但日志中存储的是写入时的原始事件体，因此只要声明某事件体字段的事件里存在修订号大于 `1` 的事件，该字段就不支持过滤、排序、分组和指标计算（`UNSUPPORTED_CAPABILITY`），对声明同名字段的其他事件同样适用。已在使用这些字段的客户端和已保存视图会在提升修订号的该版本起被拒绝；`checkWowManifest` 保持该变更为兼容并在首次提升时告警，列出受影响的字段及共享这些字段的其他事件（[提升修订号](./event-evolution#raise-the-revision)）。若需继续对这些字段执行过滤、排序或统计分析，请改用[投影](./projections)或[数据集](./datasets)。
- **按事件限定字段与开放结构：** 对事件体字段执行过滤、分组、聚合或数组展开时，仅作用于本节点 Manifest 已知修订号下声明了该字段的事件。Map、未知形态值或自由对象（`{"type": "object"}`，即 `ObjectNode`）下的路径视为已声明（整个事件体本身为自由对象的未描述事件则不声明任何字段），但开放路径类型未封闭，即使其他事件声明了该路径类型，所有存储均拒绝在其上执行比较、排序、分组或存在性检查（`UNSUPPORTED_CAPABILITY`），列表读取仍照实返回存储值。未知事件、高于 Manifest 修订号的事件（`body` 返回 `null`）及不再声明该字段的旧修订按无此字段处理：`eq`/范围/字符串运算符不匹配，`ne`/`not-in`/`is-null`/`not-exists` 匹配，`groupBy`/`sum`/`avg` 仅统计声明该字段的事件（`null`/`missingKey` 仅含其中无值者），多字段 `search` 仅在声明各字段的事件内检索对应字段。对展开后的事件计数会计入全部事件。
- **按最严事件脱敏：** 每个事件的 `body` 按自身 schema 脱敏（两个事件甚至可对同名字段采用不同脱敏规则）。对共享字段的过滤与分组遵循所有声明事件中的最严保护级别：任一事件标为 `CONFIDENTIAL` 则全部禁止比较；若一方标为 `DISPLAY` 而另一方未标注，仅在开启 `wow.query.sensitivity.display-comparable: true` 时允许比较，且两方均禁止分组。完整运算符与脱敏规则见[查询语言](../reference/query-language)与[脱敏与可见性](../reference/masking-and-visibility)。

## 谁能看到什么 {#who-sees-what}

事件查询仅返回调用方**当前**有权查看的聚合提交，依据每条流上盖章的 `access` 属性过滤（与快照可见性保持一致）：

- **访问策略：** 仅展示聚合访问策略 `read` 允许当前调用方读取的事件流（[策略在哪里生效](./ownership#where-a-policy-applies)）。
- **常规作用域：** 限定在调用方所属租户内；对所有者级或空间级调用方，按聚合**当前**的 `access.owner` 与 `access.space` 判定。所有权转移后，新所有者可见全部历史，原所有者一条不可见。查询条件中显式过滤 `ownerId` 或 `spaceId` 时，比对的是提交时刻记录的值。
- **未盖章的事件流（`access == null`）：** 从 9.x 导入追加的事件流，在 `migrate-data snapshot` 或对应类型的访问遍历为其盖章前，在访问策略、所有者/空间作用域以及未声明租户级的无所有者调用方下均不可见（[重建与重放](../operate/replay#access-attributes)）。
- **重新盖章与时效性：** 聚合访问属性变更后，Wow 内置后端日志与 Elasticsearch 事件存储会自动为历史流重新盖章（`wow.access` 正常运行时通常在数秒内完成，订阅停止、落后或停放该聚合时没有时间上限；Elasticsearch 在下一次索引刷新后生效，见[事件检索](../operate/elasticsearch#event-search)、[归属与属性变更何时反映到读取](./ownership#when-ownership-or-attribute-changes-reach-reads)）。若某存储不支持重新盖章却试图承载事件查询模型，节点将拒绝启动。自定义 `EventQueryBackend` Bean 绕过宿主校验，需由应用自行维护历史盖章属性。历史读取（`?version=`、`?at=`）与轨迹始终在追平日志后的最新状态上鉴权，而最新状态读取（`GET …/state`）在存在快照时读取已存快照（[谁能看到状态](./reading-state#who-sees-a-state)）。
- **读取授权器与脱敏：** 读取授权器会在扫描数据前拦截无权调用方（[授权读取](../operate/security#authorize-reads)），且 `@Sensitive` 字段统一脱敏（[脱敏与可见性](../reference/masking-and-visibility)）。

## 未固定聚合的查询 {#unpinned-queries}

指定聚合 ID 的查询直接按键定位，开销极低。在 PostgreSQL 与 MongoDB 上，日志还会为访问属性（所有者、空间及声明属性）建立索引，使访问策略下的查询可命中索引。其他未固定聚合的查询会扫描写侧事件日志（受查询预算与存储舱壁保护）。若需防止写存储承受全日志扫描，可在任意粒度拒绝此类查询（[配置项](../reference/configuration#wow-query-events)）：

| 配置项 | 作用范围 |
| --- | --- |
| `wow.query.events.unpinned: refuse` | 所有事件查询 |
| `wow.stores.<name>.query.events.unpinned` | 指定存储上的所有聚合类型 |
| `wow.aggregates.[<context>.<aggregate>].query.events.unpinned` | 单个聚合类型 |

被拒绝的未固定查询返回 `400 wow.query.invalid`（`aggregateId` 上的 `storage-unsupported`），模型能力描述也会声明 `aggregate-required` 提示客户端固定聚合。在 MongoDB 上，可通过 [`wow.mongo.query-read-preference`](../reference/configuration#wow-mongo) 将事件查询路由至从节点。
