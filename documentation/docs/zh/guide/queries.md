---
title: 查询快照
description: 使用 Kotlin DSL 与生成的字段常量或经由 HTTP 查询聚合快照；涵盖列表、分页、游标、计数、聚合统计、SSE 流式读取、索引声明与脱敏。
outline: deep
---

# 查询快照

::: tip 省去 90% 的手写投影与仓储代码
在传统 CQRS 中，每个列表页、筛选栏与统计卡片都迫使你新建一张投影表、写一套 Repository 和 Controller。在 Wow 中，**每个聚合的快照天生就是可查询的读模型**——开箱支持条件过滤、排序、分页、游标、计数、分组聚合、可断点续传的 SSE 流式读取、租户/策略隔离与字段脱敏（**用**）。仅在需要跨聚合关联或彻底不同的存储结构时，才需要编写[投影](./projections)。
:::

本页展示如何用 Kotlin 和 HTTP **跨聚合检索、排序、流式读取与统计当前状态**，以及声明 `@QueryIndex` 索引、配置语义注解与 `@Sensitive` 脱敏。（按 ID 读取单个聚合见[读取状态](./reading-state)；检索历史提交事件流见[查询事件流](./event-queries)；完整操作符语法与脱敏契约见[查询语言](../reference/query-language)与[脱敏、可见性与访问属性规则](../reference/masking-and-visibility)。）

## 用 Kotlin 编写查询 {#write-a-query-in-kotlin}

领域模块类路径包含 `wow-query-api` 时，编译器会在每个状态类旁生成 `<State>Properties`——编译期安全的 `QueryField` 常量，状态字段改名会直接报编译错误，绝不会静默查空：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#dsl -->

```kotlin
val query = listQuery {
    filter {
        ProductStateProperties.STATE__CATEGORY_ID eq category
        ProductStateProperties.STATE__STATUS eq ProductStatus.PUBLISHED
        ProductStateProperties.STATE__PRICE gte BigDecimal("5.00")
    }
    sort { ProductStateProperties.STATE__PRICE.asc() }
}
// In process, typed: the node's own queries (NodeQueryApi), as trusted code.
val products = catalog.context.getBean(NodeQueryApi::class.java).trusted().snapshots<ProductState>()
val rows = runBlocking { products.list(query).toList() }
rows.map { it.ref.id }.assert().containsExactly(five, seven)
rows.map { it.state.price }.assert().containsExactly(BigDecimal("5.00"), BigDecimal("7.00"))
```

- **条件组合与路径**：`filter { }` 内的条件默认用 `and` 连接，可嵌套 `and { }`、`or { }`、`nor { }`、`not { }` 或 `"state".path { }`。系统字段（`AGGREGATE_ID`、`OWNER_ID`、`VERSION`、`LAST_EVENT_TIME`、`ACCESS`、`access(name)`）来自 `SnapshotProperties`。
- **相对时间**：`beforeNow` 与 `afterNow` 基于服务端时钟加上 `kotlin.time.Duration` 比较（如 `"state.createdAt".afterNow((-30).minutes)`）。
- **强类型与字段投影**：`snapshots<ProductState>()` 返回 `Snapshot<ProductState>`（含 `ref`、`version`、`scope`、`access` 与强类型 `state`）。做字段投影（`projection`）时改用 `dynamic<Map<String, Any?>>()`（或 `ObjectNode`）。
- **调用方隔离**：用户请求用 `of(caller)`，系统任务才用 `trusted()`（[读取状态](./reading-state#in-kotlin)）。

## 查询种类 {#the-kinds-of-query}

| 构建器 | 返回内容 |
| --- | --- |
| `singleQuery { }` | 首条匹配结果，或 `null` |
| `listQuery { }` | 最多 `limit` 条匹配结果 |
| `pagedQuery { }` | 偏移分页（`pagination { index(1); size(20) }`）及可选 `total(...)` |
| `cursorQuery { }` | 游标分页与下一页游标（需指定 `sort`） |
| `countQuery { }` | 匹配条数及计数是否精确（`exact`） |
| `aggregationQuery { }` | 分组与指标：词项、直方图、日期直方图、计数、求和、均值等 |

需要读取大结果集时无需调高列表上限，直接调用 `stream(query)`：底层按游标分块流式拉取，并为每行提供可恢复的位置。

## 经由 HTTP 查询 {#over-http}

每个聚合都在 `POST /<context>/<aggregate>/snapshot/query` 提供快照查询，同路径的 `GET` 返回能力描述符（字段、类型、支持的操作符、预算上限与 `ETag`，同样经过 `ReadAuthorizer` 鉴权）：

```bash
curl -X POST localhost:8081/eshop-catalog/product/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"paged","filter":{"op":"eq","field":"state.status","value":"PUBLISHED"},
       "sort":[{"field":"state.price","direction":"asc"}],"pagination":{"index":1,"size":20}}'
```

对 `list` 查询发送 `Accept: text/event-stream` 即可通过 SSE 流式接收结果（每行一条带可续传 `id` 的 `row` 事件，最后以 `end` 结束）：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#stream -->

```kotlin
val events = catalog.stream(PRODUCTS, """{"kind":"list","filter":${published(category)}}""", BUYER)
// One row per record, then the end of a resumable stream.
events.map { it.first }.assert().containsExactly("row", "row", "row", "end")
WowJson.mapper.readTree(events.last().second)["reason"].asString().assert().isEqualTo("complete")
val streamed = events.dropLast(1).map { (_, data) -> WowJson.mapper.readTree(data)["aggregateId"].asString() }
streamed.assert().containsExactlyInAnyOrderElementsOf(filed)
```

流正常结束返回 `{"reason":"complete","resumable":false}`，达到 `wow.query.stream.max-hold`（30 秒）时返回 `{"reason":"hold-expired","resumable":true}`，客户端通过 `Last-Event-ID` 断点续传。若收到非 `text/event-stream` 的 2xx 响应（如中间代理报错页），客户端立即以不可重试的 `502 wow.query.failed` 失败。在 Kotlin 客户端中，携带格式错误 JSON 的 2xx 查询响应、状态响应或 `row`/`end` 事件也会立即以不可重试的 `502 wow.query.failed` 失败。

## 谁能看到什么 {#who-sees-what}

查询准入会自动对每条查询强制执行授权与数据隔离：

- **默认作用域**：自动追加调用方的租户条件；调用方有所有者或空间时，`Ownership.OWNER` 聚合追加 `ownerId`，所有聚合追加 `spaceId`。没有所有者、又不是租户级的调用方，只读到不记录所有者的行（[谁能读取它](./ownership#who-reads-it)）。
- **访问策略**：若聚合配置了 `AccessPolicy`，则将其 `read` 谓词直接下推为存储查询条件，替代默认所有者/空间过滤（[策略在哪里生效](./ownership#where-a-policy-applies)）。
- **读取授权器**：`ReadAuthorizer` Bean 最先执行，按角色限制整张模型的访问（`403 wow.auth.forbidden`）。
- **已删除聚合**：默认过滤，需显式指定 `DeletionState.ALL` 或 `DELETED` 才会包含。
- **错误码**：非法查询 → `400 wow.query.invalid`（附 `violations`）；无权访问或非法 `Wow-Scope` → `403 wow.auth.forbidden`；`single` 无结果 → `404 wow.query.not-found`。

## 预算与边界 {#bounds}

所有查询均在显式预算下运行（`wow.query.budgets.http.*` 与 `wow.query.budgets.in-process.*`），绝不静默截断或拖垮存储：

- **列表**：默认 100 条，上限 `max-list-size`（1,000）。HTTP 未传 `limit` 时截断为 100 并标记 `"limited": true`；Kotlin 侧未传 `limit` 且命中超过 100 条时直接失败（`wow.query.invalid` / `size-out-of-range`），请显式指定 `limit` 或改用 `stream`。
- **分页与分组聚合**：`max-page-size` 默认 100（进程内 `trusted()` 同样生效）；未设 `limit` 的聚合最多返回 100 组（超出报 `wow.query.too-many-groups`，请加排序与 `limit`）。
- **全量系统扫描**：确需全量读取的批处理作业或迁移任务请使用 `NodeQueryApi.trusted().unbounded()`（受 `wow.query.unbounded-timeout` 限制）或 `stream`。
- **超时与舱壁**：超时返回 `504 wow.query.timeout`（请收窄条件）；并发舱壁满载返回 `429 wow.query.busy` 并附 `Retry-After`。

## 声明索引 {#declare-indexes}

在高频过滤或排序的状态字段上标注 `@field:QueryIndex`，后端会在启动时按 `wow.ddl` 自动创建或校验组合索引：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/ProductState.kt#indexes -->

```kotlin
@field:QueryIndex
var price: BigDecimal = BigDecimal.ZERO
    private set

@field:QueryIndex(with = ["state.status", "state.price"])
var brandId: String? = null
    private set

@field:QueryIndex(with = ["state.status", "state.price"])
var categoryId: String? = null
    private set

@field:QueryIndex(with = ["state.price"])
var status: ProductStatus = ProductStatus.DRAFT
    private set
```

索引键可引用任意快照系统字段（`tenantId`、`aggregateId`、`version`、`ownerId`、`spaceId`、`deleted`、`firstEventTime`、`lastEventTime`、`operator.*`、`firstOperator.*`）、任意 `access.<name>` 属性或 `state.` 路径；无效键会在构建期报错。

### 排序方向 {#index-sort-direction}

存储引擎可正向或反向扫描单方向索引，因此前导键无需声明方向：

- **全局按最新排序**：在状态类上标 `@QueryIndex(on = "lastEventTime")`，或在 `Long` 毫秒时间戳字段上标 `@field:QueryIndex`。（PostgreSQL 和 MongoDB 不支持对日期字符串 `Instant` 做范围或排序索引，请改用 `Long` 毫秒戳或 Elasticsearch。）
- **同一状态内按最新排序**：在 `status` 上标 `@field:QueryIndex(with = ["lastEventTime"])`。
- **多个非等值键的混合方向排序**：在 `with` 的后续键上加 `desc`：

```kotlin
@QueryIndex(on = "lastEventTime")
data class OrderState(
    @field:QueryIndex(with = ["lastEventTime"])
    @field:QueryIndex(with = ["lastEventTime desc"])
    val status: OrderStatus,
)
```

## 补充类型无法表达的语义 {#describe-what-types-cannot}

`me.ahoo.wow.api.query.annotation` 中的注解用于补充 Kotlin 类型本身无法表达的查询与安全语义：

| 注解 | 声明内容 |
| --- | --- |
| `@QueryTemporal` | 整型时间戳单位，或定宽可排序的日期字符串格式（`yyyy-MM-dd HH:mm:ss`；非字典序格式仅支持等值比较） |
| `@QueryDecimal`、`@QueryMoney` | 定点小数或带币种的金额 |
| `@QueryDuration` | 带单位的时长 |
| `@QueryReference` | 指向另一聚合的 ID 引用 |
| `@QueryAlias` | 仅作用于查询输入的别名路径（如重命名前的 `state.…` 或 `events.…` 路径；重命名字段本身仍属破坏性变更） |
| `@QueryText` | 全文检索文本（[Elasticsearch](../operate/elasticsearch#full-text-search)） |
| `@Sensitive` | 脱敏字符串（`DISPLAY` 或 `CONFIDENTIAL`）：默认均不可比较（开启 `wow.query.sensitivity.display-comparable: true` 可允许 `DISPLAY` 过滤/排序；`CONFIDENTIAL` 永不可比较，全保密数组/Map 折叠为 `[]`/`{}`） |

只需在状态字段或字符串值类（`@Sensitive value class PhoneNumber(val value: String)`）上声明一次 `@Sensitive`，脱敏规则便会在快照查询、状态读取、事件查询、追溯、发布流、CoCache 视图、ClickHouse 数据集与 AI 工具中全链路自动生效。

### 显式读取 `DISPLAY` 明文 {#read-a-display-value-raw}

当服务内部业务确需 `DISPLAY` 明文（例如发送短信）时，显式调用 `revealed()`，并会以 `revealedFields` 单独记入审计日志：

<!-- sample: fragment -->

```kotlin
val customer = queries.trusted().revealed().snapshots<CustomerState>().state(ref) ?: return
sms.send(customer.state.phone, text)
```

- 适用于 `NodeQueryApi.trusted().revealed()` 与订阅处理器的 `context.queries.revealed()`（可与 `unbounded()` 组合，覆盖快照、历史、追溯、数据集以及经内部端口带 `Wow-Reveal` 头的跨服务读取）。
- 永不揭密 `CONFIDENTIAL` 字段或 `of(caller)` 查询。切勿将 `revealed()` 的结果直接返回给终端用户。

### 服务需要读回的机密 {#a-secret-a-service-reads-back}

`CONFIDENTIAL` 字段永不通过任何查询或发布流返回明文（明文仅存在于 `onCommand` 内存状态与订阅收到的 `StateEvent` 中）。若服务需读回第三方 API 密钥等机密，请在状态中保存引用键并将密钥存于配置/密钥库，或以密文存放在非 `@Sensitive` 字段中。

### 脱敏边界 {#where-masking-stops}

`@Sensitive` 管控**读取输出与发布流**，而非静态存储加密。底层事件日志、快照存储、ClickHouse/Elasticsearch 原始表、自定义 `SinkProvider`、命令主题/定时器、节点日志（你自己的异常的消息；[日志里有什么](./failures)）以及应用代码自行构造的输出（`@ServiceRoute` 自定义返回、`putResult`、拒绝/校验消息）仍保存原值，由各自的存储与访问边界保护。

读取、发布流与 CoCache 视图同时执行封闭对象裁剪并剔除 `writeOnly` 属性。完整的边界表、schema 遍历规则、`writeOnly` 限制、递归/`@JsonAnyGetter` 禁令、敏感值类型与滚动升级行为，见[脱敏、可见性与访问属性规则](../reference/masking-and-visibility)。

### 属性继承的注解 {#annotations-a-property-inherits}

属性沿任意层级自动继承所重写接口 getter 与父类属性上的 `@Sensitive` 及所有 `@Query*` 注解。`@Sensitive` 只能保留或收紧（`DISPLAY` → `CONFIDENTIAL`，不可放宽）。多个父类型声明冲突的 `@Query*` 注解时构建会报错，需在重写属性上显式指定。

## 支持哪些存储 {#on-which-stores}

快照查询直接在 PostgreSQL 和 MongoDB 上执行，配置了索引副本时在 Elasticsearch 上执行，本地开发与测试时在内存后端执行（`wow.query.memory.enabled: false` 可关闭内存查询，返回 `404`）。

## 观测读取新鲜度 {#observing-read-freshness}

每个查询句柄（`Queries`、`SubscriptionQueries`、`TrustedQueries`）都提供 `observing(FreshnessListener)`，用于观测每次成功查询应答的 `ReadFreshness`（`CURRENT`、`REBUILDING`、`BEHIND`、`UNKNOWN`）——进程内查询与 HTTP 远端查询（`Wow-Freshness`）语义一致。查询失败以及直接读取已提交状态的 `state()` 不会触发监听；多次链式调用 `observing(...)` 按注册顺序依次通知。关于响应头语义及跨域 CORS 暴露（`Access-Control-Expose-Headers: Wow-Freshness`），见 [HTTP 参考](../reference/http)。

`stream` 在第一行之前通知一次；续读时，若新应答的新鲜度比已通知过的都差（`current` < `unknown` < `rebuilding` < `behind`），则在下一行之前再通知一次。若流在某次应答中正常结束而该应答没有任何行，则在结束时通知（续读时，仅当它比已通知过的都差）；一行都没读到就中断的应答不通知。
