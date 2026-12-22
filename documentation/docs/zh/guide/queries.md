---
title: 查询快照
description: 按状态查找聚合：用 Kotlin DSL 和生成的字段常量，或经 HTTP；列表、分页、游标、计数和聚合，流式读取，索引和脱敏。
outline: deep
---

# 查询快照

每个聚合都保存它最新状态的快照，而快照是一个不用写投影就能查询的读模型：按状态的任意字段过滤、排序、分页、计数和聚合。本页用 Kotlin 和经 HTTP 编写查询，并声明它们需要的索引和脱敏。完整的语法见[查询语言](../reference/query-language)；按 ID 读取一个聚合，见[读取状态](./reading-state)。

## 用 Kotlin 编写查询 {#write-a-query-in-kotlin}

`me.ahoo.wow.api.query.dsl`（位于 `wow-query-api`）中的 DSL 构建查询。领域模块的类路径上有 `wow-query-api` 时，编译器会在每个状态旁边生成 `<State>Properties`：查询能指明的每条路径一个 `QueryField` 常量，所以字段改名会成为编译错误，而不是一个悄悄匹配不到任何东西的查询。catalog 的店面列出某个分类中已上架的商品，从第五个开始，价格从低到高：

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

- `filter { }` 块中的条件以 `and` 组合；`and { }`、`or { }`、`nor { }` 和 `not { }` 可以嵌套。值按它写成的 JSON 比较，所以枚举按它的名字匹配。
- `"state".path { }` 把块中的字段放在 `state` 之下，`filter`、`sort` 与 `projection` 里写法相同：`sort { "state".path { "price".asc() } }`。已在该路径之下的字段（如 `ProductStateProperties.STATE__PRICE`）保持不变。
- `beforeNow` 与 `afterNow` 把字段与服务器的时钟加上一个 `kotlin.time.Duration` 比较：`"state.createdAt".afterNow((-30).minutes)` 就是最近半小时之内。
- `ProductStateProperties.STATE__PRICE` 就是 `state.price`；系统字段（`AGGREGATE_ID`、`OWNER_ID`、`VERSION`、`LAST_EVENT_TIME`、`ACCESS` 等）来自 `SnapshotProperties`，`SnapshotProperties.access(name)` 就是访问属性 `access.<name>`。
- `snapshots<ProductState>()` 把每一行解码为 `Snapshot<ProductState>`：它的 `ref`、`version`、`scope`、`access` 和类型化的 `state`。投影了部分字段的查询无法填充类型化的行：改用 `dynamic<Map<String, Any?>>()` 执行它。
- `of(caller)` 按调用方所看到的模型执行查询；`trusted()` 以受信任的代码执行（[读取状态](./reading-state#in-kotlin)）。

## 查询的种类 {#the-kinds-of-query}

| 构建器 | 返回 |
| --- | --- |
| `singleQuery { }` | 第一个匹配项，或 `null` |
| `listQuery { }` | 至多 `limit` 个匹配项 |
| `pagedQuery { }` | 一页（`pagination { index(1); size(20) }`），按 `total(...)` 的要求带上总数 |
| `cursorQuery { }` | 游标之后的一个键集分页，带下一个游标；需要 `sort` |
| `countQuery { }` | 有多少个匹配项，以及计数是否精确 |
| `aggregationQuery { }` | 分组和指标：terms、直方图、日期；计数、求和、平均值等 |

Kotlin 用 DSL 构建查询；Java 没有 DSL，用同样类型的工厂方法构建，例如 `ListQuery.of(filter)` 和 `Sort.of(field, Sort.Direction.ASC)`。查询类型是普通的值：可以比较，但要改动时重新构建一个，而不是复制。

整体读取的列表受它的 limit 限制。要读取一个很大的结果的每一行，就流式读取：`stream(query)` 按键集分块读取，每块都是一次独立的查询，并给每一行一个位置，同一个查询可以从这个位置继续，在本节点或另一个节点上都可以。

## 经 HTTP {#over-http}

每个聚合类型在 `POST /<context>/<aggregate>/snapshot/query` 上提供快照查询。请求体是 JSON 形式的查询，操作写在 `kind` 中：

```bash
curl -X POST localhost:8081/eshop-catalog/product/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"paged","filter":{"op":"eq","field":"state.status","value":"PUBLISHED"},
       "sort":[{"field":"state.price","direction":"asc"}],"pagination":{"index":1,"size":20}}'
```

对同一路径发 `GET`，返回模型的能力描述：它的字段及其类型、每个字段接受的操作符，以及上限；它的版本就是它的 `ETag`。和查询一样，先询问服务的读取授权器：被拒绝的调用方得到授权器的拒绝，看不到模型的任何东西。客户端和视图引擎读取它，只提供模型能回答的东西。

带 `Accept: text/event-stream` 的 `list` 以服务端推送事件流式返回它的行，每条记录一个 `row`，然后是一个 `end`：

<!-- sample: examples/eshop/catalog/catalog-server/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogQueryContract.kt#stream -->

```kotlin
val events = catalog.stream(PRODUCTS, """{"kind":"list","filter":${published(category)}}""", BUYER)
// One row per record, then the end of a resumable stream.
events.map { it.first }.assert().containsExactly("row", "row", "row", "end")
WowJson.mapper.readTree(events.last().second)["reason"].asString().assert().isEqualTo("complete")
val streamed = events.dropLast(1).map { (_, data) -> WowJson.mapper.readTree(data)["aggregateId"].asString() }
streamed.assert().containsExactlyInAnyOrderElementsOf(filed)
```

每个 `row` 事件的 `id` 就是它的位置。流以 `{"reason":"complete","resumable":false}` 结束；或者在 `wow.query.stream.max-hold`（30 秒）之后以 `{"reason":"hold-expired","resumable":true}` 结束，客户端把最后一个 id 作为 `Last-Event-ID` 发送来续读。`text/event-stream` 内容类型必须到达客户端：其他内容类型的 2xx 回答（例如中间层返回的 JSON 或 HTML）会被丢弃，并立即以不可重试的 `wow.query.failed`（502）问题失败。

## 谁能看到什么 {#who-sees-what}

查询以它的调用方的身份准入：

- 调用方的租户会加进每个查询，它有所有者和空间时，这两项也会加进去：所有者只对 `Ownership.OWNER` 的聚合加上，空间对每个聚合都加上。没有所有者的租户级调用方，能看到它租户里、它空间之内的每个聚合；属于租户的聚合（`Ownership.TENANT`），租户里的每个调用方在其空间之内都能看到，所有者级的调用方也一样（[谁能读取它](./ownership#who-reads-it)）。
- 有访问策略（服务自己的 `AccessPolicy` bean）的聚合，按它的 `read` 授予调用方的读取，取代所有者与空间：谓词是存储执行的过滤条件（[策略在哪里生效](./ownership#where-a-policy-applies)）。
- 在这一切之前，服务的读取授权器（`ReadAuthorizer` bean）可以拒绝调用方：按它是谁拒绝，从不按它问的是什么拒绝。服务正是这样把属于租户的聚合限定给某些角色（[授权读取](../operate/security#authorize-reads)）。
- 已删除的聚合不包含在内，除非查询指明了它们的删除状态：`deletion(DeletionState.ALL)` 或 `deleted`。
- 读取侧拒绝的查询返回 `400 wow.query.invalid`，它的 violations 指明违反的每条规则；读取授权器拒绝的调用方，或者写了它无权写的 `Wow-Scope` 的调用方，返回 `403 wow.auth.forbidden`；什么都没匹配到的 `single` 返回 `404 wow.query.not-found`。

## 上限 {#bounds}

每个查询都在一个预算下运行：HTTP 用 `wow.query.budgets.http.*`，Kotlin 中用 `wow.query.budgets.in-process.*`。列表至多返回 `max-list-size`（1,000）行，不指明 limit 时为 100；一页至多 `max-page-size`（100）行；计数在 `count-limit` 处停止，并说明是否精确；查询至多运行 `timeout`（30 秒）。超出上限的查询会被拒绝，而不是不声不响地截断。在 Kotlin 中，无论进程内还是通过客户端，不指明 limit 而匹配超过这 100 行的列表会在给出第一行之前以 `wow.query.invalid`（`size-out-of-range`）失败：只读一部分就指明 limit，要读全部匹配就用 `stream`；HTTP 的应答则写明 `"limited": true`。进程内的一页同样有上限，`trusted()` 也不例外：多于 `max-page-size` 行的分页查询会失败，报 `In-process page size[200] must be between 1 and 100.`，9.x 里读「前 200 行一页」的任务第一次运行就失败。它和处理函数的任何异常一样，在处理函数的预算内重试，然后停放它的条目（[失败与重试](./failures)）。每页至多读 `max-page-size` 行，任务的页必须更大时调高 `wow.query.budgets.in-process.max-page-size`，或者用 `unbounded()` 或流读取。9.x 的 `limit(Int.MAX_VALUE)` 同样会被拒绝：必须读全部匹配的代码（任务或迁移步骤，而不是代表调用方的读取）用 `NodeQueryApi.trusted().unbounded()`，它不受进程内预算限制、改用自己的超时（`wow.query.unbounded-timeout`），并读取所有租户；或者以流读取。超时的查询返回 `504 wow.query.timeout`：收窄它，而不是再运行一次。存储上运行的查询已达到允许的数量时，返回 `429 wow.query.busy` 并带上 `Retry-After`。

## 声明索引 {#declare-indexes}

按没有索引的字段过滤或排序的查询，会扫描存储。状态字段上的 `@QueryIndex` 声明后端在启动时建立的索引，按所在存储的 `ddl` 管理（默认 `wow.ddl`；`validate` 下缺失索引，或现有索引不是后端规划的那个时，会拒绝启动：例如早先版本建立的另一种定义的索引，`auto` 会重建它一次）；`with` 添加跟在它后面的字段，用于常见的过滤与排序组合。店面按分类、品牌和状态过滤商品，并按价格排序：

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

注解写在字段上（`@field:`），因为编译器从编译后的状态读取它们。键是快照查询模型的字段：系统字段（`tenantId`、`aggregateId`、`version`、`ownerId`、`spaceId`、`deleted`、`firstEventTime`、`lastEventTime`，以及操作者的 `operator.id`、`operator.tenantId`、`operator.actedElsewhere` 和 `firstOperator` 的同名字段），聚合声明的访问属性（`access.<name>`），或者 `state.` 路径。构建会拒绝其他的键，并指明索引和键。

### 排序方向 {#index-sort-direction}

索引在两个方向上都能服务按其键的排序：存储可以正向读，也可以反向读。所以领头键不带方向，“最新在前”的列表也不需要方向：

- **全部按最新在前：** 只给时间建索引。按快照最后变更的时间排，就在状态类上写 `@QueryIndex(on = "lastEventTime")`；按状态里以纪元毫秒（`Long`）保存的时间字段排（例如 `createdAt`），就在该字段上写 `@field:QueryIndex`。以日期字符串保存的时间（`Instant`，`format: date-time`）在 PostgreSQL 和 MongoDB 上会在启动时被拒绝，它们把它存为既不能比较范围也不能排序的文本；Elasticsearch 会为它建索引。
- **某个状态内按最新在前：** 在 `status` 上写 `@field:QueryIndex(with = ["lastEventTime"])`。查询对领头键是等值条件时，下一个键按顺序读，两个方向都行。
- **多个非等值键混合方向排序：** 当排序让两个或以上键朝相反方向排、且没有被等值条件固定时（例如先按 `status` 升序，再在每个状态内按最新在前），可以在 `with` 里领头键之后的键上写 `"<path> desc"`。这会在 Manifest 的 `x-wow-index` 中写入可选的 `descending` 列表，并在 PostgreSQL 和 MongoDB 上生成对应的降序键与匹配方向的决胜键，使 `(status ASC, lastEventTime DESC)` 与 `(status DESC, lastEventTime ASC)` 都能走索引扫描而无需额外排序。

```kotlin
@QueryIndex(on = "lastEventTime")
data class OrderState(
    @field:QueryIndex(with = ["lastEventTime"])
    @field:QueryIndex(with = ["lastEventTime desc"])
    val status: OrderStatus,
)
```

## 描述类型说明不了的东西 {#describe-what-types-cannot}

`me.ahoo.wow.api.query.annotation` 中还有几个注解，告诉查询模型字段的类型本身说明不了的东西：

| 注解 | 声明 |
| --- | --- |
| `@QueryTemporal` | 一个以某种单位保存纪元时间的整数，或一个按某种格式化模式写成的字符串。这样的字符串按它的文本做范围比较和排序，所以只有从年开始按固定宽度写出各字段的模式（`yyyy-MM-dd HH:mm:ss`）可以；其他模式（`dd/MM/yyyy`、`HH:mm`）只能做等值比较，`Duration`、`Period` 或 `OffsetTime` 字段也一样，因为这样的文本顺序不是值的顺序 |
| `@QueryDecimal`、`@QueryMoney` | 定点小数；某种货币的金额 |
| `@QueryDuration` | 以某种单位计量的一段时长 |
| `@QueryReference` | 另一个聚合的 ID |
| `@QueryAlias` | 查询可以用于这个字段的其他路径，例如它改名之前的名字；只用于输入，响应把字段放在它自己的路径下，所以改名本身仍然[破坏状态的读者](./manifest#the-compatibility-check)。别名是完整路径，归属于路径的根所指的模型（`state.…` 归快照模型，`events.…` 归事件模型；状态与事件共用的类可以带 `state.…` 别名而不影响事件模型）：在所属模型内，如果声明它的类出现在两处（一个状态或一个事件的两个属性，或两个事件以不同名字持有它），或者位于映射的值之下，或者别名就是某个字段的路径（另一个字段的、它自己的或系统字段的），或者它不是查询路径，构建会拒绝它，并指出这些位置 |
| `@QueryText` | 供人按词检索的文字，例如名称或描述：`search` 可以指定它，不指定字段的 `search` 也会读它（[Elasticsearch 上](../operate/elasticsearch#full-text-search)） |
| `@Sensitive` | 在每个结果中脱敏的字符串：默认 `DISPLAY` 与 `CONFIDENTIAL` 都不参与比较；开启 `wow.query.sensitivity.display-comparable: true` 可允许 `DISPLAY` 过滤和排序，`CONFIDENTIAL` 永远不可以（且纯 `CONFIDENTIAL` 数组与映射在读响应中折叠为 `[]` / `{}`） |

之后的 10.x 版本新增的级别，保护程度不超过脱敏：保护程度高于 `CONFIDENTIAL` 的级别只会随大版本出现，因为每个节点都得先能读懂它。所以节点在另一个服务的目录行里遇到不认识的级别时，会把它当作 `CONFIDENTIAL`：脱敏且永不比较，绝不会比该级别要求的保护得更少。在 Manifest 的 schema 里（`x-wow-sensitive`），这样的级别则会被拒绝：节点自己的片段让它启动失败，这种 schema 的定时命令答为 `null`。

脱敏的字段对每个调用方都脱敏：在查询、状态读取、事件查询和轨迹中都一样，在数仓的目录中、在[状态视图缓存](./extensions/cocache)中也一样。它在 Wow 作为读取返回它的地方和 Wow 把它发布给别的上下文的地方脱敏，而在 Wow 存储它的地方不脱敏：见[脱敏止步之处](#where-masking-stops)。`DISPLAY` 值有两个例外，都要明确说出来：服务自己明确要求读取的（[见下文](#read-a-display-value-raw)），以及属主声明为揭示它的发布事件流（[脱敏止步之处](#where-masking-stops)）。定时的命令在发出之前保存在它的事件 `wow.schedule.ScheduleSet` 里，按它的命令类型的请求体脱敏，用那条命令的 schema，发往别的上下文的命令用对端契约里的 schema（[定时](./scheduling)）；揭示只覆盖揭示方上下文自己的命令，别的上下文的命令仍保留其 `DISPLAY` 脱敏。

递归类型（例如 `children` 也是树的树）在状态、事件或命令中都不持有 `@Sensitive` 值。值按路径脱敏，而没有路径能到达递归之下的值，所以构建会拒绝这样的类型，并指明载荷、类型的环和那个值。请把树扁平地持有：节点放在列表或按 id 为键的映射里，每个节点指明它的父节点，这样查询也能过滤和排序它们；或者把敏感值移出递归类型。

any-getter（`@JsonAnyGetter`）的映射同样不持有 `@Sensitive` 值，无论在其值的任何深度，还是作为它的键。Wow 的 JSON 把它的条目写在类的属性旁边，用的是 schema 没有声明的键，每次读取与发布都按存储原样答出，所以构建会拒绝这样的类，并指明该类、它的 any-getter（按它的属性，或它的方法名）以及敏感的类型或属性。请把这样的值放在它自己的属性里，读取会对它脱敏。值里有引用（`Optional`、`AtomicReference`，在它们的容器里也一样）时，在其他一切之前就被拒绝：构建只把引用作为属性的或容器的来描述，所以请在映射里持有它所指的值 `X?`。构建按读取映射类型的属性那样读取这个映射，依据的是值的声明类型，所以这项检查只与构建对该类型的描述一样好：声明恰为 `Any?` 或 JSON 树的值不往里看；声明为接口、抽象类或没有类型 id 的密封类型的值，会让构建停下，就像它在任何地方被持有时一样（[Manifest 与兼容](./manifest#a-type-written-by-a-custom-serializer)）；声明为开放类的值按其自身读取，所以运行时某个子类添加的敏感值看不到。以 Wow 的 JSON 按 `toString` 写出的类作键的 map，无论是 any-getter 自己的 map 还是其值中的 map，也会像属性的 map 一样让构建停下。值里只写的 `@Sensitive` 属性同样被拒绝：节点只在 schema 声明了只写属性的地方移除它，而条目是整个答出的，所以标记之前存下的值会按存储原样答出。构建不声明 schema 就描述不了这些值时（与这种类型的属性一样：值类、由自己的序列化器写出的或按 `@JsonValue` 写出的类、`Map.Entry`），会拒绝该类，指明它和它的 any-getter，并给出原因：请声明 schema（`wow { schemaOverrides }`）。

节点找不到 schema 的内容整体脱敏后作答，绝不原样返回：节点的 Manifest 不认识的事件，或者是名字不认识（例如聚合没有对应事件类的事件，导入的 9.x 事件流里可能有），或者是修订比 Manifest 的新（例如滚动升级时更新的节点写入的事件）；以及节点没有其 schema 的定时命令：没有任何 Manifest 列出其类型，或者 Manifest 或对端契约列出了它却没有带上它的定义，或者它是 Wow 自己的命令类型（`wow.schedule.SetSchedule`、`wow.lifecycle.*`），连同它所含的命令。事件查询把它的 `body`（或定时的 `command`）答为 `null`，名字与修订照存储的给出。要继续读取这样的事件，就保留它的声明：聚合的一个事件类，或者某个事件类的旧名（`@Alias`，见[事件演进](./event-evolution)）。已退役的事件照旧不出现在事件查询里。轨迹要重放事件，所以对节点读不了的提交拒绝作答而不是返回它；发布事件流不写它：它的 sink 重试这条记录并停放该聚合，和对待任何读不了的记录一样。Wow 自己的事件（`wow.lifecycle.*`、`wow.schedule.*`）每个节点都认识。节点自己聚合的事件或状态总有它的 schema：Manifest 片段指名了自己没有持有的 schema，或者不以 `#/$defs/<key>` 的形式指名 schema 时，节点不会在它上面启动（[故障排查](../operate/troubleshooting#a-node-will-not-start)），就像它的构建会拒绝这样的片段一样。

### 读取 `DISPLAY` 值的原值 {#read-a-display-value-raw}

服务自己的代码可能需要 `DISPLAY` 值本身：要发短信的手机号，要写信的邮箱地址。它要明确说出来。`revealed()` 给出的查询会返回每个 `DISPLAY` 值的原值：

- 节点的 `NodeQueryApi` 上的 `trusted().revealed()`；
- 订阅处理函数里的 `context.queries.revealed()`，仍固定在它所处理提交的租户上。

<!-- sample: fragment -->

```kotlin
val customer = queries.trusted().revealed().snapshots<CustomerState>().state(ref) ?: return
sms.send(customer.state.phone, text)
```

- **仍然脱敏的。**
  - 每个 `CONFIDENTIAL` 值。
  - 调用方的查询 `of(caller)`，它没有 `revealed()`，所以为用户做的读取永远不会揭示，不论由谁转发。
  - 策略或缓存加载器在查询内部发起的查询。状态视图缓存里存的是普通读取返回的值（[通过 CoCache 共享状态](./extensions/cocache)）。
- **可以组合。** `revealed().unbounded()` 与 `unbounded().revealed()` 是同一组查询，处理函数的 `revealed().trusted()` 也会揭示。
- **数据集也一样。** 数据集的查询共用同样的遮蔽，所以揭示读取会返回数据集中受 `DISPLAY` 保护的列的原值。
- **历史也一样。** 聚合历史中的状态（按版本或时间读取的状态）与同一读取的最新状态一样遮蔽，轨迹中的状态和事件体也是如此：揭示最新状态 `DISPLAY` 值的读取，也揭示它们的 `DISPLAY` 值。
- **不调用策略。** 被揭示的值不会调用自定义的 `MaskStrategy`。
- **对端。** 处理函数的 `revealed()` 查询也会向对端要 `DISPLAY` 值（`Wow-Reveal`，在对端的内部端口上）。对端返回原值，除非它关掉了 `wow.query.sensitivity.display-shared`，那时它以 403 拒绝，而不是返回脱敏值；以用户模式访问的对端是为终端用户读取，会拒绝。Wow 不在内部端口上认证服务，所以能访问它的任何工作负载都能这样要（[内部端口上的 `DISPLAY` 值](../operate/security#display-values-on-the-internal-port)）。
- **审计。** 每次揭示读取都会被记录：它的审计把原样返回的字段（`revealedFields`）与脱敏的字段分开列出，字段取自遮蔽它们的 schema：该类型快照查询的 schema，快照不被查询的类型则是 Manifest 的。状态读取列出状态的字段（`state.<path>`），轨迹列出其状态的字段和事件体的字段（`events.body.<path>`，与事件模型的命名一致）。事件查询和轨迹还会列出它们返回的每个定时命令的字段（`events.body.command.<path>`），字段取自定时所指命令类型的 schema。

遮蔽 `DISPLAY` 值是一种显示控制，不是保密：默认过滤条件和排序不会比较它的原值，开启 `wow.query.sensitivity.display-comparable` 后才允许比较（此时范围条件可逐步逼近原值）；`@Sensitive` 管的是查询和读取返回什么，不管 Wow 存储什么（[脱敏止步之处](#where-masking-stops)）。即便如此仍必须明确说出来，原因是：受信读取的结果常常直接写进响应，默认揭示的读取会在某个字段被标为 `DISPLAY` 的那天把它泄露出去。不要把揭示查询的结果返回给调用方。Java 代码写作 `JavaQueryApi.of(nodeQueryApi).trusted().revealed()`。

### 服务需要读回的密钥 {#a-secret-a-service-reads-back}

`CONFIDENTIAL` 值对每个读取方都脱敏，服务自己也不例外：进程内的读取，`of(caller)`、`trusted()` 及其 `unbounded()` 或 `revealed()`、订阅处理函数的 `context.queries`，都无法解除，也没有任何设置能解除。全部叶子字段均为 `CONFIDENTIAL` 的数组或映射在脱敏读取与发布流中统一折叠为空数组 `[]` 或空对象 `{}`，不暴露元素个数与是否为空；同时包含公开字段或 `DISPLAY` 字段的混合容器仍保留元素并逐字段脱敏。原始值只出现在 Wow 把状态本身交给代码的地方，而不是对它的查询：decide 函数持有的状态，以及订阅处理函数收到的 `StateEvent`。

所以服务必须读回的密钥，比如它向第三方出示的 API key，不是状态里的 `@Sensitive` 字段。状态里只放一个引用，即查找密钥所用的名字，密钥本身另存：放在服务能读到的配置或密钥库里，或者以密文放在不是 `@Sensitive` 的字段里，由服务解密。Wow 按写入时的样子保存状态与事件，不对它们加密，所以状态里的原始密钥会留在日志和每一份快照里，不论查询在上面加了什么遮蔽。

### 脱敏止步之处 {#where-masking-stops}

`@Sensitive` 决定的是一次读取返回什么：查询、状态读取、事件查询、轨迹、状态视图缓存的条目。它也决定发布的事件流携带什么。它不改变 Wow 存储的内容，也不是静态加密。下面这些地方按写入时的样子保存每个 `@Sensitive` 值，`CONFIDENTIAL` 的也一样：

| 位置 | 保存什么 | 边界 |
| --- | --- | --- |
| 日志与快照 | 写入时的每个事件和每个状态 | 存储的授权 |
| [ClickHouse Sink 的表](../operate/clickhouse#the-tables) | 写入时的状态与事件；对它们的查询在返回时脱敏 | 数据库的授权 |
| [Elasticsearch 事件 Sink 的索引](../operate/elasticsearch#event-search) | 写入时的事件；`events` 查询在返回时脱敏 | 索引的权限 |
| 其他所有 `SinkProvider` 的 Sink | 提交时的原始 `StateEventRecord`（含 `@Sensitive` 和只写值），按属主自己的存储对待 | 目的地的访问权限；写入外部目的地的第三方 `Sink` 若不自行遮蔽或剔除，就会发布原始值 |
| 命令主题、对端调用（转发与跨服务命令）以及定时存储 | 发送或定时时的完整命令体（定时会省去只写值，[JSON 值](../reference/json-values)） | 主题的 ACL 与保留期；内部端口的网络边界；日志与定时存储的授权 |
| [`migrate-data compare`](../migrate/data#_5-compare) 的报告 | 有差异的字段的值，9.x 的和 V10 的 | 谁读这份报告 |
| 服务自己声明了 `"lineage": "none"` 的[数据集](./datasets#protection) | 它的表里有什么就是什么：它只按声明为 `sensitive` 的字段脱敏 | 作者的断言：这张表里没有状态标为 `@Sensitive` 的值 |
| 节点日志 | 失败的完整文本，即它的消息和堆栈，可能引用它失败时的值；停放聚合的原因除拒绝消息引用的内容外不含任何值（[停放的聚合](./failures#what-a-parked-aggregate-records)） | 日志的访问权限 |
| 失败账本、已经发出的停放 Webhook，以及运维上下文的事件和快照 | 10.0.0-beta.16 之前，停放聚合的原因就是失败的原始消息，可能引用某个值；这些原因按原样保留 | 存储的授权；Webhook 的接收方；运维上下文的存储 |

直接读这些地方的人，无论用 SQL 还是存储的客户端，读到的都是原始值。

应用写给调用方的内容，掩码也到不了：服务路由的应答（[服务路由](./service-routes#answers)）、命令的 `results`、拒绝消息和校验消息（包括模板里的 `${validatedValue}`）都按应用写出的样子离开，不脱敏。服务路由处理函数经 `call.queries` 读到的值已经脱敏；返回自己构造的数据的处理函数要自己负责它。

掩码沿着 Wow 遍历的 schema 键到达一个值：`#/$defs/<key>` 形式的 `$ref`、对象的 `properties` 和 `additionalProperties`、数组的 `items` 和 `prefixItems`，以及当作 schema 列表的 `allOf`、`anyOf` 和 `oneOf`。没有 `type` 的 schema 属于它的关键字所说的类型，同时带有两类关键字时两者都是，因为存储的值可能是其中任何一种。模块声明的 schema（`wow { schemaOverrides }`）可以用任何其他键：位于这样的键之下（`patternProperties`、`if`/`then`、`contentSchema`、写成对象的 `allOf`、`type` 没有指明对象的 schema 的 `properties`、schema 自己的键）的 `@Sensitive` 值没有任何读取能掩码，所以构建会拒绝它，并指明载荷、路径和键。Wow 不跟随的引用同样如此，无论出现在哪里：`$dynamicRef`、`$recursiveRef`，以及不是指向 Manifest 中已有定义的 `#/$defs/<key>` 的 `$ref`。只保存值而不保存 schema 的键（`const`、`enum`、`default`、`examples`、`x-wow-*` 关键字）可以保存任何内容；以这些名字命名的属性仍然是属性。节点自己的 fragment 在状态或事件中带有上述任一情形时（来自较早的构建或手写），节点不会启动：每个节点启动时编译 fragment 本身就能决定的每个自有状态和事件体的掩码，拒绝该 fragment，并指明 fragment、载荷和位置，无论节点是否提供读取或发布事件流。不经节点启动组装的 Manifest 在读取该载荷的地方被拒绝：从首次编译其 schema 起以 `wow.query.failed`（500）失败。节点这样拒绝其 schema 的命令（无论是它自己的还是对端契约的），持有它的定时在读取和发布时把它答为 `null`，与节点没有其 schema 的命令一样；它不会使启动失败。

读取只应答节点的 schema 描述的内容。封闭对象（类，或列出了属性的对象 schema，见 [Manifest 格式](../reference/manifest)）中节点的 schema 没有声明的属性，不会出现在状态读取、快照查询的记录、本节点所知修订号下的事件体以及定时的命令中，无论这个值从哪里来，比如滚动升级期间服务的新版本写下的快照，或 Wow 的 JSON 写法与生成的 schema 不符的值。载荷之下 JSON 种类不是 schema 所允许的值也一样：schema 声明对象处的字符串，schema 声明字符串处的对象。映射的条目和自由对象的属性保留，每个都按其值的 schema 检查。Wow 发布和缓存的内容按同一条规则应答，传输 Sink 的记录和 CoCache 视图的条目都是（[发布的事件流](./published-streams#during-a-rolling-upgrade)）。它堵不住的是：新版本新标为 `@Sensitive`、而旧版本的 schema 已经声明的字段，在旧节点全部下线之前，旧节点仍按它们的 schema 应答，若 schema 什么都没说就是原值。节点的 schema 标为只写的属性，无论是否标为 `@Sensitive`，也无论存储的载荷里有什么，都不会被返回或发布（[Manifest](./manifest)）：每次读取都会去掉它，Wow 自己发布的记录（传输 Sink 的记录和 CoCache 视图）也会去掉它；`SinkProvider` 提供的 Sink（ClickHouse 的也在其中）收到的是提交时的记录，ClickHouse 的目录把这个值标为 `confidential`，所以其数据集会遮蔽它。它也不是查询字段：指名它的过滤、排序、分组或游标都会作为未知字段（`unknown-field`）被拒绝。`events` 模型的事件体字段对聚合的每个事件都是同一条路径，所以聚合的任何一个事件标为只写的名字，对它的每个事件都不是字段，即使另一个事件声明它可读：请给可读的值另起一个名字。持有只写名字的模型不接受全模型搜索（`model-search-unsupported`），与持有不可比较的值的模型一样：它匹配存储自己的搜索所覆盖的字段，而这些字段不由模型的任何字段指名（MongoDB 的文本索引，由运维人员索引哪些字段，其中可能有存下的只写值；Elasticsearch 对记录中文本字段的搜索）。在把属性改为只写的滚动升级期间，旧代码的节点（它的 schema 声明这个属性可读）在升级之前仍会发布持有该值的已存储事件。节点自己读取事件日志时仍保留这个值：聚合按它溯源，命令也据此决策。

种类不符的值被略去的方式，读取和写出方都一样：对象的属性被移除，与未声明的名字一样，映射的条目也是；数组的元素答为 `null`，数组的元素个数和其他每个元素的位置都不变；根的种类不符的载荷答为 `null`，与节点没有其 schema 的事件一样。schema 允许的种类是：其 `type` 的种类（列表中的每一个；`integer` 和 `number` 都是 JSON 数字，数字还接受 Wow 的 JSON 为不是有限数的 `Double` 或 `Float` 写出的字符串 `"NaN"`、`"Infinity"` 和 `"-Infinity"`），其 `enum` 或 `const` 的值的种类（枚举之外的字符串仍是字符串），`$ref` 所指的 schema 的种类，以及 `anyOf` 或 `oneOf` 任一分支的种类；元组的元素只要有一个位置允许它就被接受。名字不是查询路径的属性（`名字`、`a.b`、`$kind`）不是查询字段，但与任何属性一样按其 schema 检查；在开放对象的有类型的值旁边，它按自己的 schema 检查，而不是按那些值的。JSON `null` 处处都被接受，因为它不带任何值。没有结构的 schema（没有关键字，或只有 `x-wow-class`）接受任何值：生成器只在类型接受任何值（`Any`、`JsonNode`）时写出这样的 schema。值处或值之下有掩码时，由掩码检查值的种类，种类不符的值像以往一样让读取失败（`wow.query.failed`）；schema 在其下把某个名字标为只写、且不为空的种类不符的容器也一样。其他情况都不会失败：以往按存储的样子应答的值，现在被略去。节点对每个 schema 和路径，在它因种类不符略去值时记一行 WARN 日志，只记一次；发布的记录或缓存的状态从某个封闭对象里略去未声明的名字时也一样；日志写明载荷的 schema 和路径，不写任何值。读取略去的未声明名字（滚动升级留下的）不记日志。

[发布的事件流](./published-streams#sensitive-values) `wow.<context>.<aggregate>.state` 在写入时脱敏：状态和每个事件体里的每个 `@Sensitive` 值都按读取时的方式换成掩码，schema 没有描述的内容按读取时的方式略去，主题里两者都不保存。滚动升级期间旧代码的节点仍在写这个事件流，这一点同样成立，前提是没有为它记录 Manifest [兼容性检查](./manifest#the-compatibility-check)的破坏性改变：新版本给事件增加的 `@Sensitive` 值带着新的修订号，旧节点不发布它不认识的修订号（[事件演进](./event-evolution#changes-that-need-nothing)），不带新修订号增加的则由旧节点略去，与给没有修订号的定时命令增加的一样：旧节点只发布它自己的 schema 描述的内容；而把字段新标为 `@Sensitive` 本身就是破坏性改变。属主可以声明一个事件流揭示它的 `DISPLAY` 值（`@AggregateRoot(revealsDisplay = true)`）；它的 `CONFIDENTIAL` 值仍然脱敏。这样的事件流与揭示读取有三点不同：

- **说出这个词的是属主，不是读方。** 一条记录只写一次，给所有读者，所以由属主在契约里决定。Manifest 的 `published` 和对端契约都带着这个声明，消费者由此知道它拿到的是不是原值。
- **它对主题的每个读者都成立。** 别的上下文、别的服务和外部消费者拿到的都是原值。边界是主题的 ACL（[Kafka](../operate/kafka#topics)），对主题的读取也没有审计。
- **揭示出去的值留在 broker 上**，直到主题的保留期结束。

属主关掉 `wow.query.sensitivity.display-shared` 时，声明为揭示的事件流照样遮盖它的 `DISPLAY` 值。10.0.0-beta.14 及更早版本发布的记录保留写入时的每个值，直到主题的保留期删掉它们（[升级部署](../operate/upgrades#sensitive-values-on-a-published-stream)）。

### 属性继承的注解 {#annotations-a-property-inherits}

属性还会从它覆盖的成员上读这些注解：它实现的接口的 getter、它的父类的属性，不限层数。所以读模型接口可以把它们写在 getter 上（`@get:Sensitive val accessKeySecret: String`），覆盖它们的状态就带着它们。

- 只要任何一个被覆盖的成员声明了 `@Sensitive`，它就成立，覆盖它的属性去不掉它。属性可以声明自己的 `@Sensitive`，用来选择掩码或收紧级别（`DISPLAY` 到 `CONFIDENTIAL`）；声明更宽松的级别会使构建失败。
- 其余注解（`@QueryTemporal`、`@QueryDecimal`、`@QueryMoney`、`@QueryDuration`、`@QueryReference`、`@QueryAlias`、`@QueryText`、`@QueryIndex`）以属性自己声明的为准，自己没有才取被覆盖成员声明的。两个被覆盖的成员声明了不同的值时，构建失败并点名两处：在属性上声明它，说明哪一个成立。

### 敏感的值类型 {#a-sensitive-value-type}

Wow 的 JSON 写成一个字符串的值类型，即 Kotlin 值类或带 `@JsonValue` 成员的类（成员是它自己的、超类的，或它所实现接口的 getter），只需声明一次 `@Sensitive`，就保护每个以它声明的属性：在列表或集合里、作为 map 的值、在 `Optional` 或其他引用（`AtomicReference`）或 `Sequence` 里、经由类型参数（`Page<PhoneNumber>`），状态、事件和命令都一样。它声明在类上（`@Sensitive value class PhoneNumber(val value: String)`，或经由带 `@Sensitive` 的注解类），或声明在写出该类型的成员上：值类的属性（`value class Card(@get:Sensitive(CONFIDENTIAL) val number: String)`）、`@JsonValue` 成员，或该成员所覆盖的 getter。成员持有敏感值类型（直接持有，或在容器里：`value class Codes(val items: List<Code>)`）的值类型也是敏感的，级别与之相同，或是它自己声明的更严格的级别；更宽松的级别会让构建失败。类和它的成员都声明时必须相同，否则构建失败并点名两处。值类型的其他成员上的 `@Sensitive`（Jackson 并不写出它），以及经由类型参数持有敏感值类型的泛型值类型（`value class Wrapper<T>(val value: T)` 的 `Wrapper<PhoneNumber>`，schema 把它描述为任意值），也会让构建失败。类型参数可能持有应用的对象、作为属性持有的这种值类（`Wrapper<Card>`）也一样，它可能在任何深度持有敏感值；构建遇到其本身、而其成员返回类或映射的值类型（`value class Holder(val card: Card)` 的 `List<Holder>`、`@JsonValue` 返回 `Card` 的类或枚举）也一样：Jackson 写出的是成员的值，按该类自己的属性写出的 schema 标记不到它。为这种类型声明的 schema 要标记其成员写出的每个敏感值，否则没有任何东西标记它们（[Manifest](./manifest#a-type-written-by-a-custom-serializer)）。只是实现了 `Iterable` 的类不是容器：Jackson 按它的属性写出它，这些属性各自带着自己的敏感性。该类型的属性可以重复或收紧它的级别，不能放宽；值类类型属性的 getter 与其他 getter 一样被读取（`@get:Sensitive val phone: PhoneNumber`：属性自己的、接口的或超类的，覆盖泛型成员时也一样）。

读取按字符串掩码敏感值，所以构建会拒绝任何读取都无法掩码的敏感值，并指明所在的负载和路径或属性：不写成字符串的敏感值（`@Sensitive value class Pin(val value: Int)`）、由敏感值组成的 map 的列表（`List<Map<String, PhoneNumber>>`）、同一类型的各个分支（密封类型的子类型）以两条规则掩码同一路径，以及作为 map 键的敏感值类型（`Map<PhoneNumber, Long>`），键是一个名字，任何掩码都到不了它。请把值作为字符串持有：单独持有，或放在列表里、作为 map 的值、放在 `Optional` 里；让各分支在每条路径上一致；用不敏感的值作 map 的键，或把它的条目作为对象列表持有。

敏感值也不会写在 schema 没有说明的地方。以 Jackson 没有键文本的类作键的 map（数据类、接口、`Any`、基于类的值类型，如 `Map<Card, String>`），会以键的 `toString` 写出，即 `"Card(holder=h, number=N-1)"`；持有为接口、抽象类或没有类型 id 的密封类型的值，会写成所持有的类，其名字或类型是声明类型没有说明的：读取会把两者都原样答出。因此构建在每一处都会停下，指明属性和键，或者指明类型（[Manifest 与兼容](./manifest#a-type-written-by-a-custom-serializer)）：用 `String`、数字、枚举或写成它们之一的值类型作 map 的键，给键的类一个 `@JsonKey` 成员或给属性一个键序列化器（`@JsonSerialize(keyUsing = …)`），或者把条目作为对象列表持有；声明所持有类型的 schema，给它类型标识，或者持有具体类。

## 在哪些存储上 {#on-which-stores}

快照在 PostgreSQL 和 MongoDB 上原地查询；某个类型的快照被索引到 Elasticsearch 时，也在那里查询。在内存后端上，快照从内存中查询，用于本地运行和测试；`wow.query.memory.enabled: false` 关闭它，此时快照路由返回 404。
